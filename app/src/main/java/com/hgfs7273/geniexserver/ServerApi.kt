package com.hgfs7273.geniexserver

import android.util.Log
import fi.iki.elonen.NanoHTTPD
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.PipedInputStream
import java.io.PipedOutputStream

/**
 * Minimal OpenAI-compatible server:
 *   GET  /health
 *   GET  /v1/models
 *   POST /v1/chat/completions   (real SSE streaming + non-stream)
 */
class ServerApi(private val port: Int, private val onStatus: (String) -> Unit) :
    NanoHTTPD("0.0.0.0", port) {

    private var idCounter = 0L
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private fun log(msg: String) {
        Log.i("GeniexServer", msg)
        onStatus(msg)
    }

    override fun serve(session: IHTTPSession): Response {
        val uri = session.uri ?: "/"
        return try {
            when {
                uri == "/health" -> json(
                    JSONObject()
                        .put("status", if (LlmEngine.isModelReady.get()) "ok" else "loading")
                        .put("model", LlmEngine.modelName)
                        .put("compute", LlmEngine.activeCompute)
                )
                uri == "/v1/models" && session.method == Method.GET -> models()
                uri == "/v1/chat/completions" && session.method == Method.POST -> chatCompletions(session)
                else -> newFixedLengthResponse(Response.Status.NOT_FOUND, "application/json", "{\"error\":\"not found\"}")
            }
        } catch (e: Exception) {
            Log.e("GeniexServer", "error on $uri", e)
            log("ERROR $uri: ${e.message}")
            newFixedLengthResponse(
                Response.Status.INTERNAL_ERROR, "application/json",
                JSONObject().put("error", e.message ?: "internal error").toString()
            )
        }
    }

    private fun json(o: JSONObject): Response =
        newFixedLengthResponse(Response.Status.OK, "application/json", o.toString())

    private fun models(): Response {
        val arr = JSONArray().put(
            JSONObject()
                .put("id", "qwen3-4b-npu")
                .put("object", "model")
                .put("owned_by", "geniex-local")
        )
        return json(JSONObject().put("object", "list").put("data", arr))
    }

    private fun chatCompletions(session: IHTTPSession): Response {
        val buf = ByteArray(session.headers["content-length"]?.toIntOrNull() ?: 0)
        session.inputStream.read(buf, 0, buf.size)
        val body = JSONObject(String(buf, Charsets.UTF_8))
        val model = body.optString("model", "qwen3-4b-npu")
        val stream = body.optBoolean("stream", false)
        val requestedMax = body.optInt("max_tokens", 0).takeIf { it > 0 }
            ?: body.optInt("max_completion_tokens", 0).takeIf { it > 0 }
            ?: 4096
        val temperature = body.optDouble("temperature", 0.7).takeIf { !it.isNaN() } ?: 0.7

        val messages = ArrayList<Pair<String, String>>()
        val msgs = body.optJSONArray("messages") ?: JSONArray()
        for (i in 0 until msgs.length()) {
            val m = msgs.getJSONObject(i)
            messages.add(m.optString("role", "user") to m.optString("content", ""))
        }
        val toolsJson = body.optJSONArray("tools")?.toString()

        val id = "chatcmpl-${System.currentTimeMillis()}-${idCounter++}"
        val created = System.currentTimeMillis() / 1000

        // Estimate prompt size BEFORE generating so we can cap maxTokens to fit nCtx.
        val rawChars = messages.sumOf { it.second.length } + (toolsJson?.length ?: 0)
        val promptEst = LlmEngine.estimateTokens(
            messages.joinToString("\n") { it.second } + (toolsJson ?: "")
        )
        val nCtx = LlmEngine.nCtx
        val room = nCtx - promptEst - 256
        val maxTokens = when {
            room < 64 -> {
                log("!! CONTEXT OVERFLOW: prompt~$promptEst tok + nCtx=$nCtx -> no room, truncating history")
                64
            }
            requestedMax > room -> {
                log("maxTokens capped $requestedMax -> $room (prompt~$promptEst, nCtx=$nCtx)")
                room
            }
            else -> requestedMax
        }
        log("REQ msgs=${messages.size} rawChars=$rawChars tools=${if (toolsJson != null) "yes" else "no"} stream=$stream maxTokens=$maxTokens")

        if (!stream) {
            val r = LlmEngine.generate(
                messages = messages, toolsJson = toolsJson, enableThinking = false,
                maxTokens = maxTokens, onToken = {}, isCancelled = { false }
            )
            log("DONE promptTok=${r.actualPromptTokens} genTok=${r.generatedTokens} prefill=${r.promptTimeMs}ms(${r.prefillSpeed}t/s) decode=${r.decodeTimeMs}ms(${r.decodingSpeed}t/s) ttft=${r.ttftMs}ms stop=${r.stopReason} total=${r.elapsedMs}ms trunc=${r.truncated}")
            val (content, toolCalls) = ToolCallParser.split(r.text)
            val msg = JSONObject().put("role", "assistant").put("content", content)
            if (toolCalls != null) msg.put("tool_calls", toolCalls)
            val choice = JSONObject()
                .put("index", 0)
                .put("message", msg)
                .put("finish_reason", finishReason(toolCalls != null, r.truncated))
            return json(
                JSONObject()
                    .put("id", id)
                    .put("object", "chat.completion")
                    .put("created", created)
                    .put("model", model)
                    .put("choices", JSONArray().put(choice))
                    .put("usage", JSONObject()
                        .put("prompt_tokens", r.actualPromptTokens)
                        .put("completion_tokens", r.generatedTokens)
                        .put("total_tokens", r.actualPromptTokens + r.generatedTokens))
            )
        }

        // ---- Real SSE streaming: frames are written to a pipe as tokens arrive ----
        val pipeOut = PipedOutputStream()
        val pipeIn = PipedInputStream(pipeOut, 1 shl 16)

        scope.launch {
            try {
                writeFrame(pipeOut, id, created, model, JSONObject().put("role", "assistant"), null)
                val sb = StringBuilder()
                val r = LlmEngine.generate(
                    messages = messages, toolsJson = toolsJson, enableThinking = false,
                    maxTokens = maxTokens,
                    onToken = { t ->
                        sb.append(t)
                        writeFrame(pipeOut, id, created, model, JSONObject().put("content", t), null)
                    },
                    isCancelled = { false }
                )
                log("DONE promptTok=${r.actualPromptTokens} genTok=${r.generatedTokens} prefill=${r.promptTimeMs}ms(${r.prefillSpeed}t/s) decode=${r.decodeTimeMs}ms(${r.decodingSpeed}t/s) ttft=${r.ttftMs}ms stop=${r.stopReason} total=${r.elapsedMs}ms trunc=${r.truncated}")
                val (content, toolCalls) = ToolCallParser.split(r.text)
                if (toolCalls != null) {
                    writeFrame(pipeOut, id, created, model, JSONObject().put("tool_calls", toolCalls), null)
                }
                writeFrame(pipeOut, id, created, model, JSONObject(), finishReason(toolCalls != null, r.truncated))
                pipeOut.write("data: [DONE]\n\n".toByteArray())
                pipeOut.flush()
            } catch (e: Exception) {
                Log.e("GeniexServer", "stream failed", e)
                log("STREAM ERROR: ${e.message}")
                try {
                    pipeOut.write("data: [DONE]\n\n".toByteArray())
                    pipeOut.flush()
                } catch (_: Exception) {
                }
            } finally {
                try { pipeOut.close() } catch (_: Exception) {}
            }
        }
        return newChunkedResponse(Response.Status.OK, "text/event-stream", pipeIn)
    }

    private fun finishReason(hasToolCalls: Boolean, truncated: Boolean): String = when {
        hasToolCalls -> "tool_calls"
        truncated -> "length"
        else -> "stop"
    }

    private fun writeFrame(
        out: PipedOutputStream, id: String, created: Long, model: String,
        delta: JSONObject, finish: String?,
    ) {
        val o = JSONObject()
            .put("id", id).put("object", "chat.completion.chunk")
            .put("created", created).put("model", model)
            .put("choices", JSONArray().put(JSONObject()
                .put("index", 0)
                .put("delta", delta)
                .put("finish_reason", finish ?: JSONObject.NULL)))
        out.write(("data: " + o.toString() + "\n\n").toByteArray())
        out.flush()
    }
}

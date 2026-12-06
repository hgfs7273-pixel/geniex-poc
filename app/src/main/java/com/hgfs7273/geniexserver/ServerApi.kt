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
                uri == "/bench" && session.method == Method.GET -> bench(session)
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

    private fun jsonBusy(): Response =
        newFixedLengthResponse(
            Response.Status.SERVICE_UNAVAILABLE, "application/json",
            JSONObject().put("error", "busy: engine still generating").toString()
        )

    /**
     * Waits up to [BUSY_WAIT_MS] for the engine lock, so a retried or queued
     * request is served instead of dropped with an empty response.
     */
    private fun acquireEngine(): Boolean {
        val deadline = System.currentTimeMillis() + BUSY_WAIT_MS
        while (!LlmEngine.tryAcquire()) {
            if (System.currentTimeMillis() >= deadline) return false
            try { Thread.sleep(500) } catch (_: InterruptedException) { return false }
        }
        return true
    }

    companion object {
        /** Max time a request waits for a busy engine before returning HTTP 503. */
        private const val BUSY_WAIT_MS = 240_000L
    }

    private fun models(): Response {
        val arr = JSONArray().put(
            JSONObject()
                .put("id", "qwen3-4b-npu")
                .put("object", "model")
                .put("owned_by", "geniex-local")
        )
        return json(JSONObject().put("object", "list").put("data", arr))
    }

    /**
     * GET /bench?unit=NPU|GPU|CPU&layers=N&threads=N&chars=N&tokens=N
     * Reloads the model with the requested config, then measures prefill/decode.
     */
    private fun bench(session: IHTTPSession): Response {
        val q = session.parms ?: emptyMap()
        val unit = q["unit"] ?: "NPU"
        val layers = q["layers"]?.toIntOrNull() ?: 999
        val threads = q["threads"]?.toIntOrNull() ?: 4
        val chars = q["chars"]?.toIntOrNull() ?: 22000
        val genTokens = q["tokens"]?.toIntOrNull() ?: 64

        if (!LlmEngine.tryAcquire()) {
            return json(JSONObject().put("ok", false).put("error", "busy: another generation is running"))
        }
        try {
            return benchLocked(unit, layers, threads, chars, genTokens)
        } finally {
            LlmEngine.release()
        }
    }

    private fun benchLocked(unit: String, layers: Int, threads: Int, chars: Int, genTokens: Int): Response {
        val ok = LlmEngine.loadWith(unit, layers, threads) { log(it) }
        if (!ok) {
            return json(JSONObject().put("ok", false).put("error", "load failed for $unit/$layers"))
        }
        val text = "這是一段用來測試速度的長文字內容。".repeat(chars / 17)
        val t0 = System.currentTimeMillis()
        return try {
            val r = LlmEngine.generate(
                messages = listOf("user" to text),
                toolsJson = null,
                enableThinking = false,
                maxTokens = genTokens,
                onToken = {},
                isCancelled = { false },
            )
            val out = JSONObject()
                .put("ok", true)
                .put("unit", unit)
                .put("layers", layers)
                .put("threads", threads)
                .put("promptChars", r.promptChars)
                .put("promptTokens", r.actualPromptTokens)
                .put("genTokens", r.generatedTokens)
                .put("prefillMs", r.promptTimeMs)
                .put("prefillTps", r.prefillSpeed)
                .put("decodeMs", r.decodeTimeMs)
                .put("decodeTps", r.decodingSpeed)
                .put("ttftMs", r.ttftMs)
                .put("stop", r.stopReason)
                .put("wallMs", System.currentTimeMillis() - t0)
            log("BENCH $out")
            json(out)
        } catch (e: Exception) {
            Log.e("GeniexServer", "bench failed", e)
            log("BENCH ERROR: ${e.message}")
            json(JSONObject().put("ok", false).put("error", e.message ?: "bench failed"))
        }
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

        // Trim history if the prompt would exceed the context window.
        // Keep the system message (index 0) and the newest turns.
        run {
            val budget = LlmEngine.nCtx - 1024
            var est = LlmEngine.estimateTokens(
                messages.joinToString("\n") { it.second } + (toolsJson ?: "")
            )
            var dropFrom = if (messages.isNotEmpty() && messages[0].first == "system") 1 else 0
            while (est > budget && dropFrom < messages.size - 1) {
                val removed = messages[dropFrom]
                messages.removeAt(dropFrom)
                est = LlmEngine.estimateTokens(
                    messages.joinToString("\n") { it.second } + (toolsJson ?: "")
                )
                log("trimmed history: dropped ${removed.first} msg (${removed.second.length} chars), prompt~$est tok")
            }
            if (est > budget) {
                log("!! STILL OVER BUDGET prompt~$est > $budget — dropping tools")
            }
        }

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
            if (!acquireEngine()) {
                return jsonBusy()
            }
            try {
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
            } finally {
                LlmEngine.release()
            }
        }

        // ---- Real SSE streaming: frames are written to a pipe as tokens arrive ----
        // Acquire the engine BEFORE opening the stream: if we handed back a chunked
        // response and only then found the engine busy, the client would get an
        // empty 200 stream ("empty response" on Minis). On wait timeout we return
        // a proper HTTP 503 so the client can retry.
        if (!acquireEngine()) {
            return jsonBusy()
        }
        val pipeOut = PipedOutputStream()
        val pipeIn = PipedInputStream(pipeOut, 1 shl 16)

        scope.launch {
            try {
                writeFrame(pipeOut, id, created, model, JSONObject().put("role", "assistant"), null)
                val sb = StringBuilder()
                val filter = ToolCallParser.StreamFilter()
                val r = LlmEngine.generate(
                    messages = messages, toolsJson = toolsJson, enableThinking = false,
                    maxTokens = maxTokens,
                    onToken = { t ->
                        sb.append(t)
                        // Strip tool-call markers from the visible content stream.
                        val clean = filter.feed(t)
                        if (clean.isNotEmpty()) {
                            writeFrame(pipeOut, id, created, model, JSONObject().put("content", clean), null)
                        }
                    },
                    isCancelled = { false }
                )
                val tail = filter.finish()
                if (tail.isNotEmpty()) {
                    writeFrame(pipeOut, id, created, model, JSONObject().put("content", tail), null)
                }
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
                    // Never end the stream with zero content — clients surface that
                    // as "empty response" instead of a readable error.
                    writeFrame(pipeOut, id, created, model,
                        JSONObject().put("content", "[GenieX server error: ${e.message}]"), null)
                    writeFrame(pipeOut, id, created, model, JSONObject(), "stop")
                    pipeOut.write("data: [DONE]\n\n".toByteArray())
                    pipeOut.flush()
                } catch (_: Exception) {
                }
            } finally {
                LlmEngine.release()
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

package com.hgfs7273.geniexserver

import android.util.Log
import fi.iki.elonen.NanoHTTPD
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayInputStream

/**
 * Minimal OpenAI-compatible server:
 *   GET  /health
 *   GET  /v1/models
 *   POST /v1/chat/completions   (stream + non-stream)
 */
class ServerApi(private val port: Int, private val onStatus: (String) -> Unit) :
    NanoHTTPD("0.0.0.0", port) {

    private var idCounter = 0L

    override fun serve(session: IHTTPSession): Response {
        val uri = session.uri ?: "/"
        return try {
            when {
                uri == "/health" -> json(
                    JSONObject()
                        .put("status", if (LlmEngine.isModelReady.get()) "ok" else "loading")
                        .put("model", LlmEngine.modelName)
                )
                uri == "/v1/models" && session.method == Method.GET -> models()
                uri == "/v1/chat/completions" && session.method == Method.POST -> chatCompletions(session)
                else -> newFixedLengthResponse(Response.Status.NOT_FOUND, "application/json", "{\"error\":\"not found\"}")
            }
        } catch (e: Exception) {
            Log.e("ServerApi", "error on $uri", e)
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
        val maxTokens = body.optInt("max_tokens", 512)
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

        if (!stream) {
            val text = LlmEngine.generate(
                messages = messages, toolsJson = toolsJson, enableThinking = false,
                maxTokens = maxTokens, onToken = {}, isCancelled = { false }
            )
            val (content, toolCalls) = ToolCallParser.split(text)
            val msg = JSONObject().put("role", "assistant").put("content", content)
            if (toolCalls != null) msg.put("tool_calls", toolCalls)
            val choice = JSONObject()
                .put("index", 0)
                .put("message", msg)
                .put("finish_reason", if (toolCalls != null) "tool_calls" else "stop")
            return json(
                JSONObject()
                    .put("id", id)
                    .put("object", "chat.completion")
                    .put("created", created)
                    .put("model", model)
                    .put("choices", JSONArray().put(choice))
                    .put("usage", JSONObject()
                        .put("prompt_tokens", 0)
                        .put("completion_tokens", 0)
                        .put("total_tokens", 0))
            )
        }

        // streaming (SSE): generate to completion, then emit as SSE frames.
        // Minis only needs the event-stream to open with valid frames;
        // token-by-token streaming can come in phase 2.
        val sb = StringBuilder()
        val full = LlmEngine.generate(
            messages = messages, toolsJson = toolsJson, enableThinking = false,
            maxTokens = maxTokens,
            onToken = { t -> sb.append(t); onStatus("streamed ${sb.length} chars") },
            isCancelled = { false }
        )
        val (content, toolCalls) = ToolCallParser.split(full)
        val frames = StringBuilder()
        // role frame
        frames.append("data: ").append(
            JSONObject()
                .put("id", id).put("object", "chat.completion.chunk").put("created", created).put("model", model)
                .put("choices", JSONArray().put(JSONObject()
                    .put("index", 0)
                    .put("delta", JSONObject().put("role", "assistant"))
                    .put("finish_reason", JSONObject.NULL)))
        ).append("\n\n")
        // content frames (chunked in ~32-char pieces)
        var i = 0
        while (i < content.length) {
            val piece = content.substring(i, minOf(i + 32, content.length))
            frames.append("data: ").append(
                JSONObject()
                    .put("id", id).put("object", "chat.completion.chunk").put("created", created).put("model", model)
                    .put("choices", JSONArray().put(JSONObject()
                        .put("index", 0)
                        .put("delta", JSONObject().put("content", piece))
                        .put("finish_reason", JSONObject.NULL)))
            ).append("\n\n")
            i += 32
        }
        // tool_calls frame if any
        if (toolCalls != null) {
            frames.append("data: ").append(
                JSONObject()
                    .put("id", id).put("object", "chat.completion.chunk").put("created", created).put("model", model)
                    .put("choices", JSONArray().put(JSONObject()
                        .put("index", 0)
                        .put("delta", JSONObject().put("tool_calls", toolCalls))
                        .put("finish_reason", JSONObject.NULL)))
            ).append("\n\n")
        }
        frames.append("data: ").append(
            JSONObject()
                .put("id", id).put("object", "chat.completion.chunk").put("created", created).put("model", model)
                .put("choices", JSONArray().put(JSONObject()
                    .put("index", 0)
                    .put("delta", JSONObject())
                    .put("finish_reason", if (toolCalls != null) "tool_calls" else "stop")))
        ).append("\n\n")
        frames.append("data: [DONE]\n\n")
        return newFixedLengthResponse(Response.Status.OK, "text/event-stream", frames.toString())
    }
}

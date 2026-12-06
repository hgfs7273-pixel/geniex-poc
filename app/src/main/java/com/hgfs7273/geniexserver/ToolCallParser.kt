package com.hgfs7273.geniexserver

import org.json.JSONArray
import org.json.JSONObject

/**
 * Parses Qwen3 Hermes-style tool calls out of raw model text.
 *
 * Qwen3 (as templated by the GenieX SDK) emits:
 *    <tool_call>
 *     {"name": "get_current_time", "arguments": {}}
 *    </tool_call>
 *
 * Some templates instead use the pipe form:
 *     <|tool_call|>{...}<|/tool_call|>
 *
 * Both variants are supported. Pipe markers are built by concatenation so this
 * source stays free of literal special sequences for that variant.
 */
object ToolCallParser {
    private val PLAIN_OPEN = "<" + "tool_call>"
    private val PLAIN_CLOSE = "<" + "/tool_call>"
    private val PIPE_OPEN = "<|" + "tool_call|>"
    private val PIPE_CLOSE = "<|" + "/tool_call|>"

    internal class Marker(val open: String, val close: String)

    private val markers = listOf(
        Marker(PLAIN_OPEN, PLAIN_CLOSE),
        Marker(PIPE_OPEN, PIPE_CLOSE)
    )

    /** Longest marker length, used to hold back partial markers across token boundaries. */
    private val maxMarkerLen = markers.maxOf { it.open.length.coerceAtLeast(it.close.length) }

    /** Returns Pair(visibleContent, toolCallsJsonArrayOrNull). */
    fun split(text: String): Pair<String, JSONArray?> {
        val calls = JSONArray()
        val visible = StringBuilder()
        var rest = text
        while (true) {
            var openIdx = -1
            var marker: Marker? = null
            for (m in markers) {
                val i = rest.indexOf(m.open)
                if (i >= 0 && (openIdx < 0 || i < openIdx)) {
                    openIdx = i
                    marker = m
                }
            }
            if (openIdx < 0) {
                visible.append(rest)
                break
            }
            val mk = marker ?: break
            visible.append(rest.substring(0, openIdx))
            val e = rest.indexOf(mk.close, openIdx)
            if (e < 0) {
                visible.append(rest.substring(openIdx))
                break
            }
            val payload = rest.substring(openIdx + mk.open.length, e).trim()
            rest = rest.substring(e + mk.close.length)
            val call = parseCall(payload, calls.length())
            if (call != null) calls.put(call)
            else visible.append(mk.open).append(payload).append(mk.close)
        }
        return visible.toString().trim() to (if (calls.length() > 0) calls else null)
    }

    private fun parseCall(payload: String, index: Int): JSONObject? {
        return try {
            val o = JSONObject(payload)
            val name = o.optString("name", "")
            if (name.isEmpty()) {
                null
            } else {
                val argsRaw = o.opt("arguments") ?: o.opt("parameters")
                val args = when {
                    argsRaw == null || argsRaw === JSONObject.NULL -> JSONObject()
                    argsRaw is JSONObject -> argsRaw
                    argsRaw is String -> try { JSONObject(argsRaw) } catch (e: Exception) { JSONObject() }
                    else -> JSONObject()
                }
                JSONObject()
                    .put("index", index)
                    .put("id", "call_" + System.nanoTime() + "_" + index)
                    .put("type", "function")
                    .put(
                        "function",
                        JSONObject()
                            .put("name", name)
                            .put("arguments", args.toString())
                    )
            }
        } catch (ex: Exception) {
            null
        }
    }

    /**
     * Streaming counterpart of [split]: removes marker blocks (and their JSON
     * payload) from the token stream so raw markers never reach the client as
     * visible content. Keeps real streaming for ordinary prose.
     */
    class StreamFilter {
        private val pending = StringBuilder()
        private var suppress = false
        private var closeMarker: String? = null

        /** Feed one token; returns the text that is safe to emit now. */
        fun feed(token: String): String {
            pending.append(token)
            val out = StringBuilder()
            while (true) {
                if (suppress) {
                    val close = closeMarker ?: break
                    val ci = pending.indexOf(close)
                    if (ci < 0) {
                        // Keep only the tail that may be the start of the close marker.
                        val keep = minOf(pending.length, close.length - 1)
                        if (pending.length > keep) pending.delete(0, pending.length - keep)
                        break
                    }
                    pending.delete(0, ci + close.length)
                    suppress = false
                    closeMarker = null
                    continue
                }
                var openIdx = -1
                var marker: Marker? = null
                for (m in markers) {
                    val i = pending.indexOf(m.open)
                    if (i >= 0 && (openIdx < 0 || i < openIdx)) {
                        openIdx = i
                        marker = m
                    }
                }
                if (openIdx >= 0 && marker != null) {
                    val mk = marker
                    out.append(pending.substring(0, openIdx))
                    pending.delete(0, openIdx + mk.open.length)
                    suppress = true
                    closeMarker = mk.close
                    continue
                }
                // No complete marker yet: emit everything but a tail that could be
                // the beginning of a marker split across token boundaries.
                val keep = maxMarkerLen - 1
                if (pending.length > keep) {
                    out.append(pending.substring(0, pending.length - keep))
                    pending.delete(0, pending.length - keep)
                }
                break
            }
            return out.toString()
        }

        /** Flush remaining visible text at end of stream. */
        fun finish(): String {
            val rest = pending.toString()
            pending.setLength(0)
            return if (suppress) "" else rest
        }
    }
}

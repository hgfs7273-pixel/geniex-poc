package com.hgfs7273.geniexserver

import org.json.JSONArray
import org.json.JSONObject

/**
 * Parses Qwen3 Hermes-style tool calls out of raw model text.
 * Markers are built by concatenation to keep this source free of literal
 * special sequences.
 */
object ToolCallParser {
    private val OPEN = "<|" + "tool_call|>"
    private val CLOSE = "<|" + "/tool_call|>"

    /** Returns Pair(visibleContent, toolCallsJsonArrayOrNull). */
    fun split(text: String): Pair<String, JSONArray?> {
        if (!text.contains(OPEN)) return text to null
        val calls = JSONArray()
        val visible = StringBuilder()
        var rest = text
        while (true) {
            val s = rest.indexOf(OPEN)
            if (s < 0) {
                visible.append(rest)
                break
            }
            visible.append(rest.substring(0, s))
            val e = rest.indexOf(CLOSE, s)
            if (e < 0) {
                visible.append(rest.substring(s))
                break
            }
            val payload = rest.substring(s + OPEN.length, e).trim()
            rest = rest.substring(e + CLOSE.length)
            try {
                val o = JSONObject(payload)
                val name = o.optString("name")
                val args = o.opt("arguments")
                calls.put(
                    JSONObject()
                        .put("id", "call_" + System.nanoTime() + "_" + calls.length())
                        .put("type", "function")
                        .put(
                            "function",
                            JSONObject()
                                .put("name", name)
                                .put("arguments", (args as? JSONObject ?: JSONObject(args.toString())).toString())
                        )
                )
            } catch (ex: Exception) {
                visible.append(OPEN).append(payload).append(CLOSE)
            }
        }
        return visible.toString().trim() to (if (calls.length() > 0) calls else null)
    }
}

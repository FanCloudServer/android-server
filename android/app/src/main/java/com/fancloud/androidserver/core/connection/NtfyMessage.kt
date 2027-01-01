package com.fancloud.androidserver.core.connection

import org.json.JSONObject

data class NtfyMessage(
    val id: String,
    val time: Long,
    val topic: String,
    val title: String,
    val body: String,
    val priority: Int,
    val tags: List<String>,
    val rawJson: String,
) {
    companion object {
        fun parseOrNull(raw: String): NtfyMessage? =
            runCatching { parseOrNull(raw, JSONObject(raw)) }.getOrNull()

        fun parseOrNull(raw: String, obj: JSONObject): NtfyMessage? {
            if (obj.optString("event") != "message") return null

            val tagsArr = obj.optJSONArray("tags")
            val tags = buildList {
                if (tagsArr != null) {
                    for (i in 0 until tagsArr.length()) {
                        add(tagsArr.optString(i))
                    }
                }
            }

            val topic = obj.optString("topic")
            return NtfyMessage(
                id = obj.optString("id"),
                time = obj.optLong("time", System.currentTimeMillis() / 1000L),
                topic = topic,
                title = obj.optString("title").ifBlank { topic },
                body = obj.optString("message"),
                priority = obj.optInt("priority", 3),
                tags = tags,
                rawJson = raw,
            )
        }
    }
}

package com.fancloud.androidserver.plugins.clipboard

import com.fancloud.androidserver.core.config.ServerConfig
import com.fancloud.androidserver.core.runtime.AppRuntime
import okhttp3.Credentials
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject

data class RemoteClipboardProfile(
    val type: String,
    val clipboard: String,
    val file: String,
)

object SyncClipboardClient {
    private val jsonMediaType = "application/json; charset=utf-8".toMediaType()

    fun uploadText(config: ServerConfig, text: String): Result<String> {
        if (!config.isSyncClipboardConfigured()) {
            return Result.failure(IllegalStateException("SyncClipboard 未配置"))
        }

        val hash = ClipboardLoopGuard.computeHash("Text", text, "")
        // Reserve ticket before network call so fast echoes are caught; roll back immediately on failure
        val ticketId = ClipboardLoopGuard.beginLocalUpload(hash)

        return runCatching {
            val payload = JSONObject().apply {
                put("Type", "Text")
                put("Clipboard", text)
                put("File", "")
            }.toString()

            val req = Request.Builder()
                .url("${config.normalizedSyncClipboardUrl()}/SyncClipboard.json")
                .header(
                    "Authorization",
                    Credentials.basic(config.syncClipboardUser, config.syncClipboardPass, Charsets.UTF_8),
                )
                .put(payload.toRequestBody(jsonMediaType))
                .build()

            AppRuntime.httpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) error("HTTP ${resp.code}")
                hash
            }
        }.onFailure {
            ClipboardLoopGuard.cancelLocalUpload(ticketId)
        }
    }

    fun fetchLatest(config: ServerConfig): Result<RemoteClipboardProfile> = runCatching {
        require(config.isSyncClipboardConfigured()) { "SyncClipboard 未配置" }

        val req = Request.Builder()
            .url("${config.normalizedSyncClipboardUrl()}/SyncClipboard.json")
            .header(
                "Authorization",
                Credentials.basic(config.syncClipboardUser, config.syncClipboardPass, Charsets.UTF_8),
            )
            .get()
            .build()

        AppRuntime.httpClient.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) error("HTTP ${resp.code}")
            val body = resp.body?.string().orEmpty()
            val obj = JSONObject(body)
            RemoteClipboardProfile(
                type = obj.optString("Type").ifBlank { obj.optString("type", "Text") },
                clipboard = obj.optString("Clipboard").ifBlank { obj.optString("clipboard") },
                file = obj.optString("File").ifBlank { obj.optString("file") },
            )
        }
    }
}

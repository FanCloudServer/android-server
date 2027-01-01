package com.fancloud.androidserver.plugins.clipboard

import com.fancloud.androidserver.core.config.ServerConfig
import okhttp3.Credentials
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Test

class SyncClipboardClientTest {
    @Test
    fun authenticatedUploadAndExternalDownloadKeepBasePath() {
        MockWebServer().use { server ->
            val config = ServerConfig(
                syncClipboardUrl = server.url("/sync/").toString(),
                syncClipboardUser = "test",
                syncClipboardPass = "test-password",
            )
            val text = "你好 🌍\n"
            server.enqueue(MockResponse())
            server.enqueue(MockResponse().setBody(
                """{"type":"Text","text":"你好","hasData":true,"dataName":"a #1.txt"}"""
            ))
            server.enqueue(MockResponse().setBody(text))
            try {
                assertEquals(ClipboardLoopGuard.computeHash("Text", text, ""),
                    SyncClipboardClient.uploadText(config, text).getOrThrow())
                assertEquals(text, SyncClipboardClient.fetchLatest(config).getOrThrow().clipboard)
                val requests = List(3) { server.takeRequest() }
                val upload = requests.first()
                assertEquals("PUT", upload.method)
                val body = JSONObject(upload.body.readUtf8())
                assertEquals(text, body.getString("Text"))
                assertEquals(text, body.getString("Clipboard"))
                assertEquals(listOf("/sync/SyncClipboard.json", "/sync/SyncClipboard.json",
                    "/sync/file/a%20%231.txt"), requests.map { it.path })
                for (request in requests) {
                    assertEquals(Credentials.basic(config.syncClipboardUser, config.syncClipboardPass),
                        request.getHeader("Authorization"))
                }
            } finally {
                ClipboardLoopGuard.clear()
            }
        }
    }
}

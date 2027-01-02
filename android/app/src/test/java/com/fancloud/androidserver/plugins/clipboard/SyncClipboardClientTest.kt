package com.fancloud.androidserver.plugins.clipboard

import com.fancloud.androidserver.core.config.ServerConfig
import okhttp3.Credentials
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.Buffer
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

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

    @Test
    fun uploadAndDownloadMediaVerifyHashesAndEchoGuard() {
        MockWebServer().use { server ->
            val config = ServerConfig(
                syncClipboardUrl = server.url("/sync/").toString(),
                syncClipboardUser = "test",
                syncClipboardPass = "test-password",
            )
            val tmpDir = Files.createTempDirectory("clip-media-test").toFile()
            try {
                val srcBytes = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A, 1, 2, 3, 4)
                val srcFile = File(tmpDir, "demo.png").apply { writeBytes(srcBytes) }
                val expectedTransferHash = SyncClipboardProfile.computeBytesSha256Upper(srcBytes)
                val expectedProfileHash = SyncClipboardProfile.computeFileProfileHash("demo.png", expectedTransferHash)

                // 1. Upload: PUT /file/demo.png then PUT /SyncClipboard.json
                server.enqueue(MockResponse().setResponseCode(200))
                server.enqueue(MockResponse().setResponseCode(200))

                val uploaded = SyncClipboardClient.uploadMedia(
                    config = config,
                    type = "Image",
                    fileName = "demo.png",
                    file = srcFile,
                    mimeType = "image/png",
                ).getOrThrow()

                assertEquals("Image", uploaded.type)
                assertEquals("demo.png", uploaded.fileName)
                assertEquals(expectedTransferHash, uploaded.transferDataHash)
                assertEquals(expectedProfileHash, uploaded.profileHash)
                assertTrue(ClipboardLoopGuard.consumeIfLocalEcho(uploaded.signalHash))

                val putFileReq = server.takeRequest()
                assertEquals("PUT", putFileReq.method)
                assertEquals("/sync/file/demo.png", putFileReq.path)
                assertArrayEquals(srcBytes, putFileReq.body.readByteArray())

                val putJsonReq = server.takeRequest()
                assertEquals("PUT", putJsonReq.method)
                assertEquals("/sync/SyncClipboard.json", putJsonReq.path)
                val dto = JSONObject(putJsonReq.body.readUtf8())
                assertEquals("Image", dto.getString("Type"))
                assertEquals("demo.png", dto.getString("DataName"))
                assertEquals(expectedProfileHash, dto.getString("Hash"))
                assertEquals(expectedTransferHash, dto.getString("TransferDataHash"))
                assertEquals(true, dto.getBoolean("HasData"))

                // 2. Download current media with hash verification
                server.enqueue(
                    MockResponse()
                        .addHeader("Content-Type", "image/png")
                        .setBody(Buffer().write(srcBytes)),
                )
                val destFile = File(tmpDir, "downloaded.png")
                val downloaded = SyncClipboardClient.downloadCurrentMedia(
                    config = config,
                    fileName = "demo.png",
                    destFile = destFile,
                    expectedTransferHash = expectedTransferHash,
                    expectedProfileHash = expectedProfileHash,
                    type = "Image",
                ).getOrThrow()
                assertArrayEquals(srcBytes, downloaded.file.readBytes())
                assertEquals(expectedTransferHash, downloaded.transferDataHash)

                // 3. Download history media rejects mismatched header hash
                val profileId = SyncClipboardProfile.profileId("Image", expectedProfileHash)
                server.enqueue(
                    MockResponse()
                        .addHeader(SyncClipboardClient.HEADER_TRANSFER_DATA_HASH, "0".repeat(64))
                        .setBody(Buffer().write(srcBytes)),
                )
                val badRes = SyncClipboardClient.downloadHistoryMedia(
                    config = config,
                    profileId = profileId,
                    fileName = "demo.png",
                    destFile = File(tmpDir, "bad.png"),
                    expectedProfileHash = expectedProfileHash,
                    type = "Image",
                )
                assertTrue(badRes.isFailure)
            } finally {
                ClipboardLoopGuard.clear()
                tmpDir.deleteRecursively()
            }
        }
    }
}

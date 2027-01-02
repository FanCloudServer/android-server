package com.fancloud.androidserver.plugins.clipboard

import com.fancloud.androidserver.core.config.ServerConfig
import com.fancloud.androidserver.plugins.clipboard.data.AlignmentState
import com.fancloud.androidserver.plugins.clipboard.data.ClipboardHistoryEntity
import com.fancloud.androidserver.plugins.clipboard.data.ClipboardHistoryMerger
import com.fancloud.androidserver.plugins.clipboard.data.ClipboardSyncState
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ClipboardHistorySyncTest {

    @Test
    fun contentHashMatchesOfficialSyncClipboardUtf8UppercaseSha256() {
        val hash = SyncClipboardProfile.computeContentHash("hello")
        assertEquals("2CF24DBA5FB0A30E26E83B2AC5B9E29E1B161E5C1FA7425E73043362938B9824", hash)
        assertEquals("Text-$hash", SyncClipboardProfile.profileId("Text", hash))
    }

    @Test
    fun testConnectionProbesVersionCapabilitiesAndSnapshot() {
        MockWebServer().use { server ->
            val cfg = ServerConfig(
                syncClipboardUrl = server.url("/sync/").toString(),
                syncClipboardUser = "alice",
                syncClipboardPass = "pw",
            )
            server.enqueue(MockResponse().setBody("\"3.3.6\""))
            server.enqueue(
                MockResponse().setBody(
                    """{"historySync":true,"historyTags":true,"historyTitle":true}""",
                ),
            )
            server.enqueue(
                MockResponse().setBody(
                    """{"type":"Text","hash":"2CF24DBA5FB0A30E26E83B2AC5B9E29E1B161E5C1FA7425E73043362938B9824","text":"hello","hasData":false,"size":5,"syncedAt":"2026-10-09T15:30:00+08:00"}""",
                ),
            )

            val report = SyncClipboardClient.testConnection(cfg).getOrThrow()
            assertEquals("3.3.6", report.version)
            assertTrue(report.capabilities.historySync)
            assertTrue(report.capabilities.historyTags)
            assertTrue(report.capabilities.historyTitle)
            assertEquals("hello", report.snapshot?.text)
            assertEquals(
                "2CF24DBA5FB0A30E26E83B2AC5B9E29E1B161E5C1FA7425E73043362938B9824",
                report.snapshot?.resolvedContentHash(),
            )
            assertEquals(
                listOf("/sync/api/version", "/sync/api/capabilities", "/sync/SyncClipboard.json"),
                List(3) { server.takeRequest().path },
            )
        }
    }

    @Test
    fun queryHistoryAndDownloadTransferDataVerifyHeaderHash() {
        MockWebServer().use { server ->
            val cfg = ServerConfig(
                syncClipboardUrl = server.url("/").toString(),
                syncClipboardUser = "alice",
                syncClipboardPass = "pw",
            )
            val fullLongText = "hello"
            val hash = SyncClipboardProfile.computeContentHash(fullLongText)
            val profileId = SyncClipboardProfile.profileId("Text", hash)

            server.enqueue(
                MockResponse().setBody(
                    """
                    [
                      {
                        "hash": "$hash",
                        "text": "he",
                        "type": "Text",
                        "title": "长文本标题",
                        "tags": ["work"],
                        "createTime": "2026-12-20T10:00:00Z",
                        "lastModified": "2026-12-20T10:00:00Z",
                        "lastAccessed": "2026-12-20T10:05:00Z",
                        "starred": true,
                        "pinned": false,
                        "size": 5,
                        "hasData": true,
                        "isDeleted": false
                      },
                      {
                        "hash": "DELETED_ITEM",
                        "text": "skip",
                        "type": "Text",
                        "isDeleted": true
                      }
                    ]
                    """.trimIndent(),
                ),
            )
            server.enqueue(
                MockResponse()
                    .addHeader(SyncClipboardClient.HEADER_TRANSFER_DATA_HASH, hash)
                    .setBody(fullLongText),
            )
            server.enqueue(
                MockResponse()
                    .addHeader(SyncClipboardClient.HEADER_TRANSFER_DATA_HASH, "0".repeat(64))
                    .setBody(fullLongText),
            )

            val records = SyncClipboardClient.queryHistory(cfg, page = 1).getOrThrow()
            assertEquals(1, records.size)
            assertEquals(profileId, records[0].profileId)
            assertEquals("长文本标题", records[0].title)
            assertTrue(records[0].starred)
            assertTrue(records[0].hasData)

            val downloaded = SyncClipboardClient.downloadHistoryText(cfg, profileId, hash).getOrThrow()
            assertEquals(fullLongText, downloaded)

            val badHashRes = SyncClipboardClient.downloadHistoryText(cfg, profileId, hash)
            assertTrue(badHashRes.isFailure)
        }
    }

    @Test
    fun mergePlanReconcilesSignalPlaceholdersAndPreservesLocalOnlyAndCachedContent() {
        val shortHash = SyncClipboardProfile.computeContentHash("short")
        val longHash = SyncClipboardProfile.computeContentHash("very long text")

        val signalPlaceholder = ClipboardHistoryEntity(
            profileId = "signal-abc",
            type = "Text",
            contentHash = "",
            signalHash = ClipboardLoopGuard.computeHash("Text", "short", ""),
            fullText = null,
            hasData = true,
            syncState = ClipboardSyncState.SERVER_ONLY.name,
        )
        val cachedLong = ClipboardHistoryEntity(
            profileId = SyncClipboardProfile.profileId("Text", longHash),
            type = "Text",
            contentHash = longHash,
            previewText = "very",
            fullText = "very long text",
            hasData = true,
            syncState = ClipboardSyncState.SYNCED.name,
            autoWritten = true,
        )

        val remote = listOf(
            RemoteHistoryRecord(
                profileId = SyncClipboardProfile.profileId("Text", shortHash),
                type = "Text",
                hash = shortHash,
                text = "short",
                title = null,
                tags = emptyList(),
                createTimeMs = 1000L,
                lastModifiedMs = 1000L,
                lastAccessedMs = 2000L,
                starred = false,
                pinned = false,
                size = 5,
                hasData = false,
                isDeleted = false,
            ),
            RemoteHistoryRecord(
                profileId = SyncClipboardProfile.profileId("Text", longHash),
                type = "Text",
                hash = longHash,
                text = "very",
                title = "Long Note",
                tags = listOf("ops"),
                createTimeMs = 1000L,
                lastModifiedMs = 1500L,
                lastAccessedMs = 1500L,
                starred = true,
                pinned = true,
                size = 14,
                hasData = true,
                isDeleted = false,
            ),
            RemoteHistoryRecord(
                profileId = SyncClipboardProfile.profileId("Text", "F".repeat(64)),
                type = "Text",
                hash = "F".repeat(64),
                text = "remote only preview",
                title = null,
                tags = emptyList(),
                createTimeMs = 900L,
                lastModifiedMs = 900L,
                lastAccessedMs = 900L,
                starred = false,
                pinned = false,
                size = 20000,
                hasData = true,
                isDeleted = false,
            ),
        )

        val plan = ClipboardHistoryMerger.buildMergePlan(listOf(signalPlaceholder, cachedLong), remote)
        assertEquals(listOf("signal-abc"), plan.obsoleteSignalIds)
        assertEquals(3, plan.toUpsert.size)

        val mergedShort = plan.toUpsert.first { it.contentHash == shortHash }
        assertEquals(ClipboardSyncState.SYNCED, mergedShort.stateEnum)
        assertEquals("short", mergedShort.fullText)

        val mergedLong = plan.toUpsert.first { it.contentHash == longHash }
        assertEquals(ClipboardSyncState.SYNCED, mergedLong.stateEnum)
        assertEquals("very long text", mergedLong.fullText)
        assertTrue(mergedLong.autoWritten)
        assertEquals("Long Note", mergedLong.title)

        val mergedServerOnly = plan.toUpsert.first { it.contentHash == "F".repeat(64) }
        assertEquals(ClipboardSyncState.SERVER_ONLY, mergedServerOnly.stateEnum)
        assertNull(mergedServerOnly.fullText)
    }

    @Test
    fun mergePlanReconcilesRustBridgeMediaSignalPlaceholders() {
        val hashA = "A84143F00FC65ACF400EB3CCA59D26A9911536EE32FBD2FFAB5E528201F12B8A"
        val hashB = "85A835D90DB7E35C36C66DE7D65B51A3C3F994EA0DEC4FD00D2AEDD17DC15F3B"
        val bridgeSigA = ClipboardLoopGuard.computeHash("File", "code_artifact.html", "code_artifact.html", hashA)
        val bridgeSigB = ClipboardLoopGuard.computeHash("File", "card-template-config.json", "card-template-config.json", hashB)

        val placeholderA = ClipboardHistoryEntity(
            profileId = "signal-$bridgeSigA",
            type = "File",
            contentHash = "",
            signalHash = bridgeSigA,
            fileName = "",
            previewText = "",
            hasData = true,
            syncState = ClipboardSyncState.SYNC_ERROR.name,
            lastError = "媒体下载失败: HTTP 404",
        )
        val placeholderB = ClipboardHistoryEntity(
            profileId = "signal-$bridgeSigB",
            type = "File",
            contentHash = "",
            signalHash = bridgeSigB,
            fileName = "",
            previewText = "",
            hasData = true,
            syncState = ClipboardSyncState.SYNC_ERROR.name,
            lastError = "媒体下载失败: HTTP 404",
        )

        val remote = listOf(
            RemoteHistoryRecord(
                profileId = SyncClipboardProfile.profileId("File", hashA),
                type = "File",
                hash = hashA,
                text = "code_artifact.html",
                title = null,
                tags = emptyList(),
                createTimeMs = 1000L,
                lastModifiedMs = 2000L,
                lastAccessedMs = 2000L,
                starred = false,
                pinned = false,
                size = 116558L,
                hasData = true,
                isDeleted = false,
            ),
            RemoteHistoryRecord(
                profileId = SyncClipboardProfile.profileId("File", hashB),
                type = "File",
                hash = hashB,
                text = "card-template-config.json",
                title = null,
                tags = emptyList(),
                createTimeMs = 1000L,
                lastModifiedMs = 1500L,
                lastAccessedMs = 1500L,
                starred = false,
                pinned = false,
                size = 1958631L,
                hasData = true,
                isDeleted = false,
            ),
        )

        val plan = ClipboardHistoryMerger.buildMergePlan(listOf(placeholderA, placeholderB), remote)
        assertEquals(setOf("signal-$bridgeSigA", "signal-$bridgeSigB"), plan.obsoleteSignalIds.toSet())
        assertEquals(2, plan.toUpsert.size)

        val mergedA = plan.toUpsert.first { it.contentHash == hashA }
        assertEquals("code_artifact.html", mergedA.fileName)
        assertEquals("code_artifact.html", mergedA.previewText)
        assertEquals(116558L, mergedA.size)
        assertEquals(ClipboardSyncState.SERVER_ONLY, mergedA.stateEnum)
        assertNull(mergedA.lastError)

        val mergedB = plan.toUpsert.first { it.contentHash == hashB }
        assertEquals("card-template-config.json", mergedB.fileName)
        assertEquals(1958631L, mergedB.size)
    }

    @Test
    fun alignmentDetectsInSyncCloudNewerAndEmptyLocal() {
        val h1 = SyncClipboardProfile.computeContentHash("alpha")
        val h2 = SyncClipboardProfile.computeContentHash("beta")

        assertEquals(AlignmentState.NOT_CONFIGURED, ClipboardHistoryMerger.computeAlignment(false, h1, h1))
        assertEquals(AlignmentState.IN_SYNC, ClipboardHistoryMerger.computeAlignment(true, h1, h1.lowercase()))
        assertEquals(AlignmentState.CLOUD_NEWER, ClipboardHistoryMerger.computeAlignment(true, h1, h2))
        assertEquals(AlignmentState.LOCAL_EMPTY, ClipboardHistoryMerger.computeAlignment(true, null, h2))
        assertEquals(AlignmentState.UNKNOWN, ClipboardHistoryMerger.computeAlignment(true, h1, null))
        assertFalse(SyncClipboardClient.isVersionAtLeast3("2.9.1"))
        assertTrue(SyncClipboardClient.isVersionAtLeast3("v3.3.6"))
    }

    @Test
    fun historyStorageTrimsUnpinnedOldEntriesBeyondCapacityWhileKeepingPinned() = kotlinx.coroutines.test.runTest {
        val storage = com.fancloud.androidserver.plugins.clipboard.data.InMemoryClipboardHistoryStorage(maxStoredRows = 3)
        val pinnedOld = ClipboardHistoryMerger.buildLocalTextEntity("pinned", ClipboardSyncState.SYNCED, nowMs = 100L)
            .copy(pinned = true)
        storage.upsert(pinnedOld)
        for (i in 1..4) {
            storage.upsert(
                ClipboardHistoryMerger.buildLocalTextEntity("item-$i", ClipboardSyncState.SYNCED, nowMs = i * 1_000L),
            )
        }

        val all = storage.getAllSnapshot()
        assertEquals(3, all.size)
        assertTrue(all.any { it.fullText == "pinned" })
        assertTrue(all.any { it.fullText == "item-4" })
        assertTrue(all.any { it.fullText == "item-3" })
        assertFalse(all.any { it.fullText == "item-1" })
    }
}

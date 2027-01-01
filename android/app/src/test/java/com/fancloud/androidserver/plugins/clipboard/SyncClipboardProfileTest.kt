package com.fancloud.androidserver.plugins.clipboard

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class SyncClipboardProfileTest {
    private fun parse(json: String) = SyncClipboardProfile.decode(json) { error("unexpected download") }

    @Test
    fun modernAndLegacySnapshotsMatchBridge() {
        val text = "  你好🌐\n"
        val expected = RemoteClipboardProfile("Text", text, "")
        for (key in listOf("text", "Text", "clipboard", "Clipboard")) {
            val dto = JSONObject().put("type", "Text").put(key, text)
                .put("dataName", JSONObject.NULL).put("hasData", false)
            assertEquals(expected, parse(dto.toString()))
        }
        assertEquals("", parse("""{"text":"","Clipboard":"stale"}""").clipboard)
        assertEquals("a.png", parse("""{"type":"Image","dataName":"a.png","hasData":true}""").file)
        assertEquals("b.png", parse("""{"Type":"Image","File":"b.png"}""").file)
    }

    @Test
    fun encodedTextSurvivesBothServerVersions() {
        val text = "一行\n\t🌐\""
        val obj = JSONObject(SyncClipboardProfile.encodeText(text))
        assertEquals("Text", obj.getString("Type"))
        assertEquals(false, obj.getBoolean("HasData"))
        assertEquals(text.length, obj.getInt("Size"))
        assertEquals(text, obj.getString("Text"))
        assertEquals(text, obj.getString("Clipboard"))
    }

    @Test
    fun encodedMediaMatchesSyncClipboard336AndLegacyFields() {
        val transferHash = SyncClipboardProfile.computeBytesSha256Upper("png-bytes".toByteArray())
        val profileHash = SyncClipboardProfile.computeFileProfileHash("shot.png", transferHash)
        assertEquals(
            SyncClipboardProfile.computeContentHash("shot.png|$transferHash"),
            profileHash,
        )

        val encoded = SyncClipboardProfile.encodeMedia(
            type = "Image",
            fileName = "shot.png",
            profileHash = profileHash,
            transferDataHash = transferHash,
            sizeBytes = 9L,
        )
        val obj = JSONObject(encoded)
        assertEquals("Image", obj.getString("Type"))
        assertEquals(profileHash, obj.getString("Hash"))
        assertEquals("shot.png", obj.getString("Text"))
        assertEquals("shot.png", obj.getString("DataName"))
        assertEquals(true, obj.getBoolean("HasData"))
        assertEquals(transferHash, obj.getString("TransferDataHash"))
        assertEquals(9L, obj.getLong("Size"))
        assertEquals("", obj.getString("Clipboard"))
        assertEquals("shot.png", obj.getString("File"))
    }

    @Test
    fun sanitizeFileNameProducesValidCrossPlatformNames() {
        val hash = "A".repeat(64)
        assertEquals("Image_${"A".repeat(32)}.png", SyncClipboardProfile.sanitizeFileName(null, "Image", hash))
        assertEquals("report_2027.pdf", SyncClipboardProfile.sanitizeFileName("dir/report:2027.pdf", "File", hash))
        assertTrue(SyncClipboardProfile.isValidTransferFileName("hello world.png"))
        assertFalse(SyncClipboardProfile.isValidTransferFileName("../escape.png"))
        assertFalse(SyncClipboardProfile.isValidTransferFileName("trailing."))
    }

    @Test
    fun externalTextUsesPreviewHashForHistoryAndCopiesVerifiedFullText() {
        val dto = """{"type":"Text","hasData":true,"text":"he","dataName":"a #1.txt",
            "hash":"2CF24DBA5FB0A30E26E83B2AC5B9E29E1B161E5C1FA7425E73043362938B9824"}"""
        val profile = SyncClipboardProfile.decode(dto) {
            assertEquals("a #1.txt", it)
            "hello".toByteArray()
        }
        val entry = ClipboardEntry(ClipboardLoopGuard.computeHash("Text", "he", "a #1.txt"),
            "Text", null, true, 2, "", 0)
        assertEquals(HistoryFetchOutcome.Matched("hello"), verifyHistoryFetch(entry, profile))
        assertEquals(HistoryFetchOutcome.RemoteOverwritten,
            verifyHistoryFetch(entry.copy(sha256 = "different"), profile))
        assertThrows(IllegalArgumentException::class.java) {
            SyncClipboardProfile.decode(dto) { "hello!".toByteArray() }
        }
    }

    @Test
    fun invalidResponsesNeverBecomeClipboardText() {
        assertThrows(IllegalStateException::class.java) { parse("""{"text":null}""") }
        assertThrows(IllegalStateException::class.java) { parse("""{"text":123}""") }
        assertThrows(IllegalArgumentException::class.java) {
            parse("""{"type":"Text","text":"preview","hasData":true,"dataName":"../a"}""")
        }
    }
}

package com.fancloud.androidserver.plugins.clipboard

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ClipboardSafetyTest {

    @Test
    fun statusSummaryNeverLeaksClipboardPlaintext() {
        val secretText = "sk-live-SUPER-SECRET-TOKEN-999"
        val entry = ClipboardEntry(
            sha256 = ClipboardLoopGuard.computeHash("Text", secretText, ""),
            type = "Text",
            resolvedText = secretText,
            truncated = false,
            textBytes = secretText.length,
            fileName = "",
            tsSec = 1_700_000_000L,
        )

        val summary = formatSafeClipboardStatusSummary(entry)
        assertNotNull(summary)
        assertFalse(summary!!.contains("sk-live"))
        assertFalse(summary.contains("SECRET"))
        assertTrue(summary.contains("剪贴板"))
    }

    @Test
    fun verifyHistoryFetchRejectsOverwrittenRemoteContent() {
        val oldText = "old-long-document-content"
        val newText = "brand-new-unrelated-text"
        val oldEntry = ClipboardEntry(
            sha256 = ClipboardLoopGuard.computeHash("Text", oldText, ""),
            type = "Text",
            resolvedText = null,
            truncated = true,
            textBytes = oldText.length,
            fileName = "",
            tsSec = 1_700_000_000L,
        )

        val staleOutcome = verifyHistoryFetch(
            entry = oldEntry,
            profile = RemoteClipboardProfile(type = "Text", clipboard = newText, file = ""),
        )
        assertEquals(HistoryFetchOutcome.RemoteOverwritten, staleOutcome)

        val matchedOutcome = verifyHistoryFetch(
            entry = oldEntry,
            profile = RemoteClipboardProfile(type = "Text", clipboard = oldText, file = ""),
        )
        assertEquals(HistoryFetchOutcome.Matched(oldText), matchedOutcome)
    }
}

package com.fancloud.androidserver.plugins.clipboard

import com.fancloud.androidserver.core.config.ConfigValidator
import com.fancloud.androidserver.core.config.ServerConfig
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
            autoWritten = true,
        )

        val summary = formatSafeClipboardStatusSummary(entry)
        assertNotNull(summary)
        assertFalse(summary!!.contains("sk-live"))
        assertFalse(summary.contains("SECRET"))
        assertTrue(summary.contains("已自动写入"))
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

    @Test
    fun evaluateAutoWriteRespectsToggleTypeSizeAndConfig() {
        val configured = ServerConfig(
            syncClipboardUrl = "https://clip.example.com",
            syncClipboardUser = "alice",
            syncClipboardPass = "secret",
            autoWriteClipboard = true,
            autoWriteMaxKb = 2, // 2048 bytes
        )

        val signalEntry = ClipboardEntry(
            sha256 = "h1",
            type = "Text",
            resolvedText = null,
            truncated = true,
            textBytes = 1024,
            fileName = "",
            tsSec = 1L,
        )
        assertEquals(AutoWriteDecision.Disabled, evaluateAutoWriteDecision(signalEntry, configured.copy(autoWriteClipboard = false)))
        assertEquals(AutoWriteDecision.FetchAndWrite, evaluateAutoWriteDecision(signalEntry, configured))
        assertEquals(
            AutoWriteDecision.SyncClipboardNotConfigured,
            evaluateAutoWriteDecision(signalEntry, configured.copy(syncClipboardUrl = "")),
        )

        val oversizedSignal = signalEntry.copy(textBytes = 3000)
        assertEquals(
            AutoWriteDecision.ExceedsLimit(3000, 2048),
            evaluateAutoWriteDecision(oversizedSignal, configured),
        )

        val imageEntry = signalEntry.copy(type = "Image", fileName = "a.png")
        assertEquals(AutoWriteDecision.NonText, evaluateAutoWriteDecision(imageEntry, configured))

        val inlineSmall = signalEntry.copy(resolvedText = "hello", truncated = false, textBytes = 5)
        assertEquals(AutoWriteDecision.WriteInline("hello"), evaluateAutoWriteDecision(inlineSmall, configured))

        // Multi-byte UTF-8 check: 1000 CJK chars = 3000 bytes > 2 KB
        val cjkText = "中".repeat(1000)
        assertTrue(exceedsAutoWriteLimit(cjkText, 2))
        assertFalse(exceedsAutoWriteLimit("中".repeat(500), 2))
    }

    @Test
    fun validatorRejectsOutOfRangeAutoWriteMaxKb() {
        val base = ServerConfig(
            ntfyUrl = "https://ntfy.example.com",
            alertTopicsCsv = "alerts",
            clipTopic = "sys-clip",
            syncClipboardUrl = "https://clip.example.com",
            syncClipboardUser = "alice",
        )
        assertFalse(ConfigValidator.validate(base.copy(autoWriteMaxKb = 0)).isValid)
        assertFalse(ConfigValidator.validateSyncClipboardSection(base.copy(autoWriteMaxKb = 1024)).isValid)
        assertTrue(ConfigValidator.validateSyncClipboardSection(base.copy(autoWriteMaxKb = 256)).isValid)

        assertFalse(ConfigValidator.validate(base.copy(autoWriteImageMaxMb = 0)).isValid)
        assertFalse(ConfigValidator.validateSyncClipboardSection(base.copy(autoWriteImageMaxMb = 50)).isValid)
        assertTrue(ConfigValidator.validateSyncClipboardSection(base.copy(autoWriteImageMaxMb = 10)).isValid)
    }

    @Test
    fun evaluateAutoWriteHandlesImageToggleSizeCapAndConfig() {
        val cfg = ServerConfig(
            syncClipboardUrl = "https://clip.example.com",
            syncClipboardUser = "alice",
            syncClipboardPass = "secret",
            autoWriteClipboard = false,
            autoWriteImage = true,
            autoWriteImageMaxMb = 5,
        )
        val imageEntry = ClipboardEntry(
            sha256 = "img-hash",
            type = "Image",
            resolvedText = null,
            truncated = false,
            textBytes = 0,
            fileName = "shot.png",
            tsSec = 1L,
            sizeBytes = 2L * 1024 * 1024,
        )

        assertEquals(AutoWriteDecision.FetchAndWriteImage, evaluateAutoWriteDecision(imageEntry, cfg))
        assertEquals(AutoWriteDecision.NonText, evaluateAutoWriteDecision(imageEntry, cfg.copy(autoWriteImage = false)))
        assertEquals(
            AutoWriteDecision.SyncClipboardNotConfigured,
            evaluateAutoWriteDecision(imageEntry, cfg.copy(syncClipboardUrl = "")),
        )
        assertEquals(
            AutoWriteDecision.ImageExceedsLimit(8L * 1024 * 1024, 5L * 1024 * 1024),
            evaluateAutoWriteDecision(imageEntry.copy(sizeBytes = 8L * 1024 * 1024), cfg),
        )
        // Unknown size from privacy signal (sizeBytes == 0) proceeds to snapshot check
        assertEquals(
            AutoWriteDecision.FetchAndWriteImage,
            evaluateAutoWriteDecision(imageEntry.copy(sizeBytes = 0L), cfg),
        )
    }

    @Test
    fun evaluateAutoWriteDefersTextAndImageWhileLockedWhenOnlyWhenUnlockedEnabled() {
        val cfg = ServerConfig(
            syncClipboardUrl = "https://clip.example.com",
            syncClipboardUser = "alice",
            syncClipboardPass = "secret",
            autoWriteClipboard = true,
            autoWriteMaxKb = 256,
            autoWriteImage = true,
            autoWriteImageMaxMb = 10,
            autoWriteOnlyWhenUnlocked = true,
        )
        val textSignal = ClipboardEntry(
            sha256 = "t1",
            type = "Text",
            resolvedText = null,
            truncated = true,
            textBytes = 128,
            fileName = "",
            tsSec = 1L,
        )
        val inlineText = textSignal.copy(resolvedText = "hello", truncated = false, textBytes = 5)
        val imageSignal = ClipboardEntry(
            sha256 = "i1",
            type = "Image",
            resolvedText = null,
            truncated = false,
            textBytes = 0,
            fileName = "shot.png",
            tsSec = 1L,
            sizeBytes = 1024L * 1024L,
        )

        // Locked: defers both text (signal/inline) and image
        assertEquals(AutoWriteDecision.DeferredUntilUnlock, evaluateAutoWriteDecision(textSignal, cfg, deviceUnlocked = false))
        assertEquals(AutoWriteDecision.DeferredUntilUnlock, evaluateAutoWriteDecision(inlineText, cfg, deviceUnlocked = false))
        assertEquals(AutoWriteDecision.DeferredUntilUnlock, evaluateAutoWriteDecision(imageSignal, cfg, deviceUnlocked = false))

        // Unlocked: proceeds normally
        assertEquals(AutoWriteDecision.FetchAndWrite, evaluateAutoWriteDecision(textSignal, cfg, deviceUnlocked = true))
        assertEquals(AutoWriteDecision.WriteInline("hello"), evaluateAutoWriteDecision(inlineText, cfg, deviceUnlocked = true))
        assertEquals(AutoWriteDecision.FetchAndWriteImage, evaluateAutoWriteDecision(imageSignal, cfg, deviceUnlocked = true))

        // Toggle disabled: writes even while locked
        val alwaysCfg = cfg.copy(autoWriteOnlyWhenUnlocked = false)
        assertEquals(AutoWriteDecision.FetchAndWrite, evaluateAutoWriteDecision(textSignal, alwaysCfg, deviceUnlocked = false))
        assertEquals(AutoWriteDecision.FetchAndWriteImage, evaluateAutoWriteDecision(imageSignal, alwaysCfg, deviceUnlocked = false))

        // Size cap still takes precedence over unlock deferral
        assertEquals(
            AutoWriteDecision.ImageExceedsLimit(12L * 1024 * 1024, 10L * 1024 * 1024),
            evaluateAutoWriteDecision(imageSignal.copy(sizeBytes = 12L * 1024 * 1024), cfg, deviceUnlocked = false),
        )
    }
}

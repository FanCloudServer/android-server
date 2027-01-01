package com.fancloud.androidserver.ui

import com.fancloud.androidserver.core.config.ConfigValidator
import com.fancloud.androidserver.core.config.ServerConfig
import com.fancloud.androidserver.ui.components.formatByteSize
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class UiFormattersTest {

    @Test
    fun formatByteSizeProducesReadableUnits() {
        assertEquals("0 B", formatByteSize(0))
        assertEquals("512 B", formatByteSize(512))
        assertEquals("1.8 KB", formatByteSize(1843))
        assertEquals("1.50 MB", formatByteSize(1572864))
    }

    @Test
    fun modularSectionValidatorsAllowIndependentEditing() {
        // User configures SyncClipboard before setting ntfyUrl
        val partialSc = ServerConfig(
            ntfyUrl = "",
            syncClipboardUrl = "https://clip.example.com",
            syncClipboardUser = "alice",
            syncClipboardPass = "secret",
            clipTopic = "sys-clip",
        )
        assertTrue(ConfigValidator.validateSyncClipboardSection(partialSc).isValid)

        // Topic conflict is still caught cleanly in section validator
        val conflictAlerts = partialSc.copy(alertTopicsCsv = "alerts,sys-clip")
        assertFalse(ConfigValidator.validateAlertsSection(conflictAlerts).isValid)
    }
}

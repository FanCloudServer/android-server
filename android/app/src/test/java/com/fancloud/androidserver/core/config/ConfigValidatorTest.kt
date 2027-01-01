package com.fancloud.androidserver.core.config

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ConfigValidatorTest {

    @Test
    fun defaultConfigIsUnconfiguredAndDoesNotAutoConnectToPlaceholder() {
        val defaults = ServerConfig()
        assertFalse(defaults.isNtfyConfigured())
        assertFalse(defaults.isSyncClipboardConfigured())
        assertEquals("", defaults.resolvedNtfyWsUrl())
    }

    @Test
    fun httpsAndHttpConvertCleanlyToWssAndWs() {
        val httpsCfg = ServerConfig(ntfyUrl = "https://ntfy.example.com/")
        assertEquals("wss://ntfy.example.com", httpsCfg.resolvedNtfyWsUrl())
        assertTrue(httpsCfg.isNtfyConfigured())

        val httpCfg = ServerConfig(ntfyUrl = "http://10.0.0.2:8080/")
        assertEquals("ws://10.0.0.2:8080", httpCfg.resolvedNtfyWsUrl())
    }

    @Test
    fun dualAuthPrefersBearerTokenOverBasicAuth() {
        val both = ServerConfig(ntfyUser = "alice", ntfyPass = "pw", ntfyToken = "tk_abc")
        assertEquals("Bearer tk_abc", both.ntfyAuthHeader())

        val basic = ServerConfig(ntfyUser = "alice", ntfyPass = "pw")
        assertTrue(basic.ntfyAuthHeader()!!.startsWith("Basic "))

        val anon = ServerConfig()
        assertNull(anon.ntfyAuthHeader())
    }

    @Test
    fun rejectsTopicConflictsAndInvalidTopicNames() {
        val conflictCfg = ServerConfig(
            ntfyUrl = "https://ntfy.example.com",
            alertTopicsCsv = "alerts,sys-clip",
            clipTopic = "sys-clip",
            keepaliveSec = 75L,
        )
        val conflictRes = ConfigValidator.validate(conflictCfg)
        assertFalse(conflictRes.isValid)
        assertTrue(conflictRes.errors.any { it.contains("主题冲突") })

        val badTopicCfg = ServerConfig(
            ntfyUrl = "https://ntfy.example.com",
            alertTopicsCsv = "bad/topic,ok_topic",
            clipTopic = "sys-clip",
            keepaliveSec = 75L,
        )
        val badTopicRes = ConfigValidator.validate(badTopicCfg)
        assertFalse(badTopicRes.isValid)
        assertTrue(badTopicRes.errors.any { it.contains("非法名称") })
    }

    @Test
    fun rejectsMalformedUrlsAndInvalidKeepaliveAndOrphanPassword() {
        val badCfg = ServerConfig(
            ntfyUrl = "ftp://ntfy.example.com",
            ntfyPass = "orphan_pass",
            alertTopicsCsv = "alerts",
            clipTopic = "sys-clip",
            keepaliveSec = 5L,
            syncClipboardUrl = "https://clip.example.com?bad=query",
        )
        val res = ConfigValidator.validate(badCfg)
        assertFalse(res.isValid)
        assertTrue(res.errors.size >= 4)
    }

    @Test
    fun acceptsValidConfiguration() {
        val goodCfg = ServerConfig(
            ntfyUrl = "https://ntfy.example.com",
            ntfyUser = "alice",
            ntfyPass = "secret",
            alertTopicsCsv = "alerts,ops",
            clipTopic = "sys-clip",
            keepaliveSec = 75L,
            syncClipboardUrl = "https://clip.example.com",
            syncClipboardUser = "alice",
            syncClipboardPass = "secret2",
        )
        val res = ConfigValidator.validate(goodCfg)
        assertTrue("Expected valid config, got errors: ${res.errors}", res.isValid)
    }
}

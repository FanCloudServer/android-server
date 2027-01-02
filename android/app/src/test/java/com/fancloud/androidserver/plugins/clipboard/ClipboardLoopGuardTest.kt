package com.fancloud.androidserver.plugins.clipboard

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ClipboardLoopGuardTest {

    @Test
    fun suppressesSingleLocalEchoAndAllowsSubsequentRemoteUpdate() {
        var now = 1_000L
        val guard = LoopGuardEngine(ttlMs = 15_000L, clockMs = { now })
        val hash = ClipboardLoopGuard.computeHash("Text", "hello", "")

        guard.beginLocalUpload(hash)
        assertTrue(guard.consumeIfLocalEcho(hash))
        // Second identical content from desktop must NOT be swallowed
        assertFalse(guard.consumeIfLocalEcho(hash))
    }

    @Test
    fun cancelledFailedUploadDoesNotSwallowLegitimateRemoteUpdate() {
        var now = 1_000L
        val guard = LoopGuardEngine(ttlMs = 15_000L, clockMs = { now })
        val hash = ClipboardLoopGuard.computeHash("Text", "failed-upload", "")

        val ticket = guard.beginLocalUpload(hash)
        guard.cancelLocalUpload(ticket)

        assertFalse(guard.consumeIfLocalEcho(hash))
    }

    @Test
    fun handlesMultipleIdenticalUploadsIndependently() {
        var now = 1_000L
        val guard = LoopGuardEngine(ttlMs = 15_000L, clockMs = { now })
        val hash = ClipboardLoopGuard.computeHash("Text", "same", "")

        guard.beginLocalUpload(hash)
        guard.beginLocalUpload(hash)

        assertTrue(guard.consumeIfLocalEcho(hash))
        assertTrue(guard.consumeIfLocalEcho(hash))
        assertFalse(guard.consumeIfLocalEcho(hash))
    }

    @Test
    fun expiresOldTicketsPastTtl() {
        var now = 1_000L
        val guard = LoopGuardEngine(ttlMs = 15_000L, clockMs = { now })
        val hash = ClipboardLoopGuard.computeHash("Text", "old", "")

        guard.beginLocalUpload(hash)
        now += 16_000L

        assertFalse(guard.consumeIfLocalEcho(hash))
    }

    @Test
    fun nonTextHashIncludesContentHashWhileTextIgnoresIt() {
        val textWithout = ClipboardLoopGuard.computeHash("Text", "hello", "")
        val textWith = ClipboardLoopGuard.computeHash("Text", "hello", "", "AB".repeat(32))
        org.junit.Assert.assertEquals(textWithout, textWith)

        val imgWith = ClipboardLoopGuard.computeHash("Image", "photo.png", "photo.png", "AB".repeat(32))
        val imgWithout = ClipboardLoopGuard.computeHash("Image", "photo.png", "photo.png")
        org.junit.Assert.assertNotEquals(imgWith, imgWithout)
    }
}

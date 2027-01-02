package com.fancloud.androidserver.core.connection

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ConnectionCoordinatorTest {

    private class FakeWebSocket(
        val url: String,
        val callbacks: PushWebSocketCallbacks,
    ) : PushWebSocket {
        var closed = false
        var cancelled = false

        override fun close(code: Int, reason: String) {
            closed = true
        }

        override fun cancel() {
            cancelled = true
        }
    }

    private fun samplePlan(scopeFp: String = "scope-1") = ConnectionPlan(
        wsBaseUrl = "wss://ntfy.example.com",
        authHeader = "Bearer tk_1",
        topics = setOf("alerts", "sys-clip"),
        keepaliveSec = 75L,
        scopeFingerprint = scopeFp,
        alertTopics = setOf("alerts"),
    )

    @Test
    fun staleSocketCloseCallbackDoesNotClobberNewActiveConnection() = runTest {
        val coordScope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
        val openedSockets = mutableListOf<FakeWebSocket>()
        val checkpoints = InMemoryCheckpointStore()

        val coordinator = ConnectionCoordinator(
            scope = coordScope,
            wsFactory = { url, _, _, cb ->
                FakeWebSocket(url, cb).also { openedSockets += it }
            },
            checkpointStore = checkpoints,
            planProvider = { samplePlan() },
            messageHandler = { true },
        )

        try {
            coordinator.start()
            advanceUntilIdle()
            assertEquals(1, openedSockets.size)
            val ws1 = openedSockets[0]
            ws1.callbacks.onOpen()
            advanceUntilIdle()
            assertTrue(coordinator.status.value.connected)

            // Trigger reconnect (creates generation 2)
            coordinator.reconnect()
            advanceUntilIdle()
            assertEquals(2, openedSockets.size)
            assertTrue(ws1.closed)
            val ws2 = openedSockets[1]
            ws2.callbacks.onOpen()
            advanceUntilIdle()
            assertTrue(coordinator.status.value.connected)

            // Stale failure/close callback from ws1 arrives late: MUST be ignored
            ws1.callbacks.onFailure("old socket died")
            ws1.callbacks.onClosed(1006, "stale")
            advanceUntilIdle()

            assertTrue(coordinator.status.value.connected)
            assertEquals(0, coordinator.status.value.reconnectCount)
            assertEquals(2, openedSockets.size)
        } finally {
            coordinator.shutdown()
            coordScope.cancel()
        }
    }

    @Test
    fun processesMessagesInOrderAndCommitsCheckpointOnlyAfterSuccess() = runTest {
        val coordScope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
        val openedSockets = mutableListOf<FakeWebSocket>()
        val checkpoints = InMemoryCheckpointStore()
        val processedOrder = mutableListOf<String>()

        val coordinator = ConnectionCoordinator(
            scope = coordScope,
            wsFactory = { url, _, _, cb ->
                FakeWebSocket(url, cb).also { openedSockets += it }
            },
            checkpointStore = checkpoints,
            planProvider = { samplePlan("scope-A") },
            messageHandler = { msg ->
                if (msg.id == "msg-1") delay(50L)
                processedOrder += msg.id
                msg.id != "msg-2" // Simulate failure on msg-2
            },
        )

        try {
            coordinator.start()
            advanceUntilIdle()
            val ws = openedSockets.single()
            ws.callbacks.onOpen()
            advanceUntilIdle()

            ws.callbacks.onMessage("""{"event":"message","id":"msg-1","time":1798765800,"topic":"alerts","message":"first"}""")
            ws.callbacks.onMessage("""{"event":"message","id":"msg-2","time":1798765801,"topic":"alerts","message":"second-fails"}""")
            // Checkpoint must NOT advance before msg-1 finishes
            assertNull(checkpoints.load("scope-A"))

            advanceUntilIdle()

            // Strictly FIFO order even though msg-1 was slower than msg-2
            assertEquals(listOf("msg-1", "msg-2"), processedOrder)
            // msg-2 failed -> checkpoint stays at msg-1 so reconnect can replay msg-2
            assertEquals(AlertCheckpoint(1798765800L, listOf("msg-1")), checkpoints.load("scope-A"))
            ws.callbacks.onMessage("""{"event":"message","id":"msg-3","time":1798765802,"topic":"alerts"}""")
            advanceUntilIdle()
            assertEquals(1798765800L, checkpoints.load("scope-A")?.since)

            // Next reconnect appends ?since=1798765800 automatically
            coordinator.reconnect()
            advanceUntilIdle()
            assertTrue(openedSockets.last().url.endsWith("?since=1798765800"))
        } finally {
            coordinator.shutdown()
            coordScope.cancel()
        }
    }

    @Test
    fun networkLossHaltsReconnectUntilNetworkReturns() = runTest {
        val coordScope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
        val openedSockets = mutableListOf<FakeWebSocket>()
        val checkpoints = InMemoryCheckpointStore()

        val coordinator = ConnectionCoordinator(
            scope = coordScope,
            wsFactory = { url, _, _, cb ->
                FakeWebSocket(url, cb).also { openedSockets += it }
            },
            checkpointStore = checkpoints,
            planProvider = { samplePlan() },
            messageHandler = { true },
            initialBackoffMs = 2_000L,
        )

        try {
            coordinator.onNetworkAvailable(100L)
            advanceUntilIdle()
            assertEquals(1, openedSockets.size)
            openedSockets[0].callbacks.onOpen()
            advanceUntilIdle()
            assertTrue(coordinator.status.value.connected)

            // Network drops: cancels socket and waits without busy-looping
            coordinator.onNetworkLost(100L)
            advanceTimeBy(30_000L)
            advanceUntilIdle()
            assertFalse(coordinator.status.value.connected)
            assertEquals(1, openedSockets.size)

            // Network comes back: reconnects immediately
            coordinator.onNetworkAvailable(200L)
            advanceUntilIdle()
            assertEquals(2, openedSockets.size)
        } finally {
            coordinator.shutdown()
            coordScope.cancel()
        }
    }

    @Test
    fun clipboardNeverReplacesAlertCursorAndSameSecondReplayIsDeduplicated() = runTest {
        val owner = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
        val sockets = mutableListOf<FakeWebSocket>()
        val handled = mutableListOf<String>()
        val store = InMemoryCheckpointStore()
        val plan = samplePlan().copy(topics = setOf("alerts", "custom-clipboard"))
        val coordinator = ConnectionCoordinator(
            scope = owner,
            wsFactory = { url, _, _, cb -> FakeWebSocket(url, cb).also { sockets += it } },
            checkpointStore = store,
            planProvider = { plan },
            messageHandler = { handled += it.id; true },
        )
        fun send(id: String, topic: String, time: Long) {
            sockets.last().callbacks.onMessage(
                """{"event":"message","id":"$id","topic":"$topic","time":$time}"""
            )
        }
        try {
            coordinator.start()
            advanceUntilIdle()
            sockets.last().callbacks.onMessage("""{"event":"open","time":1798765790}""")
            advanceUntilIdle()
            send("clip1", "custom-clipboard", 1798765799)
            advanceUntilIdle()
            assertEquals(AlertCheckpoint(1798765790L), store.load(plan.scopeFingerprint))
            send("first", "alerts", 1798765800)
            send("clip2", "custom-clipboard", 1798765900)
            advanceUntilIdle()
            coordinator.reconnect()
            advanceUntilIdle()
            assertTrue(sockets.last().url.endsWith("?since=1798765800"))
            send("first", "alerts", 1798765800)
            send("second", "alerts", 1798765800)
            send("offline", "alerts", 1798765801)
            advanceUntilIdle()
            assertEquals(listOf("clip1", "first", "clip2", "second", "offline"), handled)
            assertEquals(1798765801L, store.load(plan.scopeFingerprint)?.since)
            assertNull(store.load("another-account"))
        } finally {
            owner.cancel()
        }
    }

    @Test
    fun migrationBoundsUnknownLegacyIdAndRestoresRecentIds() {
        val now = 1798765900L
        assertNull(AlertCheckpoint.restore(0, null, null, now))
        assertEquals(AlertCheckpoint(now - 300), AlertCheckpoint.restore(0, null, "uncached", now))
        assertEquals(
            AlertCheckpoint(now, listOf("first", "second")),
            AlertCheckpoint.restore(now, """["first","second"]""", null, now),
        )
    }

    @Test
    fun verifyConnectionLivenessReconnectsStaleZombieSocketAndKeepsFreshOne() = runTest {
        val owner = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
        val sockets = mutableListOf<FakeWebSocket>()
        var fakeClockMs = 10_000L

        val coordinator = ConnectionCoordinator(
            scope = owner,
            wsFactory = { url, _, _, cb -> FakeWebSocket(url, cb).also { sockets += it } },
            checkpointStore = InMemoryCheckpointStore(),
            planProvider = { samplePlan() },
            messageHandler = { true },
            clockMs = { fakeClockMs },
        )

        try {
            coordinator.start()
            advanceUntilIdle()
            val ws1 = sockets.single()
            ws1.callbacks.onOpen()
            advanceUntilIdle()

            // Fresh keepalive frame arrives at +60s -> watchdog at +100s must NOT reconnect
            fakeClockMs += 60_000L
            ws1.callbacks.onMessage("""{"event":"keepalive","time":1798765900}""")
            advanceUntilIdle()

            fakeClockMs += 40_000L
            coordinator.verifyConnectionLiveness("doze_watchdog")
            advanceUntilIdle()
            assertEquals(1, sockets.size)
            assertFalse(ws1.cancelled)

            // No frames for 200s (> 75s * 2.5 = 187.5s) -> zombie detected, forces reconnect
            fakeClockMs += 200_000L
            coordinator.verifyConnectionLiveness("doze_watchdog")
            advanceUntilIdle()
            assertTrue(ws1.cancelled)
            assertEquals(2, sockets.size)
            assertEquals(1, coordinator.status.value.reconnectCount)
        } finally {
            coordinator.shutdown()
            owner.cancel()
        }
    }

    @Test
    fun verifyConnectionLivenessResumesFrozenRetryBackoffImmediately() = runTest {
        val owner = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
        val sockets = mutableListOf<FakeWebSocket>()
        val coordinator = ConnectionCoordinator(
            scope = owner,
            wsFactory = { url, _, _, cb -> FakeWebSocket(url, cb).also { sockets += it } },
            checkpointStore = InMemoryCheckpointStore(),
            planProvider = { samplePlan() },
            messageHandler = { true },
            initialBackoffMs = 60_000L,
        )

        try {
            coordinator.start()
            runCurrent()
            sockets.single().callbacks.onFailure("network dropped in doze")
            runCurrent()
            assertFalse(coordinator.status.value.connected)
            assertEquals(1, sockets.size)

            // Watchdog fires before the 60s coroutine delay expires -> connects immediately
            coordinator.verifyConnectionLiveness("doze_exit")
            runCurrent()
            assertEquals(2, sockets.size)
        } finally {
            coordinator.shutdown()
            owner.cancel()
        }
    }

    @Test
    fun messageHandlerCancellationPropagatesWithoutAdvancingCheckpoint() = runTest {
        val owner = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
        val sockets = mutableListOf<FakeWebSocket>()
        val checkpoints = InMemoryCheckpointStore()
        var handlerStarted = false

        val coordinator = ConnectionCoordinator(
            scope = owner,
            wsFactory = { url, _, _, cb -> FakeWebSocket(url, cb).also { sockets += it } },
            checkpointStore = checkpoints,
            planProvider = { samplePlan("scope-cancel") },
            messageHandler = {
                handlerStarted = true
                delay(10_000L)
                true
            },
        )

        try {
            coordinator.start()
            runCurrent()
            val ws = sockets.single()
            ws.callbacks.onOpen()
            runCurrent()

            ws.callbacks.onMessage("""{"event":"message","id":"msg-slow","time":1798765800,"topic":"alerts"}""")
            runCurrent()
            assertTrue(handlerStarted)

            coordinator.shutdown()
            advanceUntilIdle()
            assertNull(checkpoints.load("scope-cancel"))
        } finally {
            owner.cancel()
        }
    }

    @Test
    fun authFailure401ShowsExplicitDiagnosticAndUsesMaxBackoff() = runTest {
        val owner = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
        val sockets = mutableListOf<FakeWebSocket>()
        val coordinator = ConnectionCoordinator(
            scope = owner,
            wsFactory = { url, _, _, cb -> FakeWebSocket(url, cb).also { sockets += it } },
            checkpointStore = InMemoryCheckpointStore(),
            planProvider = { samplePlan("scope-auth") },
            messageHandler = { true },
            initialBackoffMs = 2_000L,
            maxBackoffMs = 60_000L,
        )

        try {
            coordinator.start()
            runCurrent()
            sockets.single().callbacks.onFailure("Expected HTTP 101", httpCode = 401)
            runCurrent()

            assertFalse(coordinator.status.value.connected)
            assertTrue(coordinator.status.value.detail.contains("鉴权失败 (HTTP 401)"))
            assertTrue(coordinator.status.value.detail.contains("60s 后重连"))

            // Must NOT retry after 2s initial backoff
            advanceTimeBy(10_000L)
            runCurrent()
            assertEquals(1, sockets.size)
        } finally {
            coordinator.shutdown()
            owner.cancel()
        }
    }
}

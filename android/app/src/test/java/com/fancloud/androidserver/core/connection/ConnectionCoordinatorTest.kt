package com.fancloud.androidserver.core.connection

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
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

            ws.callbacks.onMessage("""{"event":"message","id":"msg-1","topic":"alerts","message":"first"}""")
            ws.callbacks.onMessage("""{"event":"message","id":"msg-2","topic":"alerts","message":"second-fails"}""")
            // Checkpoint must NOT advance before msg-1 finishes
            assertNull(checkpoints.load("scope-A"))

            advanceUntilIdle()

            // Strictly FIFO order even though msg-1 was slower than msg-2
            assertEquals(listOf("msg-1", "msg-2"), processedOrder)
            // msg-2 failed -> checkpoint stays at msg-1 so reconnect can replay msg-2
            assertEquals("msg-1", checkpoints.load("scope-A"))

            // Next reconnect appends ?since=msg-1 automatically
            coordinator.reconnect()
            advanceUntilIdle()
            assertTrue(openedSockets.last().url.endsWith("?since=msg-1"))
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
}

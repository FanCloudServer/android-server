package com.fancloud.androidserver.plugins.alerts

import com.fancloud.androidserver.plugins.alerts.data.AlertRecordEntity
import com.fancloud.androidserver.plugins.alerts.data.InMemoryAlertHistoryStorage
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AlertHistoryStorageTest {

    @Test
    fun entityRoundTripPreservesTagsAndFields() {
        val original = AlertRecord(
            id = "msg-1",
            topic = "monitor",
            title = "CPU High",
            body = "Load > 90%",
            priority = 5,
            receivedAtMs = 1_700_000_000_000L,
            tags = listOf("warning", "prod,us-west", "ok"),
        )
        val entity = AlertRecordEntity.fromRecord(original, isRead = false)
        assertEquals(original, entity.toAlertRecord())
        assertEquals(emptyList<String>(), AlertRecordEntity.decodeTags("not-json"))
    }

    @Test
    fun insertIfAbsentDeduplicatesAndTracksUnread() = runBlocking {
        val storage = InMemoryAlertHistoryStorage()
        val first = AlertRecord("a1", "alert", "T1", "B1", 3, 1000L, listOf("tag1"))
        val second = AlertRecord("a2", "backup", "T2", "B2", 4, 2000L, emptyList())

        assertTrue(storage.insertIfAbsent(first))
        assertFalse(storage.insertIfAbsent(first.copy(title = "Duplicate")))
        assertTrue(storage.insertIfAbsent(second))

        val list = storage.observeAll().first()
        assertEquals(listOf("a2", "a1"), list.map { it.id })
        assertEquals(2, storage.observeUnreadCount().first())

        storage.markAllRead()
        assertEquals(0, storage.observeUnreadCount().first())
    }

    @Test
    fun insertIfAbsentTrimsOldestBeyondMaxRows() = runBlocking {
        val storage = InMemoryAlertHistoryStorage()
        for (i in 1..5) {
            storage.insertIfAbsent(
                AlertRecord("id-$i", "alert", "Title $i", "Body $i", 3, i * 1000L),
                maxRows = 3,
            )
        }
        val list = storage.observeAll().first()
        assertEquals(listOf("id-5", "id-4", "id-3"), list.map { it.id })

        storage.clearAll()
        assertTrue(storage.observeAll().first().isEmpty())
        assertEquals(0, storage.observeUnreadCount().first())
    }

    @Test
    fun channelSpecMapsPriorityToAppropriateNotificationChannel() {
        val urgent = NtfyAlertsPlugin.channelSpecForPriority(5)
        val high = NtfyAlertsPlugin.channelSpecForPriority(4)
        val normal = NtfyAlertsPlugin.channelSpecForPriority(3)
        val low = NtfyAlertsPlugin.channelSpecForPriority(2)
        val min = NtfyAlertsPlugin.channelSpecForPriority(1)

        assertEquals(NtfyAlertsPlugin.ALERT_CHANNEL_HIGH_ID, urgent.channelId)
        assertEquals(NtfyAlertsPlugin.ALERT_CHANNEL_HIGH_ID, high.channelId)
        assertEquals(NtfyAlertsPlugin.ALERT_CHANNEL_DEFAULT_ID, normal.channelId)
        assertEquals(NtfyAlertsPlugin.ALERT_CHANNEL_LOW_ID, low.channelId)
        assertEquals(NtfyAlertsPlugin.ALERT_CHANNEL_LOW_ID, min.channelId)
    }
}

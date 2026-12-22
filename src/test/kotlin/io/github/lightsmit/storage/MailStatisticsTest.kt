package io.github.lightsmit.storage

import io.github.lightsmit.service.CardPrivacy
import kotlinx.coroutines.runBlocking
import java.nio.file.Path
import java.time.Instant
import java.time.ZoneId
import kotlin.io.path.createTempDirectory
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class MailStatisticsTest {
    private lateinit var dir: Path
    private lateinit var repo: MailNotificationOutboxRepository
    private val now = Instant.parse("2026-07-30T12:00:00Z")
    private val zone = ZoneId.of("Europe/Moscow")
    private val first = "1:imap.example.com:a@example.com"
    private val second = "1:imap.example.com:b@example.com"
    private val other = "10:imap.example.com:c@example.com"
    private val owned = mapOf(first to 11L, second to 12L)

    @BeforeTest
    fun setup() {
        DatabaseManager.close()
        dir = createTempDirectory("mail-statistics-")
        DatabaseManager.init(dir.resolve("test.db"))
        repo = MailNotificationOutboxRepository()
    }

    @AfterTest
    fun cleanup() {
        DatabaseManager.close()
        dir.toFile().deleteRecursively()
    }

    private suspend fun enqueue(key: String, uid: Long, at: Instant = now.minusSeconds(60), operation: MailOutboxOperation = MailOutboxOperation.SEND_NOTIFICATION) =
        repo.enqueue(key, "code", 1, uid, MailOutboxEmailMetadata("Sender", "Subject", at, at), operation, at)

    private suspend fun stats(keys: Map<String, Long> = owned, privacy: CardPrivacy = CardPrivacy.FULL, days: Int = 7) =
        repo.statistics(1, keys, days, zone, privacy, now)

    @Test
    fun scopeAndZeroAccountRows() = runBlocking<Unit> {
        enqueue(first, 1)
        enqueue(other, 2)
        enqueue(first, 3, operation = MailOutboxOperation.ENRICH_NOTIFICATION)
        val data = stats(owned + (other to 99L))
        assertEquals(1L, data.current.queued)
        assertEquals(listOf(1L, 0L), data.accounts.map { it.counts.queued })
        assertEquals(11L, data.recent.single().accountId)
        assertEquals(0L, stats(mapOf(second to 12L)).current.queued)
    }

    @Test
    fun datesAndMatchedPreviousPartialDay() = runBlocking<Unit> {
        enqueue(first, 1, Instant.parse("2026-07-23T21:00:00Z")) // midnight July 24 local
        enqueue(first, 2, Instant.parse("2026-07-23T12:00:00Z")) // same time last week
        enqueue(first, 3, Instant.parse("2026-07-23T12:00:01Z")) // after previous partial day
        enqueue(first, 4, Instant.parse("2026-07-16T20:59:59Z")) // before previous period
        enqueue(first, 5, now.plusSeconds(1))
        val data = stats()
        assertEquals(1L, data.current.queued)
        assertEquals(1L, data.previous.queued)
        assertEquals("2026-07-24", data.daily.first().date)
        assertEquals(1L, data.daily.first().counts.queued)
        assertEquals("2026-07-30", data.daily.last().date)
        assertEquals(1L, data.heatmap[4][0])
        assertEquals(30, stats(days = 30).daily.size)
        assertEquals(90, stats(days = 90).daily.size)
    }

    @Test
    fun outcomesAndExactDelaySamples() = runBlocking<Unit> {
        for (uid in 1L..5L) enqueue(first, uid)
        val firstItem = assertNotNull(repo.claimNextDue(now))
        repo.markSent(firstItem.id, 100, now.minusSeconds(30))
        val secondItem = assertNotNull(repo.claimNextDue(now))
        repo.markSent(secondItem.id, 101, now.minusSeconds(20))
        DatabaseManager.dataSource.connection.use { connection ->
            connection.createStatement().use { it.executeUpdate("UPDATE mail_notification_outbox SET delivered_at=NULL WHERE uid=2") }
        }
        val third = assertNotNull(repo.claimNextDue(now))
        repo.markDead(third.id, "Telegram did not confirm delivery", now)
        val fourth = assertNotNull(repo.claimNextDue(now))
        repo.markDead(fourth.id, "chat not found", now)
        val data = stats().current
        assertEquals(5L, data.queued)
        assertEquals(2L, data.sent)
        assertEquals(1L, data.pending)
        assertEquals(1L, data.failed)
        assertEquals(1L, data.unknown)
        assertEquals(100.0 * 2 / 3, data.deliveryRate)
        assertEquals(30000L, data.averageDelayMs)
        assertEquals(1L, data.delaySamples)
    }

    @Test
    fun restrictedSenderMetadataDoesNotLeak() = runBlocking<Unit> {
        enqueue(first, 1)
        enqueue(first, 2)
        val item = assertNotNull(repo.claimNextDue(now))
        repo.protectCard(item, CardPrivacy.PRIVATE)
        val visible = stats()
        assertTrue(visible.sendersVisible)
        assertEquals(MailStatsSender("Sender", 1), visible.topSenders.single())
        assertTrue(stats(privacy = CardPrivacy.COMPACT).topSenders.isEmpty())
        val restricted = stats(privacy = CardPrivacy.PRIVATE)
        assertTrue(!restricted.sendersVisible)
        assertTrue(restricted.topSenders.isEmpty())
        assertEquals(2L, restricted.current.queued)
    }

    @Test
    fun emptyPeriodAndRecentLimit() = runBlocking<Unit> {
        val empty = stats()
        assertEquals(0L, empty.current.queued)
        assertNull(empty.current.deliveryRate)
        assertNull(empty.current.averageDelayMs)
        assertEquals(7, empty.daily.size)
        for (uid in 1L..10L) enqueue(first, uid, now.minusSeconds(uid))
        val data = stats()
        assertEquals(5, data.recent.size)
        assertEquals(10L, data.daily.sumOf { it.counts.queued })
        assertEquals(10L, data.heatmap.sumOf { it.sum() })
        assertEquals(data.recent.sortedByDescending { it.queuedAt }, data.recent)
    }
}

package io.github.lightsmit.storage

import io.github.lightsmit.service.CardPrivacy
import kotlinx.coroutines.runBlocking
import java.nio.file.Path
import java.time.Instant
import kotlin.io.path.createTempDirectory
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class NotificationHistoryTest {
    private lateinit var dir: Path
    private lateinit var repo: MailNotificationOutboxRepository
    private val now = Instant.parse("2026-07-30T12:00:00Z")
    private val first = "1:imap.example.com:a@example.com"
    private val second = "1:imap.example.com:b@example.com"
    private val other = "10:imap.example.com:c@example.com"
    private val owned = mapOf(first to 11L, second to 12L)
    private val email = MailOutboxEmailMetadata("Sender", "Subject", now.minusSeconds(30), now.minusSeconds(10))

    @BeforeTest
    fun setup() {
        DatabaseManager.close()
        dir = createTempDirectory("notification-history-")
        DatabaseManager.init(dir.resolve("test.db"))
        repo = MailNotificationOutboxRepository()
    }

    @AfterTest
    fun cleanup() {
        DatabaseManager.close()
        dir.toFile().deleteRecursively()
    }

    private suspend fun enqueue(key: String, uid: Long, at: Instant = now, operation: MailOutboxOperation = MailOutboxOperation.SEND_NOTIFICATION) =
        repo.enqueue(key, "code", 1, uid, email, operation, at)

    private suspend fun history(status: String = "all", since: Instant? = null, before: Long? = null, privacy: CardPrivacy = CardPrivacy.FULL, keys: Map<String, Long> = owned) =
        repo.history(1, keys, status, since, before, privacy)

    @Test
    fun historyIsScopedToOwnedMailboxesAndSendOperations() = runBlocking<Unit> {
        enqueue(first, 1)
        enqueue(second, 2)
        enqueue(other, 3)
        enqueue(first, 4, operation = MailOutboxOperation.ENRICH_NOTIFICATION)
        assertEquals(listOf(12L, 11L), history(keys = owned + (other to 99L)).map { it.accountId })
        assertEquals(11L, history(keys = mapOf(first to 11L)).single().accountId)
        assertTrue(history(keys = emptyMap()).isEmpty())
    }

    @Test
    fun exactDeliveredTimeSurvivesCardUpdatesAndRepeatCompletion() = runBlocking<Unit> {
        enqueue(first, 1)
        val item = assertNotNull(repo.claimNextDue(now))
        val delivered = now.plusSeconds(5)
        repo.completeDelivery(item, 100, delivered)
        repo.markSummaryInactive(first, 1, 1, delivered.plusSeconds(60))
        repo.completeDelivery(item, 100, delivered.plusSeconds(90))
        val row = history("sent").single()
        assertEquals(delivered.toEpochMilli(), row.deliveredAt)
        assertEquals(now.minusSeconds(10).toEpochMilli(), row.receivedAt)
        assertEquals(now.toEpochMilli(), row.queuedAt)
        assertNull(row.nextAttemptAt)
        assertEquals(1, history().size)
    }

    @Test
    fun retryAndUnconfirmedHaveSafeReasonsAndNoRawException() = runBlocking<Unit> {
        enqueue(first, 1)
        val item = assertNotNull(repo.claimNextDue(now))
        repo.markRetry(item.id, now.plusSeconds(10), "Telegram transport failure: secret=private", now)
        val retry = history("pending").single()
        assertEquals("RETRY", retry.status)
        assertEquals("network", retry.reason)
        assertEquals(now.plusSeconds(10).toEpochMilli(), retry.nextAttemptAt)
        assertEquals(1, retry.failedAttempts)
        assertNotNull(repo.claimNextDue(now.plusSeconds(10)))
        repo.markDead(item.id, "Telegram did not confirm delivery (delivery unknown)", now.plusSeconds(11))
        val failed = history("failed").single()
        assertEquals("UNKNOWN", failed.status)
        assertEquals("unconfirmed", failed.reason)
        assertNull(failed.deliveredAt)
        assertNull(failed.nextAttemptAt)
        assertTrue(history("sent").isEmpty())
    }

    @Test
    fun historyDoesNotRevealMetadataInRestrictedPrivacyModes() = runBlocking<Unit> {
        enqueue(first, 1)
        assertEquals("Subject", history().single().subject)
        assertNull(history(privacy = CardPrivacy.PRIVATE).single().subject)
        assertNull(history(privacy = CardPrivacy.COMPACT).single().sender)
        val item = assertNotNull(repo.claimNextDue(now))
        repo.protectCard(item, CardPrivacy.PRIVATE)
        assertNull(history().single().sender)
        assertNull(history().single().subject)
    }

    @Test
    fun paginationIsStableAndDateFilterUsesQueueTime() = runBlocking<Unit> {
        for (uid in 1L..35L) enqueue(first, uid, now.plusSeconds(uid))
        val page = history()
        assertEquals(31, page.size)
        val next = history(before = page[29].id)
        assertEquals(5, next.size)
        assertTrue(next.all { it.id < page[29].id })
        assertEquals(6, history(since = now.plusSeconds(30)).size)
    }

    @Test
    fun olderRowsHaveNoInventedDeliveryTimeAndMarkSentStoresExactTime() = runBlocking<Unit> {
        enqueue(first, 1)
        val firstItem = assertNotNull(repo.claimNextDue(now))
        repo.markSent(firstItem.id, 100, now.plusSeconds(2))
        assertEquals(now.plusSeconds(2).toEpochMilli(), history("sent").single().deliveredAt)
        // Simulate a row that was sent before the delivered_at migration.
        DatabaseManager.dataSource.connection.use { connection ->
            connection.createStatement().use { it.executeUpdate("UPDATE mail_notification_outbox SET delivered_at=NULL") }
        }
        assertNull(history("sent").single().deliveredAt)
        assertEquals(1, repo.deleteOwner(1))
        assertTrue(history().isEmpty())
    }
}

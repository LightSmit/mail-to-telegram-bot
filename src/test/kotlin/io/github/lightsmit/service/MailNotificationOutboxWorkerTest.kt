package io.github.lightsmit.service

import io.github.lightsmit.storage.DatabaseManager
import io.github.lightsmit.storage.MailNotificationOutboxRepository
import io.github.lightsmit.storage.MailOutboxEmailMetadata
import io.github.lightsmit.storage.MailOutboxStatus
import io.github.lightsmit.telegram.TelegramApiException
import io.github.lightsmit.telegram.TelegramTransportException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.time.Instant
import kotlin.io.path.createTempDirectory
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import io.github.lightsmit.storage.MailOutboxOperation

class MailNotificationOutboxWorkerTest {

    @Test
    fun `successful delivery marks item as sent`() = runBlocking {
        val repository = createRepository()
        val now = Instant.parse("2026-07-30T15:00:00Z")

        enqueueTestItem(
            repository = repository,
            now = now,
        )

        val worker = MailNotificationOutboxWorker(
            repository = repository,
            failureClassifier =
                TelegramDeliveryFailureClassifier(),
            deliver = {
                12345L
            },
            nowProvider = {
                now.plusSeconds(1)
            },
        )

        assertTrue(worker.processNextDue())

        val item = assertNotNull(findTestItem(repository))

        assertEquals(
            MailOutboxStatus.SENT,
            item.status,
        )
        assertEquals(
            12345L,
            item.telegramMessageId,
        )
        assertEquals(
            0,
            item.attempts,
        )
        assertTrue(
            item.summaryActive,
        )

        val enrichment = assertNotNull(
            repository.find(
                accountKey = ACCOUNT_KEY,
                uidValidity = UID_VALIDITY,
                uid = UID,
                operation =
                    MailOutboxOperation.ENRICH_NOTIFICATION,
            ),
        )

        assertEquals(
            MailOutboxStatus.PENDING,
            enrichment.status,
        )
    }

    @Test
    fun `transport failure schedules retry`() = runBlocking {
        val repository = createRepository()
        val now = Instant.parse("2026-07-30T15:00:00Z")

        enqueueTestItem(
            repository = repository,
            now = now,
        )

        val worker = MailNotificationOutboxWorker(
            repository = repository,
            failureClassifier =
                TelegramDeliveryFailureClassifier(),
            deliver = {
                throw TelegramTransportException(
                    operation = "sendMessage",
                    causeType = "ConnectTimeoutException",
                )
            },
            nowProvider = {
                now
            },
        )

        assertTrue(worker.processNextDue())

        val item = assertNotNull(findTestItem(repository))

        assertEquals(
            MailOutboxStatus.RETRY,
            item.status,
        )
        assertEquals(
            1,
            item.attempts,
        )
        assertEquals(
            now.plusSeconds(5),
            item.nextAttemptAt,
        )
    }

    @Test
    fun `permanent API failure marks item as dead`() = runBlocking {
        val repository = createRepository()
        val now = Instant.parse("2026-07-30T15:00:00Z")

        enqueueTestItem(
            repository = repository,
            now = now,
        )

        val worker = MailNotificationOutboxWorker(
            repository = repository,
            failureClassifier =
                TelegramDeliveryFailureClassifier(),
            deliver = {
                throw TelegramApiException(
                    description = "Unauthorized",
                    errorCode = 401,
                )
            },
            nowProvider = {
                now
            },
        )

        assertTrue(worker.processNextDue())

        val item = assertNotNull(findTestItem(repository))

        assertEquals(
            MailOutboxStatus.DEAD,
            item.status,
        )
        assertEquals(
            1,
            item.attempts,
        )
        assertEquals(
            "Telegram API error 401: Unauthorized",
            item.lastError,
        )
    }

    @Test
    fun `worker recovers interrupted processing item`() = runBlocking<Unit> {
        val repository = createRepository()
        val now = Instant.parse("2026-07-30T15:00:00Z")

        enqueueTestItem(
            repository = repository,
            now = now,
        )

        assertNotNull(
            repository.claimNextDue(now),
        )

        val worker = MailNotificationOutboxWorker(
            repository = repository,
            failureClassifier =
                TelegramDeliveryFailureClassifier(),
            deliver = {
                error("Delivery must not be called")
            },
            nowProvider = {
                now.plusSeconds(30)
            },
        )

        assertEquals(
            1,
            worker.recoverInterrupted(),
        )

        val item = assertNotNull(findTestItem(repository))

        assertEquals(
            MailOutboxStatus.RETRY,
            item.status,
        )
        assertEquals(
            now.plusSeconds(30),
            item.nextAttemptAt,
        )
    }

    @Test
    fun `successful enrichment does not schedule another task`() =
        runBlocking {
            val repository = createRepository()
            val now = Instant.parse(
                "2026-07-30T15:00:00Z",
            )

            enqueueTestItem(
                repository = repository,
                now = now,
            )

            val notification = assertNotNull(
                repository.claimNextDue(now),
            )

            repository.completeDelivery(
                item = notification,
                telegramMessageId = 12345L,
                now = now.plusSeconds(1),
            )

            val worker = MailNotificationOutboxWorker(
                repository = repository,
                failureClassifier =
                    TelegramDeliveryFailureClassifier(),
                deliver = { item ->
                    assertEquals(
                        MailOutboxOperation.ENRICH_NOTIFICATION,
                        item.operation,
                    )

                    12345L
                },
                nowProvider = {
                    now.plusSeconds(2)
                },
            )

            assertTrue(
                worker.processNextDue(),
            )

            val enrichment = assertNotNull(
                repository.find(
                    accountKey = ACCOUNT_KEY,
                    uidValidity = UID_VALIDITY,
                    uid = UID,
                    operation =
                        MailOutboxOperation.ENRICH_NOTIFICATION,
                ),
            )

            assertEquals(
                MailOutboxStatus.SENT,
                enrichment.status,
            )
            assertEquals(
                0L,
                repository.countByStatus(
                    MailOutboxStatus.PENDING,
                ),
            )
        }

    @Test
    fun `starting a worker does not recover another workers active item`() = runBlocking {
        val repository = createRepository()
        val now = Instant.parse("2026-07-30T15:00:00Z")
        enqueueTestItem(repository, now)
        val active = assertNotNull(repository.claimNextDue(now))
        repository.enqueue(
            accountKey = ACCOUNT_KEY,
            accountCode = ACCOUNT_CODE,
            uidValidity = UID_VALIDITY,
            uid = UID + 1,
            emailMetadata = MailOutboxEmailMetadata("sender@example.com", "Second", null, null),
            now = now,
        )
        val claimed = CompletableDeferred<Long>()
        val worker = MailNotificationOutboxWorker(
            repository = repository,
            failureClassifier = TelegramDeliveryFailureClassifier(),
            deliver = { item ->
                claimed.complete(item.id)
                awaitCancellation()
            },
            nowProvider = { now },
        )
        val job = launch { worker.run() }
        try {
            val secondId = withTimeout(10_000) { claimed.await() }
            val second = assertNotNull(repository.find(ACCOUNT_KEY, UID_VALIDITY, UID + 1))
            assertEquals(second.id, secondId)
            assertEquals(MailOutboxStatus.PROCESSING, assertNotNull(findTestItem(repository)).status)
            assertEquals(active.id, assertNotNull(findTestItem(repository)).id)
        } finally {
            job.cancelAndJoin()
        }
    }

    @Test
    fun `callback failure does not retry confirmed delivery`() = runBlocking {
        val repository = createRepository()
        val now = Instant.parse("2026-07-30T15:00:00Z")
        enqueueTestItem(repository, now)
        var sendCount = 0
        var callbackCount = 0
        var callbackStatus: MailOutboxStatus? = null
        val worker = MailNotificationOutboxWorker(
            repository = repository,
            failureClassifier = TelegramDeliveryFailureClassifier(),
            deliver = {
                sendCount++
                12345L
            },
            nowProvider = { now },
            onDelivered = {
                callbackCount++
                callbackStatus = repository.find(ACCOUNT_KEY, UID_VALIDITY, UID)?.status
                error("Analytics unavailable")
            },
        )
        assertTrue(worker.processNextDue())
        assertEquals(1, sendCount)
        assertEquals(1, callbackCount)
        assertEquals(MailOutboxStatus.SENT, callbackStatus)
        val item = assertNotNull(findTestItem(repository))
        assertEquals(MailOutboxStatus.SENT, item.status)
        assertEquals(12345L, item.telegramMessageId)
        assertEquals(0, item.attempts)
        assertEquals(0L, repository.countByStatus(MailOutboxStatus.RETRY))
        assertEquals(0L, repository.countByStatus(MailOutboxStatus.PROCESSING))
    }

    @Test
    fun `confirmed delivery can be committed again without another enrichment`() = runBlocking {
        val repository = createRepository()
        val now = Instant.parse("2026-07-30T15:00:00Z")
        enqueueTestItem(repository, now)
        val claimed = assertNotNull(repository.claimNextDue(now))
        repository.completeDelivery(claimed, 12345L, now)
        val enrichment = assertNotNull(repository.find(ACCOUNT_KEY, UID_VALIDITY, UID, MailOutboxOperation.ENRICH_NOTIFICATION))
        repository.completeDelivery(claimed, 12345L, now.plusSeconds(1))
        val sent = assertNotNull(findTestItem(repository))
        assertEquals(MailOutboxStatus.SENT, sent.status)
        assertEquals(12345L, sent.telegramMessageId)
        assertEquals(now, sent.updatedAt)
        assertEquals(enrichment.id, assertNotNull(repository.find(ACCOUNT_KEY, UID_VALIDITY, UID, MailOutboxOperation.ENRICH_NOTIFICATION)).id)
        assertEquals(1L, repository.countByStatus(MailOutboxStatus.PENDING))
    }

    @Test
    fun `unconfirmed delivery records DEAD and pending notice together`() = runBlocking {
        val repository = createRepository()
        val now = Instant.parse("2026-07-30T15:00:00Z")
        enqueueTestItem(repository, now)
        val worker = MailNotificationOutboxWorker(
            repository = repository,
            failureClassifier = TelegramDeliveryFailureClassifier(),
            deliver = { throw TelegramTransportException("sendMessage", "SocketTimeoutException", maybeDelivered = true) },
            nowProvider = { now },
        )
        assertTrue(worker.processNextDue())
        val item = assertNotNull(findTestItem(repository))
        assertEquals(MailOutboxStatus.DEAD, item.status)
        assertEquals(1, item.attempts)
        assertEquals(listOf(item.id), repository.pendingNotices().map { it.id })
        assertEquals(0L, repository.countByStatus(MailOutboxStatus.RETRY))
    }

    @Test
    fun `failure writing notice rolls back terminal state`() = runBlocking {
        val repository = createRepository()
        val now = Instant.parse("2026-07-30T15:00:00Z")
        enqueueTestItem(repository, now)
        val item = assertNotNull(repository.claimNextDue(now))
        DatabaseManager.dataSource.connection.use { connection ->
            connection.createStatement().use { statement ->
                statement.executeUpdate("""
                    CREATE TRIGGER test_fail_notice BEFORE UPDATE OF notice_pending ON mail_notification_outbox
                    WHEN NEW.notice_pending = 1 BEGIN SELECT RAISE(ABORT, 'test notice failure'); END
                """.trimIndent())
            }
        }
        try {
            assertFailsWith<java.sql.SQLException> {
                repository.markDead(item.id, "Unknown delivery", now, noticePending = true)
            }
            assertEquals(MailOutboxStatus.PROCESSING, assertNotNull(findTestItem(repository)).status)
            assertTrue(repository.pendingNotices().isEmpty())
        } finally {
            DatabaseManager.dataSource.connection.use { connection ->
                connection.createStatement().use { it.executeUpdate("DROP TRIGGER test_fail_notice") }
            }
        }
        repository.markDead(item.id, "Unknown delivery", now, noticePending = true)
        assertEquals(MailOutboxStatus.DEAD, assertNotNull(findTestItem(repository)).status)
        assertEquals(listOf(item.id), repository.pendingNotices().map { it.id })
    }

    @Test
    fun `confirmed delivery survives initial persistence retries without resending`() = runBlocking {
        val repository = createRepository()
        val now = Instant.parse("2026-07-30T15:00:00Z")
        enqueueTestItem(repository, now)
        DatabaseManager.dataSource.connection.use { connection ->
            connection.createStatement().use { statement ->
                statement.executeUpdate("""
                    CREATE TRIGGER test_fail_sent BEFORE UPDATE OF status ON mail_notification_outbox
                    WHEN NEW.status = 'SENT' BEGIN SELECT RAISE(ABORT, 'test completion failure'); END
                """.trimIndent())
            }
        }
        val laterAttempt = CompletableDeferred<Unit>()
        var clockCalls = 0
        var sendCount = 0
        val worker = MailNotificationOutboxWorker(
            repository = repository,
            failureClassifier = TelegramDeliveryFailureClassifier(),
            deliver = { sendCount++; 12345L },
            nowProvider = {
                // Один вызов для claim, пять первых попыток записи, затем повтор после паузы.
                if (++clockCalls >= 7) laterAttempt.complete(Unit)
                now
            },
        )
        val job = launch { assertTrue(worker.processNextDue()) }
        try {
            withTimeout(30_000) { laterAttempt.await() }
            assertEquals(MailOutboxStatus.PROCESSING, assertNotNull(findTestItem(repository)).status)
            DatabaseManager.dataSource.connection.use { connection ->
                connection.createStatement().use { it.executeUpdate("DROP TRIGGER IF EXISTS test_fail_sent") }
            }
            withTimeout(20_000) { job.join() }
            assertEquals(1, sendCount)
            val sent = assertNotNull(findTestItem(repository))
            assertEquals(MailOutboxStatus.SENT, sent.status)
            assertEquals(12345L, sent.telegramMessageId)
            assertEquals(0L, repository.countByStatus(MailOutboxStatus.DEAD))
        } finally {
            job.cancelAndJoin()
            DatabaseManager.dataSource.connection.use { connection ->
                connection.createStatement().use { it.executeUpdate("DROP TRIGGER IF EXISTS test_fail_sent") }
            }
        }
    }

    private suspend fun enqueueTestItem(
        repository: MailNotificationOutboxRepository,
        now: Instant,
    ) {
        repository.enqueue(
            accountKey = ACCOUNT_KEY,
            accountCode = ACCOUNT_CODE,
            uidValidity = UID_VALIDITY,
            uid = UID,
            emailMetadata = MailOutboxEmailMetadata(
                from = "Sender <sender@example.com>",
                subject = "Worker test",
                sentAt = now.minusSeconds(120),
                receivedAt = now.minusSeconds(60),
            ),
            now = now,
        )
    }

    private suspend fun findTestItem(
        repository: MailNotificationOutboxRepository,
    ) = repository.find(
        accountKey = ACCOUNT_KEY,
        uidValidity = UID_VALIDITY,
        uid = UID,
    )

    @AfterTest
    fun tearDown() {
        DatabaseManager.close()
    }

    private fun createRepository(): MailNotificationOutboxRepository {
        DatabaseManager.close()
        val directory =
            createTempDirectory("mail-outbox-worker-test-")
        DatabaseManager.init(directory.resolve("mail-bot.db"))

        return MailNotificationOutboxRepository()
    }

    private companion object {
        const val ACCOUNT_KEY =
            "imap.mail.ru:user@example.com"

        const val ACCOUNT_CODE =
            "abcdef123456"

        const val UID_VALIDITY = 100L
        const val UID = 200L
    }
}
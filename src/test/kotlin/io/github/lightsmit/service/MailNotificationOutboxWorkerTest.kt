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
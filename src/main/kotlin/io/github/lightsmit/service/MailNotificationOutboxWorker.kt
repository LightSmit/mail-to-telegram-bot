package io.github.lightsmit.service

import io.github.lightsmit.storage.MailNotificationOutboxRepository
import io.github.lightsmit.storage.MailOutboxItem
import io.github.lightsmit.storage.MailOutboxOperation
import io.github.lightsmit.storage.OutboxCompletionConflictException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import org.slf4j.LoggerFactory
import java.time.Duration
import java.time.Instant

class MailNotificationOutboxWorker(
    private val repository: MailNotificationOutboxRepository,
    private val failureClassifier: TelegramDeliveryFailureClassifier,
    private val deliver: suspend (MailOutboxItem) -> Long,
    private val pollingInterval: Duration = Duration.ofSeconds(1),
    private val nowProvider: () -> Instant = Instant::now,
    private val onDelivered: suspend (MailOutboxItem) -> Unit = {},
) {

    private val logger =
        LoggerFactory.getLogger(MailNotificationOutboxWorker::class.java)

    init {
        require(
            !pollingInterval.isZero &&
                    !pollingInterval.isNegative,
        ) {
            "Outbox polling interval must be positive"
        }
    }

    suspend fun run() {
        // Восстановление выполняется один раз до запуска всех воркеров в Main.
        logger.info("Mail notification outbox worker started")

        while (currentCoroutineContext().isActive) {
            try {
                val processed = processNextDue()

                if (!processed) {
                    delay(pollingInterval.toMillis())
                }
            } catch (exception: CancellationException) {
                throw exception
            } catch (exception: Exception) {
                logger.error(
                    "Mail notification outbox worker iteration failed: {}",
                    exception.javaClass.simpleName,
                )

                delay(pollingInterval.toMillis())
            }
        }
    }

    suspend fun recoverInterrupted(): Int {
        val recoveredCount = repository.recoverInterrupted(
            now = nowProvider(),
        )

        if (recoveredCount > 0) {
            logger.warn(
                "Recovered {} interrupted mail notification task(s)",
                recoveredCount,
            )
        }

        return recoveredCount
    }

    internal suspend fun processNextDue(): Boolean {
        val item = repository.claimNextDue(
            now = nowProvider(),
        ) ?: return false

        val telegramMessageId = try {
            deliver(item)
        } catch (exception: CancellationException) {
            throw exception
        } catch (exception: Exception) {
            handleDeliveryFailure(
                item = item,
                exception = exception,
            )
            return true
        }

        // Telegram подтвердил отправку. Повторяем только запись результата, никогда не сетевую отправку.
        // Первые попытки защищены от штатной отмены, дальнейшие - отменяемые, чтобы не зависнуть при остановке.
        var completed = withContext(NonCancellable) {
            for (attempt in 1..COMPLETE_ATTEMPTS) {
                val result = saveConfirmedDelivery(item, telegramMessageId)
                if (result != null) return@withContext result
                if (attempt < COMPLETE_ATTEMPTS) delay(COMPLETE_RETRY_DELAY_MILLIS * attempt)
            }
            null
        }
        // При временной недоступности БД сохраняем подтвержденный ID в текущем воркере.
        // Не переводим уже отправленную карточку в DEAD и не возвращаем ее в очередь.
        while (completed == null) {
            delay(COMPLETE_LIVE_RETRY_DELAY_MILLIS)
            completed = saveConfirmedDelivery(item, telegramMessageId)
        }
        if (completed != true) return true

        // Дополнительные действия не должны переводить доставленное письмо обратно в RETRY.
        try {
            onDelivered(item)
        } catch (exception: CancellationException) {
            throw exception
        } catch (exception: Exception) {
            logger.warn("Outbox item {} post-delivery callback failed: {}", item.id, exception.javaClass.simpleName)
        }

        logger.info(
            "Outbox item {} ({}) completed for email UID {} from account {}",
            item.id,
            item.operation,
            item.uid,
            item.accountKey,
        )

        return true
    }

    // true - результат сохранен, false - задача уже удалена/изменилась, null - повторить запись.
    private suspend fun saveConfirmedDelivery(item: MailOutboxItem, telegramMessageId: Long): Boolean? {
        return try {
            repository.completeDelivery(item = item, telegramMessageId = telegramMessageId, now = nowProvider())
            true
        } catch (exception: CancellationException) {
            throw exception
        } catch (exception: OutboxCompletionConflictException) {
            logger.warn("Outbox item {} could not be completed because its state changed", item.id)
            false
        } catch (exception: Exception) {
            logger.warn("Outbox item {} was sent, but saving it failed: {}", item.id, exception.javaClass.simpleName)
            null
        }
    }

    private suspend fun handleDeliveryFailure(
        item: MailOutboxItem,
        exception: Exception,
    ) {
        val failedAttempts = item.attempts + 1

        when (
            val decision = failureClassifier.classify(
                exception = exception,
                failedAttempts = failedAttempts,
            )
        ) {
            is DeliveryFailureDecision.Retry -> {
                val failedAt = nowProvider()
                val nextAttemptAt = failedAt.plus(decision.delay)

                repository.markRetry(
                    id = item.id,
                    nextAttemptAt = nextAttemptAt,
                    error = decision.reason,
                    now = failedAt,
                )

                logger.warn(
                    "Outbox item {} for email UID {} failed on attempt {}. " + "Retry scheduled in {} seconds",
                    item.id,
                    item.uid,
                    failedAttempts,
                    decision.delay.seconds,
                )
            }

            is DeliveryFailureDecision.Dead -> {
                repository.markDead(
                    id = item.id,
                    error = decision.reason,
                    now = nowProvider(),
                    // DEAD и необходимость сводки фиксируются одной SQL-командой.
                    noticePending = item.operation == MailOutboxOperation.SEND_NOTIFICATION &&
                        failureClassifier.isUnconfirmed(exception),
                )

                logger.error(
                    "Outbox item {} for email UID {} became DEAD after attempt {}: {}",
                    item.id,
                    item.uid,
                    failedAttempts,
                    decision.reason,
                )
            }
        }
    }

    private companion object {
        const val COMPLETE_ATTEMPTS = 5
        const val COMPLETE_RETRY_DELAY_MILLIS = 500L
        const val COMPLETE_LIVE_RETRY_DELAY_MILLIS = 5_000L
    }
}

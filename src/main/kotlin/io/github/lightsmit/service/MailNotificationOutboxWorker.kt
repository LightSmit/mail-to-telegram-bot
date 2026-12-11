package io.github.lightsmit.service

import io.github.lightsmit.storage.MailNotificationOutboxRepository
import io.github.lightsmit.storage.MailOutboxItem
import io.github.lightsmit.storage.MailOutboxOperation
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

        // Сообщение уже в Telegram: если запись в базу не удалась, повторяем только запись,
        // а не отправку (иначе пользователь получил бы дубль)
        // После подтверждения Telegram стараемся сохранить результат даже при штатной остановке.
        // Сетевых вызовов здесь нет: только ограниченное число попыток записи в базу.
        val completed = withContext(NonCancellable) {
            var saved = false
            for (attempt in 1..COMPLETE_ATTEMPTS) {
                try {
                    repository.completeDelivery(
                        item = item,
                        telegramMessageId = telegramMessageId,
                        now = nowProvider(),
                    )
                    saved = true
                    break
                } catch (exception: CancellationException) {
                    throw exception
                } catch (exception: Exception) {
                    logger.warn(
                        "Outbox item {} was sent, but saving it failed (attempt {}): {}",
                        item.id,
                        attempt,
                        exception.javaClass.simpleName,
                    )
                    if (attempt < COMPLETE_ATTEMPTS) delay(COMPLETE_RETRY_DELAY_MILLIS * attempt)
                }
            }

            if (!saved) {
                // Не отправляем повторно: закрываем задачу, сообщение у пользователя уже есть
                runCatching {
                    repository.markDead(id = item.id, error = "Sent, but the result could not be saved", now = nowProvider())
                }.onFailure { exception ->
                    logger.error("Outbox item {} could not be closed: {}", item.id, exception.javaClass.simpleName)
                }
            }
            saved
        }
        if (!completed) return true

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
                )
                // Карточка могла не дойти: владелец получит сводку, когда связь вернется
                if (item.operation == MailOutboxOperation.SEND_NOTIFICATION && failureClassifier.isUnconfirmed(exception)) {
                    runCatching { repository.markNoticePending(item.id) }
                }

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
    }
}

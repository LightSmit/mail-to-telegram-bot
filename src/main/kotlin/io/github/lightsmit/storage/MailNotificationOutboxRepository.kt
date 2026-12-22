package io.github.lightsmit.storage

import io.github.lightsmit.service.CardPrivacy
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import java.sql.Connection
import java.sql.ResultSet
import java.time.Instant

enum class MailOutboxOperation {
    SEND_NOTIFICATION,
    ENRICH_NOTIFICATION,
}

enum class MailOutboxStatus {
    PENDING,
    PROCESSING,
    RETRY,
    SENT,
    DEAD,
}

data class MailOutboxEmailMetadata(
    val from: String,
    val subject: String,
    val sentAt: Instant?,
    val receivedAt: Instant?,
)

data class MailOutboxItem(
    val id: Long,
    val accountKey: String,
    val accountCode: String,
    val uidValidity: Long,
    val uid: Long,
    val emailMetadata: MailOutboxEmailMetadata?,
    val operation: MailOutboxOperation,
    val status: MailOutboxStatus,
    val attempts: Int,
    val nextAttemptAt: Instant,
    val lockedAt: Instant?,
    val telegramMessageId: Long?,
    val summaryActive: Boolean,
    val lastError: String?,
    val createdAt: Instant,
    val updatedAt: Instant,
    val cardPrivacy: CardPrivacy = CardPrivacy.FULL,
)

@Serializable
data class NotificationHistoryEntry(
    val id: Long,
    val accountId: Long,
    val status: String,
    val subject: String?,
    val sender: String?,
    val receivedAt: Long?,
    val queuedAt: Long,
    val deliveredAt: Long?,
    val nextAttemptAt: Long?,
    val failedAttempts: Int,
    val reason: String?,
)

internal class OutboxCompletionConflictException(message: String) : IllegalStateException(message)

class MailNotificationOutboxRepository {

    init {
        DatabaseManager.dataSource.connection.use { connection ->
            connection.createStatement().use { statement ->
                statement.executeUpdate(
                    """
                CREATE TABLE IF NOT EXISTS mail_notification_outbox (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    account_key TEXT NOT NULL,
                    account_code TEXT NOT NULL,
                    uid_validity INTEGER NOT NULL CHECK (uid_validity > 0),
                    uid INTEGER NOT NULL CHECK (uid > 0),
                    sender TEXT,
                    subject TEXT,
                    sent_at INTEGER,
                    received_at INTEGER,
                    operation TEXT NOT NULL,
                    status TEXT NOT NULL,
                    attempts INTEGER NOT NULL DEFAULT 0 CHECK (attempts >= 0),
                    next_attempt_at INTEGER NOT NULL,
                    locked_at INTEGER,
                    telegram_message_id INTEGER,
                    summary_active INTEGER NOT NULL DEFAULT 0
                        CHECK (summary_active IN (0, 1)),
                    last_error TEXT,
                    created_at INTEGER NOT NULL,
                    updated_at INTEGER NOT NULL,
                    UNIQUE (account_key, uid_validity, uid, operation)
                )
                """.trimIndent(),
                )
            }

            ensureColumn(connection, "card_privacy", "INTEGER NOT NULL DEFAULT 0")
            ensureColumn(connection, "sender", "TEXT")
            ensureColumn(connection, "subject", "TEXT")
            ensureColumn(connection, "sent_at", "INTEGER")
            ensureColumn(connection, "received_at", "INTEGER")
            ensureColumn(connection, "summary_active", "INTEGER NOT NULL DEFAULT 0")
            // 1 - карточка письма могла не дойти: рассказать о нем владельцу, когда связь вернется
            ensureColumn(connection, "notice_pending", "INTEGER NOT NULL DEFAULT 0")
            // Separate from updated_at: editing a card must never change its delivery time.
            ensureColumn(connection, "delivered_at", "INTEGER")

            connection.createStatement().use { statement ->
                statement.executeUpdate("CREATE INDEX IF NOT EXISTS idx_outbox_history ON mail_notification_outbox(account_key, operation, id DESC)")
                statement.executeUpdate("CREATE INDEX IF NOT EXISTS idx_outbox_stats ON mail_notification_outbox(account_key, operation, created_at)")
                statement.executeUpdate(
                    """
                CREATE INDEX IF NOT EXISTS idx_mail_notification_outbox_due
                ON mail_notification_outbox (
                    status,
                    next_attempt_at,
                    id
                )
                """.trimIndent(),
                )
            }
        }
    }

    suspend fun enqueue(
        accountKey: String,
        accountCode: String,
        uidValidity: Long,
        uid: Long,
        emailMetadata: MailOutboxEmailMetadata,
        operation: MailOutboxOperation = MailOutboxOperation.SEND_NOTIFICATION,
        now: Instant = Instant.now(),
        // Когда отправить: сразу или позже (режим сводки)
        deliverAt: Instant = now,
    ): Boolean = withContext(DatabaseManager.dispatcher) {
        DatabaseManager.dataSource.connection.use { connection ->
            enqueue(connection, accountKey, accountCode, uidValidity, uid, emailMetadata, operation, now, deliverAt)
        }
    }

    internal fun enqueue(
        connection: Connection,
        accountKey: String,
        accountCode: String,
        uidValidity: Long,
        uid: Long,
        emailMetadata: MailOutboxEmailMetadata,
        operation: MailOutboxOperation = MailOutboxOperation.SEND_NOTIFICATION,
        now: Instant = Instant.now(),
        // Когда отправить: сразу или позже (режим сводки)
        deliverAt: Instant = now,
    ): Boolean {
        require(accountKey.isNotBlank()) { "Outbox account key must not be blank" }
        require(accountCode.isNotBlank()) { "Outbox account code must not be blank" }
        require(uidValidity > 0) { "UIDVALIDITY must be greater than zero" }
        require(uid > 0) { "UID must be greater than zero" }
        require(emailMetadata.from.isNotBlank()) { "Email sender must not be blank" }
        require(emailMetadata.subject.isNotBlank()) { "Email subject must not be blank" }

        val timestamp = now.toEpochMilli()
        val sql = """
        INSERT OR IGNORE INTO mail_notification_outbox (
            account_key, account_code, uid_validity, uid, sender, subject, sent_at, received_at,
            operation, status, attempts, next_attempt_at, locked_at, telegram_message_id, summary_active,
            last_error, created_at, updated_at
        ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 0, ?, NULL, NULL, ?, NULL, ?, ?)
        """.trimIndent()

        return connection.prepareStatement(sql).use { statement ->
            statement.setString(1, accountKey)
            statement.setString(2, accountCode)
            statement.setLong(3, uidValidity)
            statement.setLong(4, uid)
            statement.setString(5, emailMetadata.from)
            statement.setString(6, emailMetadata.subject)
            statement.setNullableInstant(7, emailMetadata.sentAt)
            statement.setNullableInstant(8, emailMetadata.receivedAt)
            statement.setString(9, operation.name)
            statement.setString(10, MailOutboxStatus.PENDING.name)
            statement.setLong(11, maxOf(deliverAt.toEpochMilli(), timestamp))
            statement.setInt(12, if (operation == MailOutboxOperation.SEND_NOTIFICATION) 1 else 0)
            statement.setLong(13, timestamp)
            statement.setLong(14, timestamp)

            statement.executeUpdate() == 1
        }
    }

    /**
     * Переносит еще не отправленные уведомления пользователя на новое время
     * (сменился режим сводки). Ключ ящика начинается с id владельца.
     */
    suspend fun rescheduleOwnerPending(ownerId: Long, deliverAt: Instant, now: Instant = Instant.now()): Int =
        withContext(DatabaseManager.dispatcher) {
            DatabaseManager.dataSource.connection.use { connection ->
                connection.prepareStatement(
                    """
                    UPDATE mail_notification_outbox
                    SET next_attempt_at = ?, updated_at = ?
                    WHERE status = ? AND operation = ? AND account_key LIKE ?
                    """.trimIndent(),
                ).use { statement ->
                    statement.setLong(1, deliverAt.toEpochMilli())
                    statement.setLong(2, now.toEpochMilli())
                    statement.setString(3, MailOutboxStatus.PENDING.name)
                    statement.setString(4, MailOutboxOperation.SEND_NOTIFICATION.name)
                    statement.setString(5, "$ownerId:%")
                    statement.executeUpdate()
                }
            }
        }

    suspend fun claimNextDue(now: Instant = Instant.now()): MailOutboxItem? = withContext(DatabaseManager.dispatcher) {
        val timestamp = now.toEpochMilli()
        val sql = """
            UPDATE mail_notification_outbox
            SET status = ?, locked_at = ?, updated_at = ?
            WHERE id = (
                SELECT id
                FROM mail_notification_outbox
                WHERE status IN (?, ?) AND next_attempt_at <= ?
                ORDER BY 
                    CASE WHEN operation = 'SEND_NOTIFICATION' THEN 0 ELSE 1 END ASC,
                    next_attempt_at ASC, 
                    id ASC
                LIMIT 1
            )
            RETURNING *
        """.trimIndent()

        DatabaseManager.dataSource.connection.use { connection ->
            connection.prepareStatement(sql).use { statement ->
                statement.setString(1, MailOutboxStatus.PROCESSING.name)
                statement.setLong(2, timestamp)
                statement.setLong(3, timestamp)
                statement.setString(4, MailOutboxStatus.PENDING.name)
                statement.setString(5, MailOutboxStatus.RETRY.name)
                statement.setLong(6, timestamp)

                statement.executeQuery().use { result ->
                    if (result.next()) result.toOutboxItem() else null
                }
            }
        }
    }

    suspend fun markSent(
        id: Long,
        telegramMessageId: Long,
        now: Instant = Instant.now(),
    ) {
        require(id > 0) { "Outbox ID must be greater than zero" }
        require(telegramMessageId > 0) { "Telegram message ID must be greater than zero" }

        updateTerminalState(
            id = id,
            status = MailOutboxStatus.SENT,
            telegramMessageId = telegramMessageId,
            lastError = null,
            incrementAttempts = false,
            now = now,
        )
    }

    suspend fun completeDelivery(
        item: MailOutboxItem,
        telegramMessageId: Long,
        now: Instant = Instant.now(),
    ) = withContext(DatabaseManager.dispatcher) {
        require(telegramMessageId > 0) { "Telegram message ID must be greater than zero" }

        DatabaseManager.dataSource.connection.use { connection ->
            connection.autoCommit = false
            try {
                val newlySent = markDeliverySent(connection, item.id, telegramMessageId, now)
                if (newlySent && item.operation == MailOutboxOperation.SEND_NOTIFICATION && item.emailMetadata != null) {
                    enqueueEnrichment(connection, item, now)
                }
                connection.commit()
            } catch (exception: Exception) {
                runCatching { connection.rollback() }
                throw exception
            }
        }
    }

    suspend fun markSummaryInactive(
        accountKey: String,
        uidValidity: Long,
        uid: Long,
        now: Instant = Instant.now(),
    ): Boolean = withContext(DatabaseManager.dispatcher) {
        val sql = """
        UPDATE mail_notification_outbox
        SET summary_active = 0, updated_at = ?
        WHERE account_key = ? AND uid_validity = ? AND uid = ? AND operation = ? AND status IN (?, ?)
        """.trimIndent()

        DatabaseManager.dataSource.connection.use { connection ->
            connection.prepareStatement(sql).use { statement ->
                statement.setLong(1, now.toEpochMilli())
                statement.setString(2, accountKey)
                statement.setLong(3, uidValidity)
                statement.setLong(4, uid)
                statement.setString(5, MailOutboxOperation.SEND_NOTIFICATION.name)
                statement.setString(6, MailOutboxStatus.PROCESSING.name)
                statement.setString(7, MailOutboxStatus.SENT.name)

                statement.executeUpdate() == 1
            }
        }
    }

    suspend fun markSummaryReady(
        accountKey: String,
        uidValidity: Long,
        uid: Long,
        telegramMessageId: Long,
        now: Instant = Instant.now(),
    ): Boolean = withContext(DatabaseManager.dispatcher) {
        require(telegramMessageId > 0) { "Telegram message ID must be greater than zero" }

        val sql = """
        UPDATE mail_notification_outbox
        SET telegram_message_id = ?, summary_active = 1, updated_at = ?
        WHERE account_key = ? AND uid_validity = ? AND uid = ? AND operation = ? AND status IN (?, ?)
        """.trimIndent()

        DatabaseManager.dataSource.connection.use { connection ->
            connection.prepareStatement(sql).use { statement ->
                statement.setLong(1, telegramMessageId)
                statement.setLong(2, now.toEpochMilli())
                statement.setString(3, accountKey)
                statement.setLong(4, uidValidity)
                statement.setLong(5, uid)
                statement.setString(6, MailOutboxOperation.SEND_NOTIFICATION.name)
                statement.setString(7, MailOutboxStatus.PROCESSING.name)
                statement.setString(8, MailOutboxStatus.SENT.name)

                statement.executeUpdate() == 1
            }
        }
    }

    suspend fun markRetry(
        id: Long,
        nextAttemptAt: Instant,
        error: String,
        now: Instant = Instant.now(),
    ) = withContext(DatabaseManager.dispatcher) {
        require(id > 0) { "Outbox ID must be greater than zero" }
        require(!nextAttemptAt.isBefore(now)) { "Next retry time must not be before the current time" }

        val sql = """
            UPDATE mail_notification_outbox
            SET status = ?, attempts = attempts + 1, next_attempt_at = ?, locked_at = NULL, last_error = ?, updated_at = ?
            WHERE id = ? AND status = ?
        """.trimIndent()

        DatabaseManager.dataSource.connection.use { connection ->
            connection.prepareStatement(sql).use { statement ->
                statement.setString(1, MailOutboxStatus.RETRY.name)
                statement.setLong(2, nextAttemptAt.toEpochMilli())
                statement.setString(3, sanitizeError(error))
                statement.setLong(4, now.toEpochMilli())
                statement.setLong(5, id)
                statement.setString(6, MailOutboxStatus.PROCESSING.name)

                check(statement.executeUpdate() == 1) { "Outbox item $id is not in PROCESSING state" }
            }
        }
    }

    suspend fun markDead(
        id: Long,
        error: String,
        now: Instant = Instant.now(),
        noticePending: Boolean = false,
    ) {
        require(id > 0) { "Outbox ID must be greater than zero" }
        updateTerminalState(
            id = id,
            status = MailOutboxStatus.DEAD,
            telegramMessageId = null,
            lastError = sanitizeError(error),
            incrementAttempts = true,
            now = now,
            noticePending = noticePending,
        )
    }

    /** Карточка письма могла не дойти: попадет в сводку после восстановления связи. */
    suspend fun markNoticePending(id: Long) = withContext(DatabaseManager.dispatcher) {
        DatabaseManager.dataSource.connection.use { connection ->
            connection.prepareStatement("UPDATE mail_notification_outbox SET notice_pending = 1 WHERE id = ?").use { statement ->
                statement.setLong(1, id)
                statement.executeUpdate()
            }
        }
    }

    /** Письма, о которых нужно рассказать в сводке после сбоя связи. */
    suspend fun pendingNotices(limit: Int = 500): List<MailOutboxItem> = withContext(DatabaseManager.dispatcher) {
        DatabaseManager.dataSource.connection.use { connection ->
            connection.prepareStatement(
                "SELECT * FROM mail_notification_outbox WHERE notice_pending = 1 ORDER BY id LIMIT ?",
            ).use { statement ->
                statement.setInt(1, limit)
                statement.executeQuery().use { result ->
                    buildList {
                        while (result.next()) add(result.toOutboxItem())
                    }
                }
            }
        }
    }

    suspend fun clearNotices(ids: Collection<Long>) {
        if (ids.isEmpty()) return
        withContext(DatabaseManager.dispatcher) {
            DatabaseManager.dataSource.connection.use { connection ->
                connection.prepareStatement("UPDATE mail_notification_outbox SET notice_pending = 0 WHERE id = ?").use { statement ->
                    ids.forEach { id ->
                        statement.setLong(1, id)
                        statement.addBatch()
                    }
                    statement.executeBatch()
                }
            }
        }
    }

    suspend fun recoverInterrupted(now: Instant = Instant.now()): Int = withContext(DatabaseManager.dispatcher) {
        val sql = """
            UPDATE mail_notification_outbox
            SET status = ?, next_attempt_at = ?, locked_at = NULL, last_error = COALESCE(last_error, 'Recovered after application restart'), updated_at = ?
            WHERE status = ?
        """.trimIndent()

        DatabaseManager.dataSource.connection.use { connection ->
            connection.prepareStatement(sql).use { statement ->
                val timestamp = now.toEpochMilli()
                statement.setString(1, MailOutboxStatus.RETRY.name)
                statement.setLong(2, timestamp)
                statement.setLong(3, timestamp)
                statement.setString(4, MailOutboxStatus.PROCESSING.name)
                statement.executeUpdate()
            }
        }
    }

    // Повторная попытка и позднее обновление карточки могут только усилить ограничение.
    internal suspend fun protectCard(item: MailOutboxItem, current: CardPrivacy): CardPrivacy {
        val effective = maxOf(item.cardPrivacy, current)
        if (effective == item.cardPrivacy) return effective
        return withContext(DatabaseManager.dispatcher) {
            DatabaseManager.dataSource.connection.use { connection ->
                connection.prepareStatement(
                    "UPDATE mail_notification_outbox SET card_privacy = MAX(card_privacy, ?) WHERE id = ? RETURNING card_privacy",
                ).use { statement ->
                    statement.setInt(1, effective.ordinal)
                    statement.setLong(2, item.id)
                    statement.executeQuery().use { rs ->
                        check(rs.next()) { "Missing outbox notification" }
                        CardPrivacy.stored(rs.getInt(1))
                    }
                }
            }
        }
    }

    suspend fun find(
        accountKey: String,
        uidValidity: Long,
        uid: Long,
        operation: MailOutboxOperation = MailOutboxOperation.SEND_NOTIFICATION,
    ): MailOutboxItem? = withContext(DatabaseManager.dispatcher) {
        val sql = "SELECT * FROM mail_notification_outbox WHERE account_key = ? AND uid_validity = ? AND uid = ? AND operation = ?"
        DatabaseManager.dataSource.connection.use { connection ->
            connection.prepareStatement(sql).use { statement ->
                statement.setString(1, accountKey)
                statement.setLong(2, uidValidity)
                statement.setLong(3, uid)
                statement.setString(4, operation.name)
                statement.executeQuery().use { result ->
                    if (result.next()) result.toOutboxItem() else null
                }
            }
        }
    }

    /** Read-only history: only SEND_NOTIFICATION, exact owned account keys, stable ID cursor. */
    suspend fun history(
        ownerId: Long,
        accountIds: Map<String, Long>,
        status: String,
        since: Instant?,
        beforeId: Long?,
        privacy: CardPrivacy,
    ): List<NotificationHistoryEntry> = withContext(DatabaseManager.dispatcher) {
        require(ownerId > 0)
        val owned = accountIds.filterKeys { it.startsWith("$ownerId:") }
        if (owned.isEmpty()) return@withContext emptyList()
        val statusClause = when (status) {
            "all" -> ""
            "sent" -> " AND status='SENT'"
            "pending" -> " AND status IN ('PENDING','PROCESSING','RETRY')"
            "failed" -> " AND status='DEAD'"
            else -> error("Invalid history filter")
        }
        val placeholders = owned.keys.joinToString(",") { "?" }
        val sql = """SELECT * FROM mail_notification_outbox
            WHERE account_key IN ($placeholders) AND operation='SEND_NOTIFICATION'
            AND (? IS NULL OR created_at >= ?) AND (? IS NULL OR id < ?)
            $statusClause ORDER BY id DESC LIMIT 31"""
        DatabaseManager.dataSource.connection.use { connection ->
            connection.prepareStatement(sql).use { statement ->
                var i = 1
                owned.keys.forEach { statement.setString(i++, it) }
                statement.setNullableInstant(i++, since)
                statement.setNullableInstant(i++, since)
                repeat(2) {
                    if (beforeId == null) statement.setNull(i++, java.sql.Types.BIGINT)
                    else statement.setLong(i++, beforeId)
                }
                statement.executeQuery().use { rows -> buildList {
                    while (rows.next()) {
                        val item = rows.toOutboxItem()
                        val effective = maxOf(privacy, item.cardPrivacy)
                        val reason = historyReason(item)
                        add(NotificationHistoryEntry(
                            id = item.id,
                            accountId = owned.getValue(item.accountKey),
                            status = if (item.status == MailOutboxStatus.DEAD && reason == "unconfirmed") "UNKNOWN" else item.status.name,
                            subject = item.emailMetadata?.subject?.take(300)?.takeIf { effective == CardPrivacy.FULL },
                            sender = item.emailMetadata?.from?.take(300)?.takeIf { effective == CardPrivacy.FULL },
                            receivedAt = item.emailMetadata?.receivedAt?.toEpochMilli(),
                            queuedAt = item.createdAt.toEpochMilli(),
                            deliveredAt = rows.getNullableInstant("delivered_at")?.toEpochMilli(),
                            nextAttemptAt = item.nextAttemptAt.toEpochMilli().takeIf {
                                item.status == MailOutboxStatus.PENDING || item.status == MailOutboxStatus.RETRY
                            },
                            failedAttempts = item.attempts,
                            reason = reason,
                        ))
                    }
                } }
            }
        }
    }

    // Never return raw exceptions: they may contain addresses, URLs or credentials.
    private fun historyReason(item: MailOutboxItem): String? {
        if (item.status !in setOf(MailOutboxStatus.RETRY, MailOutboxStatus.DEAD)) return null
        val error = item.lastError.orEmpty().lowercase()
        return when {
            "delivery unknown" in error || "did not confirm delivery" in error -> "unconfirmed"
            "bot was blocked" in error || "chat not found" in error || "user is deactivated" in error -> "chat_unavailable"
            "429" in error || "rate limit" in error || "too many requests" in error -> "rate_limit"
            "recovered after application restart" in error -> "restart"
            "account" in error && ("not found" in error || "no longer" in error) -> "account_unavailable"
            "transport" in error || "timeout" in error || "connection" in error -> "network"
            "gave up after" in error -> "attempts_exhausted"
            else -> "delivery_error"
        }
    }

    /** Сколько записей с этой операцией и статусом обновлено начиная с момента since (для статистики). */
    suspend fun countSince(
        operation: MailOutboxOperation,
        status: MailOutboxStatus,
        since: Instant,
    ): Long = withContext(DatabaseManager.dispatcher) {
        val sql = "SELECT COUNT(*) FROM mail_notification_outbox WHERE operation = ? AND status = ? AND updated_at >= ?"
        DatabaseManager.dataSource.connection.use { connection ->
            connection.prepareStatement(sql).use { statement ->
                statement.setString(1, operation.name)
                statement.setString(2, status.name)
                statement.setLong(3, since.toEpochMilli())
                statement.executeQuery().use { result -> if (result.next()) result.getLong(1) else 0 }
            }
        }
    }

    /** Сколько писем доставлено владельцу с момента since (сводка в конце пробного периода). */
    suspend fun countSentForOwner(ownerId: Long, since: Instant): Long = withContext(DatabaseManager.dispatcher) {
        val sql = "SELECT COUNT(*) FROM mail_notification_outbox " +
            "WHERE operation = ? AND status = ? AND account_key LIKE ? AND updated_at >= ?"
        DatabaseManager.dataSource.connection.use { connection ->
            connection.prepareStatement(sql).use { statement ->
                statement.setString(1, MailOutboxOperation.SEND_NOTIFICATION.name)
                statement.setString(2, MailOutboxStatus.SENT.name)
                statement.setString(3, "$ownerId:%")
                statement.setLong(4, since.toEpochMilli())
                statement.executeQuery().use { result -> if (result.next()) result.getLong(1) else 0 }
            }
        }
    }

    /** Удаляет все уведомления пользователя (по просьбе удалить его данные). Ключ ящика начинается с id владельца. */
    suspend fun deleteOwner(ownerId: Long): Int = withContext(DatabaseManager.dispatcher) {
        DatabaseManager.dataSource.connection.use { connection ->
            connection.prepareStatement("DELETE FROM mail_notification_outbox WHERE account_key LIKE ?").use { statement ->
                statement.setString(1, "$ownerId:%")
                statement.executeUpdate()
            }
        }
    }

    suspend fun countByStatus(status: MailOutboxStatus): Long = withContext(DatabaseManager.dispatcher) {
        val sql = "SELECT COUNT(*) AS item_count FROM mail_notification_outbox WHERE status = ?"
        DatabaseManager.dataSource.connection.use { connection ->
            connection.prepareStatement(sql).use { statement ->
                statement.setString(1, status.name)
                statement.executeQuery().use { result ->
                    check(result.next())
                    result.getLong("item_count")
                }
            }
        }
    }

    private fun markDeliverySent(connection: Connection, id: Long, telegramMessageId: Long, now: Instant): Boolean {
        val sql = """
        UPDATE mail_notification_outbox
        SET status = ?, locked_at = NULL, telegram_message_id = ?, last_error = NULL, updated_at = ?, delivered_at = ?
        WHERE id = ? AND status = ?
        """.trimIndent()

        connection.prepareStatement(sql).use { statement ->
            statement.setString(1, MailOutboxStatus.SENT.name)
            statement.setLong(2, telegramMessageId)
            statement.setLong(3, now.toEpochMilli())
            statement.setLong(4, now.toEpochMilli())
            statement.setLong(5, id)
            statement.setString(6, MailOutboxStatus.PROCESSING.name)
            if (statement.executeUpdate() == 1) return true
        }

        // Повтор записи после уже выполненного COMMIT не меняет состояние и не создает новые задачи.
        connection.prepareStatement(
            "SELECT status, telegram_message_id FROM mail_notification_outbox WHERE id = ?",
        ).use { statement ->
            statement.setLong(1, id)
            statement.executeQuery().use { result ->
                if (result.next() && result.getString("status") == MailOutboxStatus.SENT.name &&
                    result.getLong("telegram_message_id") == telegramMessageId
                ) return false
            }
        }
        // Например, пользователь удалил данные во время отправки. Не восстанавливаем удаленную задачу.
        throw OutboxCompletionConflictException("Outbox item $id is not in PROCESSING state and has no matching SENT result")
    }

    private fun enqueueEnrichment(connection: Connection, item: MailOutboxItem, now: Instant) {
        val metadata = requireNotNull(item.emailMetadata)
        val timestamp = now.toEpochMilli()
        val sql = """
        INSERT OR IGNORE INTO mail_notification_outbox (
            account_key, account_code, uid_validity, uid, sender, subject, sent_at, received_at,
            operation, status, attempts, next_attempt_at, locked_at, telegram_message_id, summary_active,
            last_error, created_at, updated_at
        ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 0, ?, NULL, NULL, 0, NULL, ?, ?)
        """.trimIndent()

        connection.prepareStatement(sql).use { statement ->
            statement.setString(1, item.accountKey)
            statement.setString(2, item.accountCode)
            statement.setLong(3, item.uidValidity)
            statement.setLong(4, item.uid)
            statement.setString(5, metadata.from)
            statement.setString(6, metadata.subject)
            statement.setNullableInstant(7, metadata.sentAt)
            statement.setNullableInstant(8, metadata.receivedAt)
            statement.setString(9, MailOutboxOperation.ENRICH_NOTIFICATION.name)
            statement.setString(10, MailOutboxStatus.PENDING.name)
            statement.setLong(11, timestamp)
            statement.setLong(12, timestamp)
            statement.setLong(13, timestamp)
            statement.executeUpdate()
        }
    }

    private suspend fun updateTerminalState(
        id: Long,
        status: MailOutboxStatus,
        telegramMessageId: Long?,
        lastError: String?,
        incrementAttempts: Boolean,
        now: Instant,
        noticePending: Boolean = false,
    ) = withContext(DatabaseManager.dispatcher) {
        require(status == MailOutboxStatus.SENT || status == MailOutboxStatus.DEAD)
        val attemptUpdate = if (incrementAttempts) "attempts = attempts + 1," else ""
        val sql = """
            UPDATE mail_notification_outbox
            SET status = ?, $attemptUpdate locked_at = NULL, telegram_message_id = ?, last_error = ?, updated_at = ?,
                notice_pending = CASE WHEN ? = 1 THEN 1 ELSE notice_pending END,
                delivered_at = CASE WHEN ? = 'SENT' THEN ? ELSE delivered_at END
            WHERE id = ? AND status = ?
        """.trimIndent()

        DatabaseManager.dataSource.connection.use { connection ->
            connection.prepareStatement(sql).use { statement ->
                statement.setString(1, status.name)
                if (telegramMessageId == null) statement.setNull(2, java.sql.Types.BIGINT) else statement.setLong(2, telegramMessageId)
                statement.setString(3, lastError)
                statement.setLong(4, now.toEpochMilli())
                statement.setInt(5, if (noticePending) 1 else 0)
                statement.setString(6, status.name)
                statement.setLong(7, now.toEpochMilli())
                statement.setLong(8, id)
                statement.setString(9, MailOutboxStatus.PROCESSING.name)
                check(statement.executeUpdate() == 1) { "Outbox item $id is not in PROCESSING state" }
            }
        }
    }

    private fun ensureColumn(connection: Connection, columnName: String, definition: String) {
        val columnExists = connection.createStatement().use { statement ->
            statement.executeQuery("PRAGMA table_info(mail_notification_outbox)").use { result ->
                var found = false
                while (result.next()) {
                    if (result.getString("name") == columnName) {
                        found = true
                        break
                    }
                }
                found
            }
        }
        if (!columnExists) {
            connection.createStatement().use { statement ->
                statement.executeUpdate("ALTER TABLE mail_notification_outbox ADD COLUMN $columnName $definition")
            }
        }
    }

    private fun java.sql.PreparedStatement.setNullableInstant(parameterIndex: Int, value: Instant?) {
        if (value == null) setNull(parameterIndex, java.sql.Types.BIGINT) else setLong(parameterIndex, value.toEpochMilli())
    }

    private fun ResultSet.getNullableInstant(columnName: String): Instant? {
        val value = getLong(columnName)
        return if (wasNull()) null else Instant.ofEpochMilli(value)
    }

    private fun ResultSet.toOutboxItem(): MailOutboxItem {
        val telegramMessageIdValue = getLong("telegram_message_id")
        val telegramMessageId = if (wasNull()) null else telegramMessageIdValue
        val sender = getString("sender")
        val subject = getString("subject")
        val emailMetadata = if (sender == null || subject == null) null else MailOutboxEmailMetadata(
            from = sender, subject = subject, sentAt = getNullableInstant("sent_at"), receivedAt = getNullableInstant("received_at")
        )

        return MailOutboxItem(
            id = getLong("id"),
            accountKey = getString("account_key"),
            accountCode = getString("account_code"),
            uidValidity = getLong("uid_validity"),
            uid = getLong("uid"),
            emailMetadata = emailMetadata,
            operation = MailOutboxOperation.valueOf(getString("operation")),
            status = MailOutboxStatus.valueOf(getString("status")),
            attempts = getInt("attempts"),
            nextAttemptAt = Instant.ofEpochMilli(getLong("next_attempt_at")),
            lockedAt = getNullableInstant("locked_at"),
            telegramMessageId = telegramMessageId,
            summaryActive = getInt("summary_active") == 1,
            lastError = getString("last_error"),
            createdAt = Instant.ofEpochMilli(getLong("created_at")),
            updatedAt = Instant.ofEpochMilli(getLong("updated_at")),
            cardPrivacy = CardPrivacy.stored(getInt("card_privacy")),
        )
    }

    private fun sanitizeError(error: String): String = error.replace('\r', ' ').replace('\n', ' ').trim().ifBlank { "Unknown error" }.take(500)
}
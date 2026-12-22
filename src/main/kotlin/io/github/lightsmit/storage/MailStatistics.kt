package io.github.lightsmit.storage

import io.github.lightsmit.service.CardPrivacy
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import java.time.Instant
import java.time.ZoneId

@Serializable
data class MailStatsCounts(
    val queued: Long, val sent: Long, val pending: Long, val failed: Long, val unknown: Long,
    val deliveryRate: Double?, val averageDelayMs: Long?, val delaySamples: Long,
)

@Serializable
data class MailStatsDay(val date: String, val counts: MailStatsCounts)

@Serializable
data class MailStatsAccount(val accountId: Long, val counts: MailStatsCounts)

@Serializable
data class MailStatsSender(val sender: String, val count: Long)

@Serializable
data class MailStatsEvent(val id: Long, val accountId: Long, val status: String, val queuedAt: Long)

@Serializable
data class MailStatistics(
    val current: MailStatsCounts,
    val previous: MailStatsCounts,
    val daily: List<MailStatsDay>,
    val accounts: List<MailStatsAccount>,
    val heatmap: List<List<Long>>,
    val topSenders: List<MailStatsSender>,
    val sendersVisible: Boolean,
    val recent: List<MailStatsEvent>,
    val zone: String,
)

private class StatsCounter {
    var queued = 0L
    var sent = 0L
    var pending = 0L
    var failed = 0L
    var unknown = 0L
    private var delayTotal = 0.0
    private var delaySamples = 0L

    fun add(status: String, delayMs: Long?) {
        queued++
        when (status) {
            "SENT" -> {
                sent++
                if (delayMs != null && delayMs >= 0) {
                    delayTotal += delayMs.toDouble()
                    delaySamples++
                }
            }
            "DEAD" -> failed++
            "UNKNOWN" -> unknown++
            else -> pending++
        }
    }

    fun snapshot() = MailStatsCounts(
        queued, sent, pending, failed, unknown,
        if (sent + failed == 0L) null else 100.0 * sent / (sent + failed),
        if (delaySamples == 0L) null else (delayTotal / delaySamples).toLong(),
        delaySamples,
    )
}

// Cohorts by queue time, not by mailbox arrival time. No IMAP connection or mailbox text is required.
suspend fun MailNotificationOutboxRepository.statistics(
    ownerId: Long,
    accountIds: Map<String, Long>,
    days: Int,
    zone: ZoneId,
    privacy: CardPrivacy,
    now: Instant = Instant.now(),
): MailStatistics = withContext(DatabaseManager.dispatcher) {
    require(ownerId > 0 && days in setOf(7, 30, 90))
    val owned = accountIds.filterKeys { it.startsWith("$ownerId:") }
    val localNow = now.atZone(zone)
    val today = localNow.toLocalDate()
    val first = today.minusDays(days.toLong() - 1)
    val start = first.atStartOfDay(zone).toInstant().toEpochMilli()
    val previousStart = first.minusDays(days.toLong()).atStartOfDay(zone).toInstant().toEpochMilli()
    // Compare the same elapsed local calendar period, including the partial last day.
    val previousEnd = localNow.minusDays(days.toLong()).toInstant().toEpochMilli()
    val end = now.toEpochMilli()
    val current = StatsCounter()
    val previous = StatsCounter()
    val daily = (0 until days).associate { first.plusDays(it.toLong()) to StatsCounter() }
    val accounts = owned.values.distinct().associateWith { StatsCounter() }
    val heatmap = List(7) { MutableList(24) { 0L } }
    val recent = ArrayList<MailStatsEvent>(5)
    val senders = mutableListOf<MailStatsSender>()
    if (owned.isNotEmpty()) {
        val scope = "account_key IN (${owned.keys.joinToString(",") { "?" }}) AND operation='SEND_NOTIFICATION'"
        DatabaseManager.dataSource.connection.use { connection ->
            connection.autoCommit = false
            try {
                connection.prepareStatement("""
                    SELECT id, account_key, status, last_error, created_at, delivered_at
                    FROM mail_notification_outbox WHERE $scope AND created_at >= ? AND created_at <= ?
                    ORDER BY created_at DESC, id DESC
                """.trimIndent()).use { statement ->
                    var i = 1
                    owned.keys.forEach { statement.setString(i++, it) }
                    statement.setLong(i++, previousStart)
                    statement.setLong(i, end)
                    statement.executeQuery().use { rows ->
                        while (rows.next()) {
                            val at = rows.getLong("created_at")
                            val accountId = owned.getValue(rows.getString("account_key"))
                            val rawStatus = rows.getString("status")
                            val error = rows.getString("last_error").orEmpty().lowercase()
                            val status = if (rawStatus == "DEAD" &&
                                ("delivery unknown" in error || "did not confirm delivery" in error)) "UNKNOWN" else rawStatus
                            val delivered = rows.getLong("delivered_at")
                            val delay = if (rows.wasNull() || delivered < at || delivered > end) null else delivered - at
                            if (at < start) {
                                if (at <= previousEnd) previous.add(status, delay)
                                continue
                            }
                            current.add(status, delay)
                            accounts.getValue(accountId).add(status, delay)
                            val local = Instant.ofEpochMilli(at).atZone(zone)
                            daily.getValue(local.toLocalDate()).add(status, delay)
                            val weekday = local.dayOfWeek.value - 1
                            heatmap[weekday][local.hour]++
                            if (recent.size < 5) recent.add(MailStatsEvent(rows.getLong("id"), accountId, status, at))
                        }
                    }
                }
                // SQL groups only metadata that both the current and stored privacy levels allow.
                if (privacy == CardPrivacy.FULL) {
                    connection.prepareStatement("""
                        SELECT substr(trim(sender),1,300) AS label, count(*) AS amount
                        FROM mail_notification_outbox WHERE $scope AND created_at >= ? AND created_at <= ?
                        AND card_privacy = ? AND sender IS NOT NULL AND trim(sender) <> ''
                        GROUP BY label ORDER BY amount DESC, label ASC LIMIT 8
                    """.trimIndent()).use { statement ->
                        var i = 1
                        owned.keys.forEach { statement.setString(i++, it) }
                        statement.setLong(i++, start)
                        statement.setLong(i++, end)
                        statement.setInt(i, CardPrivacy.FULL.ordinal)
                        statement.executeQuery().use { rows ->
                            while (rows.next()) senders.add(MailStatsSender(rows.getString("label"), rows.getLong("amount")))
                        }
                    }
                }
            } finally {
                connection.rollback()
            }
        }
    }
    MailStatistics(
        current.snapshot(), previous.snapshot(),
        daily.map { MailStatsDay(it.key.toString(), it.value.snapshot()) },
        accounts.map { MailStatsAccount(it.key, it.value.snapshot()) },
        heatmap, senders, privacy == CardPrivacy.FULL, recent, zone.id,
    )
}

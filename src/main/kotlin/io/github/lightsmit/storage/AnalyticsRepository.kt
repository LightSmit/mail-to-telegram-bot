package io.github.lightsmit.storage

import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import java.sql.Connection
import java.sql.ResultSet
import java.time.Instant
import java.time.LocalDate

@Serializable
data class AnalyticsDay(val date: String, val newUsers: Int, val activeUsers: Int?)

@Serializable
data class AnalyticsActive(val users: Int, val complete: Boolean)

@Serializable
data class AnalyticsRetention(val day: Int, val eligible: Int, val returned: Int)

@Serializable
data class AnalyticsSource(val source: String, val users: Int, val connected: Int, val paid: Int)

@Serializable
data class AnalyticsConversion(val users: Int, val connected: Int, val paid: Int)

@Serializable
data class AnalyticsTrial(val users: Int, val paid: Int)

@Serializable
data class AnalyticsReport(
    val days: Int,
    val today: String,
    val historyStarted: String,
    val newUsers: Int,
    val previousNewUsers: Int,
    val active: AnalyticsActive,
    val previousActive: AnalyticsActive,
    val dau: AnalyticsActive,
    val wau: AnalyticsActive,
    val mau: AnalyticsActive,
    val daily: List<AnalyticsDay>,
    val retention: List<AnalyticsRetention>,
    val conversion: AnalyticsConversion,
    val trial: AnalyticsTrial,
    val sources: List<AnalyticsSource>,
    val providers: Map<String, Int>,
    val promotions: List<PromotionMetric> = emptyList(),
)

/**
 * Completed UTC days in the selected window; DAU/WAU/MAU include today.
 * Historical activity before collection is unknown, never reconstructed from last_seen_at.
 */
class AnalyticsRepository {
    suspend fun report(days: Int, excludedIds: Set<Long>, now: Instant = Instant.now()): AnalyticsReport =
        withContext(DatabaseManager.dispatcher) {
            DatabaseManager.dataSource.connection.use { connection ->
                read(connection, days, excludedIds, now)
            }
        }

    internal fun read(connection: Connection, requestedDays: Int, excludedIds: Set<Long>, now: Instant): AnalyticsReport {
        val days = requestedDays.coerceIn(1, 90)
        val today = ActivityHistory.day(now)
        val from = today - days
        val previous = from - days
        val historyStart = connection.query("SELECT start_day FROM activity_history_meta WHERE id=1") {
            it.getLong(1)
        }.single()
        val fullFrom = maxOf(historyStart + 1, today - ActivityHistory.KEEP_DAYS + 1)
        val filter = if (excludedIds.isEmpty()) "" else "WHERE user_id NOT IN (${excludedIds.joinToString(",")})"
        // IDs are Long values from the server configuration, not request parameters.
        val users = "SELECT user_id, first_seen_at FROM bot_users $filter"
        fun date(day: Long) = LocalDate.ofEpochDay(day).toString()
        fun millis(day: Long) = day * 86_400_000L
        fun newCount(start: Long, end: Long) = connection.query(
            "SELECT count(*) FROM ($users) u WHERE first_seen_at >= ? AND first_seen_at < ?",
            millis(start), millis(end),
        ) { it.getInt(1) }.single()
        fun activity(start: Long, end: Long): AnalyticsActive {
            val count = connection.query(
                """
                SELECT count(DISTINCT a.user_id) FROM user_activity_days a JOIN ($users) u ON u.user_id=a.user_id
                WHERE a.day >= ? AND a.day < ?
                """.trimIndent(),
                start, end,
            ) { it.getInt(1) }.single()
            return AnalyticsActive(count, start >= fullFrom)
        }
        val newByDay = connection.query(
            """
            SELECT first_seen_at / 86400000 AS day, count(*) FROM ($users) u
            WHERE first_seen_at >= ? AND first_seen_at < ? GROUP BY day
            """.trimIndent(),
            millis(from), millis(today),
        ) { it.getLong(1) to it.getInt(2) }.toMap()
        val activeByDay = connection.query(
            """
            SELECT a.day, count(*) FROM user_activity_days a JOIN ($users) u ON u.user_id=a.user_id
            WHERE a.day >= ? AND a.day < ? GROUP BY a.day
            """.trimIndent(),
            from, today,
        ) { it.getLong(1) to it.getInt(2) }.toMap()
        val daily = (from until today).map { day ->
            AnalyticsDay(date(day), newByDay[day] ?: 0, if (day >= fullFrom) activeByDay[day] ?: 0 else null)
        }
        val retention = listOf(1, 7, 30).map { offset ->
            // New users whose D+N observation day has completely elapsed.
            val start = maxOf(from, fullFrom)
            val end = today - offset
            if (start >= end) AnalyticsRetention(offset, 0, 0)
            else connection.query(
                """
                SELECT count(*), coalesce(sum(CASE WHEN a.user_id IS NOT NULL THEN 1 ELSE 0 END), 0)
                FROM ($users) u LEFT JOIN user_activity_days a
                ON a.user_id=u.user_id AND a.day=(u.first_seen_at / 86400000) + ?
                WHERE u.first_seen_at >= ? AND u.first_seen_at < ?
                """.trimIndent(),
                offset.toLong(), millis(start), millis(end),
            ) { AnalyticsRetention(offset, it.getInt(1), it.getInt(2)) }.single()
        }
        // Existing first-event funnel: cohort by first /start, outcome to the report time.
        val cohort = """
            SELECT s.user_id, coalesce(nullif(s.detail,''), 'direct') AS source, s.at
            FROM funnel_events s JOIN ($users) u ON u.user_id=s.user_id
            WHERE s.step='start' AND s.at >= ? AND s.at < ?
        """.trimIndent()
        val sources = connection.query(
            """
            SELECT c.source, count(*),
                sum(CASE WHEN EXISTS (SELECT 1 FROM funnel_events f
                    WHERE f.user_id=c.user_id AND f.step='connected' AND f.at >= c.at AND f.at <= ?) THEN 1 ELSE 0 END),
                sum(CASE WHEN EXISTS (SELECT 1 FROM payments p
                    WHERE p.user_id=c.user_id AND p.refunded=0 AND p.created_at >= c.at AND p.created_at <= ?) THEN 1 ELSE 0 END)
            FROM ($cohort) c GROUP BY c.source ORDER BY count(*) DESC, c.source
            """.trimIndent(),
            now.toEpochMilli(), now.toEpochMilli(), millis(from), millis(today),
        ) { AnalyticsSource(it.getString(1), it.getInt(2), it.getInt(3), it.getInt(4)) }
        val providers = connection.query(
            """
            SELECT coalesce(nullif(f.detail,''), 'other'), count(*)
            FROM ($cohort) c JOIN funnel_events f ON f.user_id=c.user_id AND f.step='provider'
            WHERE f.at >= c.at AND f.at <= ?
            GROUP BY 1 ORDER BY count(*) DESC, 1
            """.trimIndent(),
            millis(from), millis(today), now.toEpochMilli(),
        ) { it.getString(1) to it.getInt(2) }.toMap()
        // First recorded trial, paid only if first non-refunded payment was after trial.
        val trial = connection.query(
            """
            SELECT count(*), coalesce(sum(CASE WHEN (
                SELECT min(p.created_at) FROM payments p WHERE p.user_id=t.user_id
                    AND p.refunded=0 AND p.created_at <= ?
                ) >= t.at THEN 1 ELSE 0 END), 0)
            FROM funnel_events t JOIN ($users) u ON u.user_id=t.user_id
            WHERE t.step='trial' AND t.at >= ? AND t.at < ?
            """.trimIndent(),
            now.toEpochMilli(), millis(from), millis(today),
        ) { AnalyticsTrial(it.getInt(1), it.getInt(2)) }.single()

        return AnalyticsReport(
            days, date(today), date(historyStart),
            newCount(from, today), newCount(previous, from),
            activity(from, today), activity(previous, from),
            activity(today, today + 1), activity(today - 6, today + 1), activity(today - 29, today + 1),
            daily, retention,
            AnalyticsConversion(sources.sumOf { it.users }, sources.sumOf { it.connected }, sources.sumOf { it.paid }),
            trial, sources, providers, PromotionMetrics.read(connection, days, excludedIds, now),
        )
    }

    private fun <T> Connection.query(sql: String, vararg args: Long, map: (ResultSet) -> T): List<T> =
        prepareStatement(sql).use { statement ->
            args.forEachIndexed { index, value -> statement.setLong(index + 1, value) }
            statement.executeQuery().use { rs -> buildList { while (rs.next()) add(map(rs)) } }
        }
}

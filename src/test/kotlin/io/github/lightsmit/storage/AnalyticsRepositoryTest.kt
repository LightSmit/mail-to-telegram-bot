package io.github.lightsmit.storage

import kotlinx.coroutines.runBlocking
import java.nio.file.Path
import java.time.Instant
import java.time.temporal.ChronoUnit
import kotlin.io.path.createTempDirectory
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AnalyticsRepositoryTest {
    private lateinit var dir: Path
    private lateinit var users: BotUserRepository
    private lateinit var events: FunnelRepository
    private val now = Instant.parse("2026-12-21T12:00:00Z")
    private val today = ActivityHistory.day(now)

    @BeforeTest
    fun setup() {
        DatabaseManager.close()
        dir = createTempDirectory("analytics-test-")
        DatabaseManager.init(dir.resolve("test.db"))
        users = BotUserRepository()
        events = FunnelRepository()
        SubscriptionRepository()
        startHistory(-100)
    }

    @AfterTest
    fun cleanup() {
        DatabaseManager.close()
        dir.toFile().deleteRecursively()
    }

    private fun at(offset: Long): Instant = now.plus(offset, ChronoUnit.DAYS)
    private fun sql(statement: String) {
        DatabaseManager.dataSource.connection.use { c -> c.createStatement().use { it.executeUpdate(statement) } }
    }
    private fun startHistory(offset: Long) = sql("UPDATE activity_history_meta SET start_day=${today + offset}")

    private suspend fun touch(id: Long, vararg offsets: Long) {
        offsets.forEach { users.touch(id, now = at(it)) }
    }

    private suspend fun event(id: Long, step: String, offset: Long, detail: String? = null) {
        events.insert(FunnelEvent(id, step, detail, at(offset)))
    }

    private fun payment(id: Long, key: String, offset: Long, refunded: Boolean = false) {
        sql(
            "INSERT INTO payments(charge_id,user_id,offer,amount,refunded,created_at) " +
                "VALUES('$key',$id,'PRO_MONTH',100,${if (refunded) 1 else 0},${at(offset).toEpochMilli()})",
        )
    }

    private suspend fun report(days: Int = 30) = AnalyticsRepository().report(days, setOf(99), now)

    @Test
    fun `daily activity deduplicates and excludes admin`() = runBlocking {
        touch(1, -3, -1, -1, 0)
        touch(2, -2, 0)
        touch(99, -2, 0)
        val r = report(7)
        assertEquals(2, r.newUsers)
        assertEquals(2, r.active.users)
        assertEquals(2, r.dau.users)
        assertEquals(2, r.wau.users)
        assertEquals(2, r.mau.users)
        assertEquals(1, r.daily.last().activeUsers)
        assertEquals(7, r.daily.size)
        assertTrue(r.active.complete)
    }

    @Test
    fun `missing activity history is not interpreted as zero`() = runBlocking {
        startHistory(-2)
        touch(1, -5, -2, -1, 0)
        sql("DELETE FROM user_activity_days WHERE day < ${today - 2}")
        val r = report(7)
        assertEquals(1, r.daily.first { it.date == "2026-12-16" }.newUsers)
        assertNull(r.daily.first { it.date == "2026-12-16" }.activeUsers)
        assertNull(r.daily.first { it.date == "2026-12-19" }.activeUsers)
        assertEquals(1, r.daily.last().activeUsers)
        assertFalse(r.active.complete)
        assertFalse(r.wau.complete)
        assertTrue(r.dau.complete)
    }

    @Test
    fun `retention counts only matured cohorts with observed history`() = runBlocking {
        touch(1, -32, -31, -25, -2)
        touch(2, -10, -9)
        touch(3, -1, 0)
        touch(99, -32, -31, -25, -2)
        val r = report(90)
        assertEquals(AnalyticsRetention(1, 2, 2), r.retention[0])
        assertEquals(AnalyticsRetention(7, 2, 1), r.retention[1])
        assertEquals(AnalyticsRetention(30, 1, 1), r.retention[2])
    }

    @Test
    fun `source and trial conversion use real non-refunded payments`() = runBlocking {
        touch(1, -5)
        touch(2, -5)
        touch(3, -4)
        touch(99, -5)
        event(1, "start", -5, "tiktok")
        event(1, "provider", -4, "gmail")
        event(1, "connected", -4)
        event(1, "trial", -4)
        payment(1, "paid", -2)
        payment(1, "renewal", -1)
        event(2, "start", -5, "tiktok")
        event(2, "trial", -4)
        event(2, "paid", -2)
        payment(2, "refunded", -2, refunded = true)
        event(3, "start", -4, "habr")
        event(3, "trial", -3)
        payment(3, "before", -5)
        payment(3, "after", -1)
        event(99, "start", -5, "tiktok")
        event(99, "trial", -4)
        payment(99, "admin", -1)
        val r = report(7)
        assertEquals(AnalyticsConversion(3, 1, 2), r.conversion)
        assertEquals(AnalyticsTrial(3, 1), r.trial)
        assertEquals(AnalyticsSource("tiktok", 2, 1, 1), r.sources.first())
        assertEquals(mapOf("gmail" to 1), r.providers)
    }

    @Test
    fun `selected and previous periods do not overlap and today is excluded`() = runBlocking {
        touch(1, -14)
        touch(2, -7)
        touch(3, 0)
        val r = report(7)
        assertEquals(1, r.newUsers)
        assertEquals(1, r.previousNewUsers)
        assertEquals(1, r.active.users)
        assertEquals(1, r.previousActive.users)
        assertEquals(1, r.dau.users)
        assertEquals(90, report(900).days)
        assertEquals(1, report(-1).days)
    }

    @Test
    fun `deleting a user cascades history and pruning retains 365 days`() = runBlocking {
        touch(1, -365, -364, 0)
        touch(2, 0)
        users.delete(2)
        DatabaseManager.dataSource.connection.use { c ->
            ActivityHistory.prune(c, today)
            c.createStatement().use { query ->
                query.executeQuery("SELECT day FROM user_activity_days ORDER BY day").use { rows ->
                    val days = buildList { while (rows.next()) add(rows.getLong(1)) }
                    assertEquals(listOf(today - 364, today), days)
                }
            }
        }
        assertEquals(1, report().dau.users)
    }
}

package io.github.lightsmit.storage

import io.github.lightsmit.service.FunnelService
import kotlinx.coroutines.runBlocking
import java.nio.file.Path
import java.time.Instant
import kotlin.io.path.createTempDirectory
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PromotionMetricsTest {
    private lateinit var dir: Path
    private lateinit var events: FunnelRepository
    private lateinit var users: BotUserRepository
    private val now = Instant.parse("2026-12-21T12:00:00Z")

    @BeforeTest
    fun setup() {
        DatabaseManager.close()
        dir = createTempDirectory("promotion-test-")
        DatabaseManager.init(dir.resolve("test.db"))
        users = BotUserRepository()
        events = FunnelRepository()
        SubscriptionRepository()
    }

    @AfterTest
    fun cleanup() {
        DatabaseManager.close()
        dir.toFile().deleteRecursively()
    }

    private suspend fun event(id: Long, step: String, seconds: Long) {
        users.touch(id, now = now.minusSeconds(seconds))
        events.insert(FunnelEvent(id, step, null, now.minusSeconds(seconds)))
    }

    private fun payment(id: Long, charge: String, offer: String, seconds: Long, refunded: Boolean = false) {
        DatabaseManager.dataSource.connection.use { c ->
            c.prepareStatement("INSERT INTO payments(charge_id,user_id,offer,amount,refunded,created_at) VALUES(?,?,?,100,?,?)").use { s ->
                s.setString(1, charge); s.setLong(2, id); s.setString(3, offer)
                s.setInt(4, if (refunded) 1 else 0); s.setLong(5, now.minusSeconds(seconds).toEpochMilli())
                s.executeUpdate()
            }
        }
    }

    private fun metric(p: PromotionPlacement, days: Int = 7, excluded: Set<Long> = emptySet()) =
        DatabaseManager.dataSource.connection.use { c ->
            PromotionMetrics.read(c, days, excluded, now).single { it.placement == p.key }
        }

    @Test
    fun `recording is unique and click implies view, no onboarding pollution`() = runBlocking {
        users.touch(1, now = now)
        val funnel = FunnelService(events, { now }, setOf(99), { now })
        funnel.recordPromotion(1, PromotionPlacement.HOME_TRIAL, "click")
        funnel.recordPromotion(1, PromotionPlacement.HOME_TRIAL, "view")
        funnel.recordPromotion(1, PromotionPlacement.HOME_TRIAL, "click")
        funnel.recordPromotion(99, PromotionPlacement.HOME_TRIAL, "click")
        assertEquals(2, events.eventsOf(1).size)
        assertTrue(events.eventsOf(99).isEmpty())
        assertTrue(funnel.events(1).isEmpty())
        assertTrue(funnel.recentEvents(10).isEmpty())
        assertEquals(PromotionMetric("home_trial", "PRO", 1, 1, 0, 0), metric(PromotionPlacement.HOME_TRIAL))
    }

    @Test
    fun `only subsequent real non refunded target purchases and trials count`() = runBlocking {
        val p = PromotionPlacement.HOME_TRIAL
        for (id in 1L..4L) {
            event(id, p.viewStep, 100)
            event(id, p.clickStep, 90)
        }
        event(1, "trial", 80)
        event(2, "trial", 110)
        payment(1, "valid", "PRO_MONTH", 70)
        payment(1, "renewal", "PRO_YEAR", 60)
        payment(2, "earlier", "PRO_MONTH", 110)
        payment(3, "refunded", "PRO_MONTH", 70, true)
        payment(4, "other", "BUSINESS_MONTH", 70)
        assertEquals(PromotionMetric("home_trial", "PRO", 4, 4, 1, 1), metric(p))
    }

    @Test
    fun `context has no inferred impression and counts exact Business purchase`() = runBlocking {
        val p = PromotionPlacement.GROUP
        event(1, p.clickStep, 100)
        event(1, "trial", 50)
        payment(1, "wrong", "PRO_MONTH", 40)
        assertEquals(PromotionMetric("group", "BUSINESS", null, 1, 0, 0), metric(p))
        payment(1, "right", "BUSINESS_YEAR", 30)
        assertEquals(1, metric(p).purchases)
        assertNull(metric(p).shown)
    }

    @Test
    fun `period includes current day and excludes admins and removed users`() = runBlocking {
        val p = PromotionPlacement.HOME_PRO
        event(1, p.viewStep, 10)
        event(2, p.viewStep, 8 * 86400L)
        event(99, p.viewStep, 10)
        event(3, p.viewStep, 10)
        events.deleteUser(3)
        assertEquals(1, metric(p, excluded = setOf(99)).shown)
        assertEquals(2, metric(p, days = 30, excluded = setOf(99)).shown)
    }

    @Test
    fun `eligibility follows target and current plan`() {
        assertTrue(PromotionPlacement.HOME_TRIAL.eligible("FREE", true, true))
        assertFalse(PromotionPlacement.HOME_TRIAL.eligible("FREE", true, false))
        assertFalse(PromotionPlacement.HOME_PRO.eligible("FREE", true, true))
        assertFalse(PromotionPlacement.HOME_BUSINESS.eligible("FREE", true, false))
        assertTrue(PromotionPlacement.HOME_BUSINESS.eligible("PRO", true, false))
        assertTrue(PromotionPlacement.GROUP.eligible("FREE", true, false))
        assertFalse(PromotionPlacement.SEARCH.eligible("PRO", true, false))
        assertFalse(PromotionPlacement.GROUP.eligible("BUSINESS", true, false))
        assertFalse(PromotionPlacement.HOME_PRO.eligible("FREE", false, false))
    }
}

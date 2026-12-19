package io.github.lightsmit.billing

import io.github.lightsmit.storage.DatabaseManager
import io.github.lightsmit.storage.FunnelRepository
import io.github.lightsmit.storage.SubscriptionRepository
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import java.nio.file.Path
import java.time.Duration
import java.time.Instant
import kotlin.io.path.createTempDirectory
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class TrialEligibilityTest {
    private lateinit var dir: Path
    private var now = Instant.parse("2026-12-19T10:00:00Z")
    private val week = requireNotNull(GrantTerm.parse("7d"))
    private val config = BillingConfig(enabled = true, trialOnRequest = true)

    @BeforeTest
    fun setup() {
        DatabaseManager.close()
        dir = createTempDirectory("trial-test-")
        DatabaseManager.init(dir.resolve("test.db"))
    }

    @AfterTest
    fun cleanup() {
        DatabaseManager.close()
        dir.toFile().deleteRecursively()
    }

    private fun service(settings: BillingConfig = config) =
        SubscriptionService(SubscriptionRepository(), settings, setOf(99L), clock = { now })

    private fun sql(statement: String) {
        DatabaseManager.dataSource.connection.use { c -> c.createStatement().use { it.executeUpdate(statement) } }
    }

    private fun count(table: String, condition: String): Int =
        DatabaseManager.dataSource.connection.use { c ->
            c.createStatement().use { stmt ->
                stmt.executeQuery("SELECT COUNT(*) FROM $table WHERE $condition").use { rows ->
                    check(rows.next())
                    rows.getInt(1)
                }
            }
        }

    @Test
    fun `expired invite and revoked grant allow exactly one trial`() = runBlocking<Unit> {
        val billing = service()
        val invite = billing.createInvite(Plan.PRO, week, 99L)
        billing.redeemInvite(invite.code, 1L)
        billing.grant(2L, Plan.BUSINESS, week, SubscriptionSource.GRANT)
        assertFalse(billing.trialAvailable(1L))
        assertFalse(billing.resetTrial(1L))
        assertNull(billing.startTrial(2L))
        billing.revoke(2L)
        assertTrue(billing.trialAvailable(2L))
        now = now.plus(Duration.ofDays(7))
        assertEquals(Plan.FREE, billing.plan(1L))
        assertTrue(billing.status(1L).trialAvailable)
        val results = (1..6).map { async { billing.startTrial(1L) } }.awaitAll()
        assertEquals(1, results.count { it != null })
        assertEquals(now.plus(Duration.ofDays(7)), results.filterNotNull().single().expiresAt)
        assertEquals(1, count("subscription_history", "user_id=1 AND source='INVITE'"))
        assertEquals(1, count("invites", "used_by=1"))
        assertEquals(TrialAccess.TRIAL_ACTIVE, billing.trialAccess(1L))
        assertFalse(billing.resetTrial(1L))
        now = now.plus(Duration.ofDays(8))
        assertNull(service().startTrial(1L))
    }

    @Test
    fun `gift after trial preserves use and restore changes only eligibility`() = runBlocking<Unit> {
        val billing = service()
        assertNotNull(billing.startTrial(1L))
        billing.grant(1L, Plan.BUSINESS, week, SubscriptionSource.INVITE)
        assertFalse(billing.resetTrial(1L))
        now = now.plus(Duration.ofDays(8))
        val fresh = service()
        assertEquals(TrialAccess.USED, fresh.trialAccess(1L))
        assertNull(fresh.startTrial(1L))
        val before = assertNotNull(fresh.subscription(1L))
        assertTrue(fresh.resetTrial(1L))
        assertFalse(fresh.resetTrial(1L))
        assertEquals(before.copy(trialState = TrialState.RESTORED), fresh.subscription(1L))
        assertEquals(Plan.FREE, fresh.plan(1L))
        assertEquals(TrialAccess.RESTORED, service().trialAccess(1L))
        assertNotNull(fresh.startTrial(1L))
        now = now.plus(Duration.ofDays(8))
        assertNull(fresh.startTrial(1L))
    }

    @Test
    fun `old rows migrate once including trial hidden by later gift`() = runBlocking<Unit> {
        FunnelRepository()
        sql(
            """CREATE TABLE subscriptions (
                user_id INTEGER PRIMARY KEY, plan TEXT NOT NULL, expires_at INTEGER, source TEXT NOT NULL,
                charge_id TEXT, recurring INTEGER NOT NULL DEFAULT 0, reminded_at INTEGER,
                ended_notified_at INTEGER, updated_at INTEGER NOT NULL)""",
        )
        sql("""INSERT INTO subscriptions(user_id,plan,expires_at,source,updated_at) VALUES
            (1,'PRO',100,'INVITE',10),(2,'PRO',100,'GRANT',10),(3,'PRO',100,'TRIAL',10)""")
        sql("INSERT INTO funnel_events(user_id,step,at) VALUES (2,'trial',1)")
        val billing = service()
        assertTrue(billing.trialAvailable(1L))
        assertEquals(TrialAccess.USED, billing.trialAccess(2L))
        assertEquals(TrialAccess.USED, billing.trialAccess(3L))
        assertTrue(billing.resetTrial(2L))
        val reloaded = service()
        assertTrue(reloaded.trialAvailable(2L))
        assertEquals(1, count("funnel_events", "step='trial'"))
        assertEquals(1, count("subscription_history", "user_id=2"))
        assertNotNull(reloaded.startTrial(2L))
        assertFalse(reloaded.forgetUnlessActive(2L))
        assertEquals(0, count("subscription_history", "user_id=2"))
    }

    @Test
    fun `payment followed by gift stays ineligible even after refund`() = runBlocking<Unit> {
        val billing = service()
        assertNotNull(billing.onPayment(1L, Offer.PRO_YEAR.payload, 1000, "test-stars", null, false))
        billing.refundLast(1L)
        billing.grant(1L, Plan.BUSINESS, week, SubscriptionSource.GRANT)
        now = now.plus(Duration.ofDays(9))
        val fresh = service()
        assertEquals(TrialAccess.PAID, fresh.trialAccess(1L))
        assertFalse(fresh.resetTrial(1L))
        assertNull(fresh.startTrial(1L))
        assertEquals(1, count("payments", "user_id=1 AND refunded=1"))
    }

    @Test
    fun `settings and active subscriptions cannot be overridden by restore`() = runBlocking<Unit> {
        val billing = service()
        billing.grant(1L, Plan.PRO, GrantTerm.Forever, SubscriptionSource.INVITE)
        assertFalse(billing.resetTrial(1L))
        assertNull(billing.startTrial(1L))
        assertFalse(billing.resetTrial(99L))
        assertNull(billing.startTrial(99L))
        assertNotNull(billing.startTrial(2L))
        now = now.plus(Duration.ofDays(8))
        for (settings in listOf(config.copy(enabled = false), config.copy(trialDays = 0), config.copy(trialOnRequest = false))) {
            val disabled = service(settings)
            assertFalse(disabled.resetTrial(2L))
            assertNull(disabled.startTrial(2L))
        }
    }
}

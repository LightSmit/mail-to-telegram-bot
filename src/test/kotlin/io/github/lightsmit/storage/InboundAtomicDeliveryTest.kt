package io.github.lightsmit.storage

import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import java.time.Instant
import kotlin.io.path.createTempDirectory
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class InboundAtomicDeliveryTest {
    private lateinit var inbound: InboundMessageRepository
    private lateinit var state: MailStateRepository
    private lateinit var outbox: MailNotificationOutboxRepository
    private val now = Instant.parse("2026-12-11T00:00:00Z")
    private val key = "42:forward@example.com"
    private val raw = "Subject: Atomic test\r\n\r\nBody".toByteArray()

    @BeforeTest
    fun setup() {
        DatabaseManager.close()
        DatabaseManager.init(createTempDirectory("inbound-atomic-test-").resolve("mail-bot.db"))
        inbound = InboundMessageRepository()
        state = MailStateRepository()
        outbox = MailNotificationOutboxRepository()
    }

    @AfterTest
    fun tearDown() = DatabaseManager.close()

    private suspend fun accept(messageKey: String, filtered: Boolean = false, fail: Boolean = false): Long? =
        inbound.insertAtomically(key, messageKey, raw, now) { connection, uid ->
            state.save(connection, key, 1L, uid)
            if (!filtered) {
                assertTrue(outbox.enqueue(connection, key, "testcode", 1L, uid,
                    MailOutboxEmailMetadata("sender@example.com", "Atomic test", now, now),
                    now = now, deliverAt = now.plusSeconds(60)))
            }
            if (fail) error("Simulated failure before commit")
        }

    @Test
    fun `commits raw message state and scheduled delivery together`() = runBlocking<Unit> {
        val uid = assertNotNull(accept("id:one"))
        assertContentEquals(raw, assertNotNull(inbound.find(key, uid)))
        assertEquals(uid, state.find(key)?.lastUid)
        val item = assertNotNull(outbox.find(key, 1L, uid))
        assertEquals(MailOutboxStatus.PENDING, item.status)
        assertEquals(now.plusSeconds(60), item.nextAttemptAt)
        assertNull(outbox.claimNextDue(now))
    }

    @Test
    fun `rollback removes raw message state and outbox and permits retry`() = runBlocking<Unit> {
        assertFailsWith<IllegalStateException> { accept("id:retry", fail = true) }
        assertNull(state.find(key))
        assertNull(inbound.find(key, 1L))
        assertEquals(0L, outbox.countByStatus(MailOutboxStatus.PENDING))
        val uid = assertNotNull(accept("id:retry"))
        assertNotNull(inbound.find(key, uid))
        assertNotNull(outbox.find(key, 1L, uid))
    }

    @Test
    fun `filtered email remains stored and duplicate is not queued`() = runBlocking<Unit> {
        val uid = assertNotNull(accept("id:filtered", filtered = true))
        assertNotNull(inbound.find(key, uid))
        assertEquals(uid, state.find(key)?.lastUid)
        assertNull(accept("id:filtered"))
        assertNull(outbox.find(key, 1L, uid))
    }

    @Test
    fun `concurrent duplicate requests commit only one notification`() = runBlocking<Unit> {
        val results = coroutineScope {
            (1..5).map { async { accept("id:duplicate") } }.map { it.await() }
        }
        assertEquals(1, results.count { it != null })
        assertEquals(1L, outbox.countByStatus(MailOutboxStatus.PENDING))
        assertEquals(results.filterNotNull().single(), state.find(key)?.lastUid)
    }
}

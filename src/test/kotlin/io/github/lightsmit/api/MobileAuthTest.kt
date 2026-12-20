package io.github.lightsmit.api

import io.github.lightsmit.storage.BotUserRepository
import io.github.lightsmit.storage.DatabaseManager
import kotlinx.coroutines.runBlocking
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.assertFalse

class MobileAuthTest {
    @Test
    fun pairingAndSessionLifecycle() = runBlocking {
        val dir = Files.createTempDirectory("mobile-test")
        var time = 1_000_000L
        try {
            DatabaseManager.init(dir.resolve("test.sqlite"))
            val users = BotUserRepository()
            users.touch(42L)
            users.touch(43L)
            val auth = MobileAuth(42L) { time }
            val first = assertNotNull(auth.start())
            assertEquals("pending", auth.exchange(first.id, first.secret).status)
            assertEquals("slow_down", auth.exchange(first.id, first.secret).status)
            assertNull(auth.prompt(first.id, 43L))
            assertFalse(auth.confirm(first.id, 43L))
            assertEquals(first.code, auth.prompt(first.id, 42L))
            assertTrue(auth.confirm(first.id, 42L))
            assertFalse(auth.confirm(first.id, 42L))
            time += 3000
            assertEquals("expired", auth.exchange(first.id, "x".repeat(43)).status)
            val token = assertNotNull(auth.exchange(first.id, first.secret).token)
            assertEquals(42L, auth.authenticate(token))
            assertEquals("expired", auth.exchange(first.id, first.secret).status)
            assertNull(auth.authenticate("x".repeat(43)))
            // New service instance (server restart): session survives, pending links don't.
            val restarted = MobileAuth(42L) { time }
            assertEquals(42L, restarted.authenticate(token))
            val second = assertNotNull(restarted.start())
            assertTrue(restarted.confirm(second.id, 42L))
            val replacement = assertNotNull(restarted.exchange(second.id, second.secret).token)
            assertNull(restarted.authenticate(token))
            assertEquals(42L, restarted.authenticate(replacement))
            restarted.revoke(replacement)
            assertNull(restarted.authenticate(replacement))
            val third = assertNotNull(restarted.start())
            time += 300_001
            assertFalse(restarted.confirm(third.id, 42L))
            assertEquals("expired", restarted.exchange(third.id, third.secret).status)
            val fourth = assertNotNull(restarted.start())
            assertTrue(restarted.confirm(fourth.id, 42L))
            val deleted = assertNotNull(restarted.exchange(fourth.id, fourth.secret).token)
            users.delete(42L)
            users.touch(42L)
            assertNull(restarted.authenticate(deleted))
            val fifth = assertNotNull(restarted.start())
            assertTrue(restarted.confirm(fifth.id, 42L))
            val expiring = assertNotNull(restarted.exchange(fifth.id, fifth.secret).token)
            time += 30L * 24 * 3600 * 1000
            assertNull(restarted.authenticate(expiring))
        } finally {
            DatabaseManager.close()
            dir.toFile().deleteRecursively()
        }
        Unit
    }
}

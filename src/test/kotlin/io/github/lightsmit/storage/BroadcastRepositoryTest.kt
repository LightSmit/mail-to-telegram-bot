package io.github.lightsmit.storage

import io.github.lightsmit.service.BroadcastContent
import io.github.lightsmit.service.BroadcastDrafts
import io.github.lightsmit.service.BroadcastPost
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.nio.file.Path
import kotlin.io.path.createTempDirectory
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class BroadcastRepositoryTest {
    private lateinit var dir: Path
    private lateinit var repository: BroadcastRepository
    private val now = 1_800_000_000_000L
    private val content = StoredBroadcast("Test", JsonArray(listOf(buildJsonObject {
        put("type", "bold")
        put("offset", 0)
        put("length", 4)
    })), "News")

    @BeforeTest
    fun setup() {
        DatabaseManager.close()
        dir = createTempDirectory("broadcast-test-")
        DatabaseManager.init(dir.resolve("test.db"))
        repository = BroadcastRepository()
    }

    @AfterTest
    fun cleanup() {
        DatabaseManager.close()
        dir.toFile().deleteRecursively()
    }

    @Test
    fun `template retains entities and button after reopen`() = runBlocking {
        assertNotNull(repository.saveTemplate(1, "Template", content, null))
        assertEquals(1, repository.templates(1).size)
        val id = repository.templates(1).single().id
        DatabaseManager.close()
        DatabaseManager.init(dir.resolve("test.db"))
        repository = BroadcastRepository()
        assertEquals(content, repository.template(1, id))
        assertNotNull(repository.saveTemplate(1, "Updated", content.copy(text = "Test 2"), id))
        assertEquals("Updated", repository.templates(1).single().name)
    }

    @Test
    fun `templates and campaigns isolated by admin`() = runBlocking {
        assertNotNull(repository.saveTemplate(1, "Template", content, null))
        val id = repository.templates(1).single().id
        assertNull(repository.template(2, id))
        assertNull(repository.saveTemplate(2, "Override", content, id))
        assertFalse(repository.deleteTemplate(2, id))
        assertTrue(repository.deleteTemplate(1, id))
        assertTrue(repository.enqueue("first", 1, "all", content, now, now))
        assertFalse(repository.cancel(2, "first"))
        assertTrue(repository.history(2).isEmpty())
    }

    @Test
    fun `schedule waits and duplicate token rejected`() = runBlocking {
        assertTrue(repository.enqueue("preview", 1, "free:EN", content, now + 60_000, now))
        assertFalse(repository.enqueue("preview", 1, "all", content, now, now))
        assertNull(repository.claim(now))
        DatabaseManager.close()
        DatabaseManager.init(dir.resolve("test.db"))
        repository = BroadcastRepository()
        val claimed = assertNotNull(repository.claim(now + 60_000))
        assertEquals("free:EN", claimed.audience)
        assertEquals(content, claimed.content)
        assertNull(repository.claim(now + 60_001))
    }

    @Test
    fun `cancel works only before claim`() = runBlocking {
        repository.enqueue("cancel", 1, "all", content, now, now)
        assertTrue(repository.cancel(1, "cancel"))
        assertNull(repository.claim(now))
        assertEquals("cancelled", repository.history(1).single().status)
        repository.enqueue("running", 1, "all", content, now, now)
        assertNotNull(repository.claim(now))
        assertFalse(repository.cancel(1, "running"))
    }

    @Test
    fun `interrupted campaigns are never retried and counters survive`() = runBlocking {
        repository.enqueue("run", 1, "all", content, now, now)
        assertNotNull(repository.claim(now))
        repository.progress("run", 10, 4, 1, 2)
        DatabaseManager.close()
        DatabaseManager.init(dir.resolve("test.db"))
        repository = BroadcastRepository()
        repository.interrupted()
        assertNull(repository.claim(now))
        val row = repository.history(1).single()
        assertEquals("interrupted", row.status)
        assertEquals(listOf(10, 4, 1, 2), listOf(row.total, row.delivered, row.blocked, row.failed))
    }

    @Test
    fun `missed and completed campaigns are terminal`() = runBlocking {
        repository.enqueue("old", 1, "all", content, now - 3_600_001, now - 3_600_001)
        repository.enqueue("fresh", 1, "all", content, now, now)
        assertEquals("fresh", repository.claim(now)?.id)
        repository.progress("fresh", 3, 1, 1, 1, finished = true)
        assertNull(repository.claim(now))
        assertEquals(mapOf("old" to "missed", "fresh" to "completed"), repository.history(1).associate { it.id to it.status })
    }

    @Test
    fun `preview binds scheduled time and language and is single use`() {
        val drafts = BroadcastDrafts()
        val post = BroadcastPost(BroadcastContent("Test"), "free:RU", null, null, now)
        val token = drafts.tested(1, post)
        assertFalse(drafts.consume(1, post.copy(scheduledAt = now + 60_000), token))
        assertFalse(drafts.consume(1, post.copy(audience = "free:EN"), token))
        assertFalse(drafts.consume(2, post, token))
        assertTrue(drafts.consume(1, post, token))
        assertFalse(drafts.consume(1, post, token))
    }
}

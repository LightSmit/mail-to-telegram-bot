package io.github.lightsmit.service

import io.github.lightsmit.storage.BotUserRepository
import io.github.lightsmit.storage.DatabaseManager
import io.github.lightsmit.storage.SupportRoutes
import io.github.lightsmit.telegram.TelegramMessageUpdate
import kotlinx.coroutines.runBlocking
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

class SupportTicketServiceTest {
    private lateinit var dir: Path
    private lateinit var users: BotUserRepository
    private val sent = mutableListOf<Pair<Long, String>>()

    @BeforeTest
    fun setup() = runBlocking<Unit> {
        DatabaseManager.close()
        dir = createTempDirectory("support-tickets-")
        DatabaseManager.init(dir.resolve("test.db"))
        users = BotUserRepository()
        for (id in listOf(1L, 2L, 99L, 100L)) users.touch(id)
    }

    @AfterTest
    fun cleanup() {
        DatabaseManager.close()
        dir.toFile().deleteRecursively()
    }

    private suspend fun send(chat: Long, text: String): Long {
        sent.add(chat to text)
        return sent.size.toLong()
    }

    private fun service() = SupportTicketService(99L, setOf(99L, 100L), ::send)

    @Test
    fun persistentThreadAndOwnerIsolation() = runBlocking<Unit> {
        val id = assertNotNull(service().create(1, false, false, "Help")).id
        val reopened = service()
        assertNull(reopened.thread(2, false, id))
        assertNull(reopened.thread(2, true, id))
        assertNull(reopened.reply(2, true, id, "fake admin"))
        assertNull(reopened.reply(2, false, id, "fake user"))
        assertFalse(reopened.status(2, false, id, false))
        assertEquals(emptyList(), reopened.list(2, false, "all", "", 0))
        assertEquals(id, reopened.list(100, true, "open", "1", 0).single().id)
        assertEquals("Help", assertNotNull(reopened.thread(1, false, id)).messages.single().text)
    }

    @Test
    fun statusesAndClosure() = runBlocking<Unit> {
        val desk = service()
        val id = assertNotNull(desk.create(1, true, true, "Payment")).id
        assertEquals("waiting_admin", desk.thread(1, false, id)?.ticket?.status)
        assertNotNull(desk.reply(100, true, id, "Answer"))
        assertEquals("waiting_user", desk.thread(1, false, id)?.ticket?.status)
        assertNotNull(desk.reply(1, false, id, "Thanks"))
        assertTrue(desk.status(1, false, id, false))
        assertNull(desk.reply(99, true, id, "Closed"))
        assertFalse(desk.status(1, false, id, true))
        assertTrue(desk.status(100, true, id, true))
        assertEquals("waiting_admin", desk.thread(99, true, id)?.ticket?.status)
        assertEquals(3, desk.thread(99, true, id)?.messages?.size)
    }

    @Test
    fun adminStatusNotificationsUseTicketLanguageAndAvoidDuplicates() = runBlocking<Unit> {
        val desk = service()
        val ru = assertNotNull(desk.create(1, false, false, "Help")).id
        val en = assertNotNull(desk.create(2, false, true, "Help")).id
        sent.clear()
        assertFalse(desk.status(2, false, ru, false))
        assertFalse(desk.status(2, true, ru, false))
        assertTrue(desk.status(99, true, ru, false))
        assertTrue(desk.status(100, true, ru, false))
        assertTrue(desk.status(99, true, ru, true))
        assertFalse(desk.status(99, true, ru, true))
        assertTrue(desk.status(100, true, en, false))
        assertTrue(desk.status(100, true, en, true))
        assertEquals(listOf(
            1L to "Поддержка · #$ru\n\nВаше обращение закрыто. История переписки доступна в Mini App.",
            1L to "Поддержка · #$ru\n\nВаше обращение открыто повторно. Вы можете продолжить переписку в Mini App.",
            2L to "Support · #$en\n\nYour ticket has been closed. You can view the conversation in Mini App.",
            2L to "Support · #$en\n\nYour ticket has been reopened. You can continue in Mini App.",
        ), sent)
        assertEquals(1, desk.thread(1, false, ru)?.messages?.size)
        assertEquals(1, desk.thread(2, false, en)?.messages?.size)
    }

    @Test
    fun ownerClosureNotifiesOperatorOnlyOnce() = runBlocking<Unit> {
        val desk = service()
        val id = assertNotNull(desk.create(1, false, true, "Help")).id
        sent.clear()
        assertTrue(desk.status(1, false, id, false))
        assertTrue(desk.status(1, false, id, false))
        assertFalse(desk.status(1, false, id, true))
        assertEquals(listOf(99L to "Поддержка · #$id\n\nПользователь закрыл обращение. История доступна в Mini App."), sent)
    }

    @Test
    fun notificationFailureDoesNotUndoStatus() = runBlocking<Unit> {
        val desk = SupportTicketService(99, setOf(99)) { _, _ -> error("network") }
        val id = assertNotNull(desk.create(1, false, false, "Help")).id
        assertTrue(desk.status(99, true, id, false))
        assertEquals("closed", desk.thread(1, false, id)?.ticket?.status)
        assertTrue(desk.status(99, true, id, true))
        assertEquals("waiting_admin", desk.thread(1, false, id)?.ticket?.status)
    }

    @Test
    fun chatAndMiniAppShareTicket() = runBlocking<Unit> {
        val desk = service()
        val bot = SupportDesk(99, SupportRoutes(), ::send, { chat, text, _ -> send(chat, text) }, desk)
        fun msg(user: Long, text: String, reply: Long? = null) =
            TelegramMessageUpdate(10, user, "private", user, text, replyToId = reply)
        assertTrue(bot.handle(msg(1, "/support"), "/support", false))
        assertTrue(bot.handle(msg(1, "First", 1), null, false))
        val id = desk.list(1, false, "all", "", 0).single().id
        assertTrue(bot.handle(msg(99, "Chat answer", 2), null, false))
        assertEquals(listOf("First", "Chat answer"), desk.thread(1, false, id)?.messages?.map { it.text })
        assertNotNull(desk.reply(1, false, id, "App reply"))
        val route = SupportRoutes().find(99, 99, sent.size.toLong())
        assertEquals(id, route?.ticketId)
    }

    @Test
    fun failedDeliveryDoesNotLoseHistory() = runBlocking<Unit> {
        val desk = SupportTicketService(99, setOf(99)) { _, _ -> error("network") }
        val result = assertNotNull(desk.create(1, false, false, "Saved"))
        assertEquals("unknown", result.delivery)
        assertEquals("Saved", desk.thread(1, false, result.id)?.messages?.single()?.text)
        assertEquals("unknown", desk.thread(1, false, result.id)?.messages?.single()?.delivery)
    }

    @Test
    fun deleteUserRemovesTicketAndMessages() = runBlocking<Unit> {
        val desk = service()
        val id = assertNotNull(desk.create(1, false, false, "Private")).id
        users.delete(1)
        assertNull(desk.thread(99, true, id))
        assertEquals(emptyList(), desk.list(99, true, "all", "", 0))
    }

    @Test
    fun inputAndSharedRateLimit() = runBlocking<Unit> {
        val desk = service()
        assertNull(desk.create(1, false, false, " "))
        assertNull(desk.create(1, false, false, "x".repeat(3401)))
        assertNull(desk.create(99, false, false, "Self"))
        val id = assertNotNull(desk.create(1, false, false, "First")).id
        repeat(4) { assertNotNull(desk.reply(1, false, id, "More")) }
        assertNull(desk.create(1, false, false, "Limit"))
    }
}

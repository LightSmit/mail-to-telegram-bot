package io.github.lightsmit.service

import io.github.lightsmit.i18n.EnTexts
import io.github.lightsmit.i18n.RuTexts
import io.github.lightsmit.i18n.botCommands
import io.github.lightsmit.storage.BotUserRepository
import io.github.lightsmit.storage.DatabaseManager
import io.github.lightsmit.storage.SupportRoutes
import io.github.lightsmit.telegram.TelegramMessageUpdate
import io.github.lightsmit.telegram.customEmojiIds
import io.github.lightsmit.telegram.emojiReport
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import java.nio.file.Path
import kotlin.io.path.createTempDirectory
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SupportDeskTest {
    private lateinit var dir: Path
    private lateinit var users: BotUserRepository
    private var now = 1000L
    private val sent = mutableListOf<Pair<Long, String>>()

    @BeforeTest
    fun setup() = runBlocking<Unit> {
        DatabaseManager.close()
        dir = createTempDirectory("support-test-")
        DatabaseManager.init(dir.resolve("test.db"))
        users = BotUserRepository()
        for (id in listOf(1L, 2L, 99L)) users.touch(id)
    }

    @AfterTest
    fun cleanup() {
        DatabaseManager.close()
        dir.toFile().deleteRecursively()
    }

    private fun desk(admin: Long? = 99L) = SupportDesk(
        admin, SupportRoutes { now },
        send = { chat, text -> sent.add(chat to text); sent.size.toLong() },
        prompt = { chat, text, _ -> sent.add(chat to text); sent.size.toLong() },
    )

    private fun message(id: Long, text: String?, reply: Long? = null) =
        TelegramMessageUpdate(10, id, "private", id, text, replyToId = reply)

    @Test
    fun privateRoundTripSurvivesRestart() = runBlocking<Unit> {
        val bot = desk()
        assertTrue(bot.handle(message(1, "/start support"), "/start", false))
        assertFalse(bot.handle(message(1, "обычный текст"), null, false))
        assertFalse(bot.handle(message(2, "чужой диалог", 1), null, false))
        assertTrue(bot.handle(message(1, "Нет писем", 1), null, false))
        assertEquals(99L, sent[1].first)
        assertTrue(sent[1].second.contains("Нет писем"))
        assertFalse(desk(2).handle(message(99, "ответ", 2), null, false))
        val answer = message(99, "Проверьте фильтр", 2).copy(firstName = "SECRET", username = "hidden_name")
        assertTrue(desk().handle(answer, null, false))
        assertEquals(1L, sent[3].first)
        assertEquals("💬 Поддержка\n\nПроверьте фильтр\n\nЧтобы продолжить, ответьте на это сообщение.", sent[3].second)
        assertTrue(desk().handle(message(1, "Помогло", 4), null, false))
        assertEquals(99L, sent[5].first)
    }

    @Test
    fun paymentQuestionDoesNotExposeContact() = runBlocking<Unit> {
        val bot = desk()
        bot.handle(message(1, "/paysupport"), "/paysupport", true)
        assertTrue(sent[0].second.contains("payment date"))
        assertFalse(sent[0].second.contains("@"))
        bot.handle(message(1, "Pro", 1), null, true)
        assertTrue(sent[1].second.contains("Оплата"))
        bot.handle(message(99, "Done", 2), null, false)
        assertTrue(sent[3].second.startsWith("💬 Support\n\nDone"))
        assertTrue(botCommands(RuTexts, false).any { it.first == "support" })
        assertTrue(botCommands(EnTexts, true).any { it.first == "paysupport" })
    }

    @Test
    fun groupForwardsAndUnrelatedRepliesAreNotRelayed() = runBlocking<Unit> {
        val bot = desk()
        assertFalse(bot.handle(message(1, "/support").copy(chatType = "group"), "/support", false))
        assertFalse(bot.handle(message(1, "reply", 12), null, false))
        bot.handle(message(1, "/support"), "/support", false)
        bot.handle(message(1, "forward", 1).copy(forwarded = true), null, false)
        bot.handle(message(1, null, 1), null, false)
        bot.handle(message(1, "x".repeat(3401), 1), null, false)
        assertEquals(4, sent.size)
        assertTrue(sent.all { it.first == 1L })
    }

    @Test
    fun routesExpireAndUserDeletionCascades() = runBlocking<Unit> {
        val routes = SupportRoutes { now }
        val route = SupportRoutes.Route(1, false, false)
        routes.remember(99, 99, 7, route)
        assertEquals(route, routes.find(99, 99, 7))
        assertNull(routes.find(99, 1, 7))
        now += 604800000L
        assertNull(routes.find(99, 99, 7))
        routes.remember(99, 99, 8, route)
        users.delete(1)
        assertNull(routes.find(99, 99, 8))
    }

    @Test
    fun rateLimitAndMissingOperator() = runBlocking<Unit> {
        desk(null).handle(message(1, "/support"), "/support", false)
        assertTrue(sent.single().second.contains("недоступна"))
        val bot = desk()
        bot.handle(message(1, "/support"), "/support", false)
        repeat(6) { bot.handle(message(1, "question", 2), null, false) }
        assertEquals(5, sent.count { it.first == 99L })
        assertTrue(sent.last().second.contains("Слишком много"))
    }

    @Test
    fun customEmojiUseUtf16AndStringIds() {
        val text = "/emoji\n01 📦\n02 ⭐\n03 🎁"
        val entities = Json.parseToJsonElement(
            """[{"type":"bot_command","offset":0,"length":6},
                {"type":"custom_emoji","offset":10,"length":2,"custom_emoji_id":"1234567890123456789"},
                {"type":"custom_emoji","offset":16,"length":1,"custom_emoji_id":"9876543210987654321"}]""",
        ).jsonArray
        val ids = customEmojiIds(text, entities)
        assertEquals("01 = 1234567890123456789\n02 = 9876543210987654321\n03 = нужен один кастомный эмодзи", emojiReport(text, ids))
        assertTrue(emojiReport("/emoji\n01 a\n1 b", emptyMap()).contains("Повторяется"))
    }
}

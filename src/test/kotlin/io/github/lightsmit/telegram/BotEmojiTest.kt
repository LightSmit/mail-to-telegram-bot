package io.github.lightsmit.telegram

import io.github.lightsmit.i18n.RuTexts
import io.github.lightsmit.service.mailCard
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import kotlin.test.*

class BotEmojiTest {
    @Test fun previewMatchesNumberedTemplate() {
        val template = emojiReport("/emoji", emptyMap())
        val icons = BotEmoji.icons
        assertEquals(28, icons.size)
        assertEquals(27, icons.map { it.id }.distinct().size)
        assertEquals(28, icons.map { it.number }.distinct().size)
        for (icon in icons) {
            assertTrue(template.lines().contains("${icon.number} ${icon.glyph}"))
            assertTrue(icon.id.matches(Regex("[0-9]{19}")))
        }
        val text = BotEmoji.preview
        val spans = BotEmoji.decorate(text, null, true)
        assertEquals(icons.map { it.id }, customEmojiIds(text, spans).values.toList())
        assertTrue(BotEmoji.decorate(template, null, false).isEmpty())
    }

    @Test fun menuUsesUtf16AndKeepsPricesAndUnmappedGlyphs() {
        val text = "👋 Hello 🙂\n   🇷🇺 Русский\n⭐ Pro 100⭐\n📬 Inbox\n🟢 OK\n↩ Reply"
        val spans = BotEmoji.decorate(text, null, true)
        assertEquals(listOf("👋", "🙂", "🇷🇺", "⭐", "↩"), spans.map {
            val obj = it.jsonObject
            val start = obj.getValue("offset").jsonPrimitive.int
            text.substring(start, start + obj.getValue("length").jsonPrimitive.int)
        })
        assertEquals("5467784510756104319", customEmojiIds(text, spans)[text.indexOf("🇷🇺")])
    }

    @Test fun onlyGeneratedPartsOfCardAreDecorated() {
        val card = mailCard(RuTexts, "📎 box", "to@example.org", "✉️ sender", "⭐ subj", "12:30", 2, true, "12345")
        val full = card.copy(text = card.text + "\n📎 body\n⭐ footer")
        val ids = customEmojiIds(full.text, full.telegramEntities)
        assertEquals(listOf(0, card.text.lastIndexOf("📎"), card.text.indexOf("🔑")), ids.keys.toList())
        assertEquals("5274026806477857971", ids[0])
        assertEquals(card.entities, BotEmoji.plain(full.telegramEntities))
        assertTrue(full.text.contains("12345"))
        assertSame(full.telegramEntities, BotEmoji.decorate(full.text, full.telegramEntities, true))
        val pending = mailCard(RuTexts, "A", "B", "C", "D", "E", null)
        assertEquals(2, customEmojiIds(pending.text, pending.telegramEntities).size)
    }

    @Test fun supportBodyAndExplicitPlainTextAreUntouched() {
        val text = "💬 Support\n\n⭐ Hello\n✅ yes"
        assertEquals(listOf(0), customEmojiIds(text, BotEmoji.decorate(text, null, false)).keys.toList())
        assertTrue(BotEmoji.decorate("⭐ body", JsonArray(emptyList()), false).isEmpty())
        assertTrue(BotEmoji.decorate("🌐text", null, false).isEmpty())
    }

    @Test fun buttonKeepsOriginalFallbackAndPrice() {
        assertEquals("Pro · 100⭐", BotEmoji.button("⭐ Pro · 100⭐", true).first)
        assertEquals("5309948388228243218", BotEmoji.button("↩ Ответить", true).second)
        assertEquals("↩ Ответить", BotEmoji.button("↩ Ответить", false).first)
        assertNull(BotEmoji.button("📬 Mail", true).second)
        assertNull(BotEmoji.button("📎", true).second)
    }

    @Test fun retriesOnceOnlyAfterRejection() = runBlocking {
        val attempts = mutableListOf<Boolean>()
        val result = BotEmoji.withFallback(true) { custom ->
            attempts.add(custom)
            if (custom) throw TelegramApiException("CUSTOM_EMOJI_INVALID", errorCode = 400)
            42
        }
        assertEquals(42, result)
        assertEquals(listOf(true, false), attempts)
        for (failure in listOf(
            TelegramApiException("chat not found", errorCode = 400),
            TelegramApiException("emoji", retryAfterSeconds = 1, errorCode = 429),
            TelegramApiException("emoji", errorCode = 500),
            TelegramTransportException("sendMessage", "timeout", true),
            kotlinx.coroutines.CancellationException("cancelled"),
        )) {
            attempts.clear()
            val error = runCatching {
                BotEmoji.withFallback<Unit>(true) { attempts.add(it); throw failure }
            }.exceptionOrNull()
            assertSame(failure, error)
            assertEquals(listOf(true), attempts)
        }
    }
}

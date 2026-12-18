package io.github.lightsmit.service

import io.github.lightsmit.i18n.EnTexts
import io.github.lightsmit.i18n.RuTexts
import io.github.lightsmit.i18n.Texts
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class MailCardTest {
    private fun card(
        title: String = "Встреча",
        files: Int? = 0,
        vip: Boolean = false,
        code: String? = null,
        t: Texts = RuTexts,
        mailbox: String = "Работа",
    ) = mailCard(t, mailbox, "me@example.org", "Alex <alex@example.org>", title, "18.12.2026, 14:30", files, vip, code)

    @Test fun formattingUsesUtf16WithoutHtmlParsing() {
        val subject = "📦 A & B <b>текст</b>"
        val card = card(subject, vip = true)
        assertTrue(card.text.startsWith("⭐"))
        val spans = card.entities.associate {
            val obj = it.jsonObject
            val start = obj.getValue("offset").jsonPrimitive.int
            val end = start + obj.getValue("length").jsonPrimitive.int
            obj.getValue("type").jsonPrimitive.content to card.text.substring(start, end)
        }
        assertEquals(mapOf("bold" to subject, "italic" to "18.12.2026, 14:30"), spans)
    }

    @Test fun attachmentAndCodeStates() {
        assertTrue(card(files = null).text.contains(RuTexts.attachmentsChecking))
        assertFalse(card().text.contains("📎"))
        assertTrue(card(files = 2).text.contains("2 файла"))
        assertTrue(card(code = "123456").text.contains(RuTexts.billing.otpLine("123456")))
    }

    @Test fun englishAndDuplicateAddress() {
        val text = card(" ", 1, t = EnTexts, mailbox = "me@example.org").text
        assertTrue(text.contains(EnTexts.noSubject))
        assertTrue(text.contains("1 file"))
        assertTrue(text.contains("Alex <alex@example.org>"))
        assertEquals(text.indexOf("me@example.org"), text.lastIndexOf("me@example.org"))
        assertTrue(text.contains("me@example.org"))
    }

    @Test fun boundedHeadersAndLineBreaks() {
        val subject = "a".repeat(699) + "📬".repeat(3000)
        val text = card(subject).text
        assertTrue(text.length < 4096)
        assertTrue(text.contains("a…"))
        assertTrue(card("A\r\nB").text.contains("A B"))
    }
}

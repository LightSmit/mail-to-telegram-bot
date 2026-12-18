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
        sender: String = "Alex <alex@example.org>",
    ) = mailCard(t, mailbox, "me@example.org", sender, title, "18.12.2026, 14:30", files, vip, code)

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
        assertTrue(text.startsWith("✉️  Alex\n"))
        assertTrue(text.contains("1 file"))
        assertTrue(text.contains("From  alex@example.org"))
        assertEquals(text.indexOf("me@example.org"), text.lastIndexOf("me@example.org"))
        assertTrue(text.contains("me@example.org"))
    }

    @Test fun quotedSenderKeepsVisibleAddress() {
        val sender = "\"Анна\" <anna@example.org>"
        assertTrue(card(sender = sender).text.contains("От  Анна  ·  anna@example.org"))
        val text = card(RuTexts.noSubject, sender = sender).text
        assertTrue(text.startsWith("✉️  Анна\n"))
        assertTrue(text.contains("От  anna@example.org"))
    }

    @Test fun plainAndMultipleAddressesArePreserved() {
        val multiple = "Alex <a@example.org>, Joe <j@example.org>"
        assertTrue(card(sender = multiple).text.contains(multiple))
        val plain = card("", sender = "a@example.org").text
        assertTrue(plain.contains(RuTexts.noSubject))
        assertTrue(plain.contains("a@example.org"))
        val ambiguous = "support@example.org <other@example.org>"
        assertTrue(card(sender = ambiguous).text.contains(ambiguous))
    }

    @Test fun boundedHeadersAndLineBreaks() {
        val subject = "a".repeat(699) + "📬".repeat(3000)
        val text = card(subject).text
        assertTrue(text.length < 4096)
        assertTrue(text.contains("a…"))
        assertTrue(card("A\r\nB").text.contains("A B"))
    }
}

package io.github.lightsmit.service

import io.github.lightsmit.i18n.Lang
import io.github.lightsmit.mail.EmailContentExtractor
import io.github.lightsmit.mail.MailChecks
import io.github.lightsmit.mail.MailRisk
import io.github.lightsmit.storage.DatabaseManager
import io.github.lightsmit.storage.MailNotificationOutboxRepository
import io.github.lightsmit.storage.MailOutboxEmailMetadata
import io.github.lightsmit.storage.UserSettingsRepository
import jakarta.mail.Session
import jakarta.mail.internet.MimeMessage
import kotlinx.coroutines.runBlocking
import org.jsoup.Jsoup
import java.nio.file.Files
import java.util.Properties
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.test.assertNotNull

class MailSafetyTest {
    private fun render(mode: CardPrivacy, name: String = "Анна <a@example.org>", lang: Lang = Lang.RU) =
        mailCard(
            t = lang.texts, mailbox = "Работа", recipient = "b@example.org", sender = name,
            subject = "Секрет", date = "11:20", files = 8, vip = true, code = "456789",
            privacy = mode, risks = setOf(MailRisk.TARGET),
        ).text

    @Test fun privateCardHidesContentEvenWithRiskAndVip() {
        val text = render(CardPrivacy.PRIVATE)
        assertTrue("фишинг" in text && "11:20" in text)
        for (value in listOf("Работа", "Секрет", "456789", "@", "Анна", "📎", "домен", "⭐")) assertFalse(value in text)
        assertTrue("Possible phishing" in render(CardPrivacy.PRIVATE, lang = Lang.EN))
    }

    @Test fun compactCardDoesNotFallBackToEmailOrCode() {
        val text = render(CardPrivacy.COMPACT)
        assertTrue("Анна" in text && "Работа" in text)
        assertFalse("@" in text || "456789" in text || "Секрет" in text || "📎" in text)
        assertFalse("@" in render(CardPrivacy.COMPACT, "me@example.org"))
        assertFalse("987654" in render(CardPrivacy.COMPACT, "Код 987654 <test@example.org>"))
    }

    @Test fun fullCardRetainsDetailsAndRiskReason() {
        val text = render(CardPrivacy.FULL)
        assertTrue("Анна" in text && "b@example.org" in text && "Секрет" in text)
        assertTrue("456789" in text && "домен" in text)
    }

    @Test fun exactBrandAndDomainBoundaries() {
        assertTrue(MailChecks.sender("Apple <a@news.apple.com>").isEmpty())
        assertTrue(MailRisk.BRAND in MailChecks.sender("Apple <a@apple.com.example.org>"))
        assertTrue(MailRisk.SENDER in MailChecks.sender("help@example.org <a@example.net>"))
        assertTrue(MailChecks.sender("Appleton <a@example.com>").isEmpty())
    }

    @Test fun mixedLettersInOneLabelOnly() {
        assertTrue(MailRisk.DOMAIN in MailChecks.sender("x@pаypal.example"))
        assertTrue(MailChecks.sender("x@пример.рф").isEmpty())
        assertTrue(MailChecks.sender("x@shop.рф").isEmpty())
    }

    @Test fun textAndHtmlLinkChecks() {
        val check = MailChecks.Links()
        check.html(Jsoup.parse("""<a href="https://login.example.org">example.org</a>"""))
        assertTrue(check.risks.isEmpty())
        check.plain("https://192.0.2.1/login https://example.org@other.example/start")
        assertTrue(MailRisk.USERINFO in check.risks && MailRisk.NUMERIC in check.risks)
        check.html(Jsoup.parse("""<a href="https://other.example/">https://example.org</a>"""))
        assertTrue(MailRisk.TARGET in check.risks)
    }

    @Test fun multipartHtmlIsCheckedEvenWhenPlainTextWins() {
        val temp = Files.createTempDirectory("mail-mime")
        try {
            val raw = listOf(
                "MIME-Version: 1.0", "Content-Type: multipart/alternative; boundary=part42", "",
                "--part42", "Content-Type: text/plain", "", "Hello",
                "--part42", "Content-Type: text/html", "",
                """<a href="https://elsewhere.example/">example.org</a>""", "--part42--", "",
            ).joinToString("\r\n")
            val message = MimeMessage(Session.getInstance(Properties()), raw.byteInputStream())
            val data = EmailContentExtractor.extract(message, temp, 4096L, false)
            assertEquals("Hello", data.body?.trim())
            assertTrue(MailRisk.TARGET in data.risks)
        } finally {
            temp.toFile().deleteRecursively()
        }
    }

    @Test fun legacySettingsAndDelayedCard() {
        val temp = Files.createTempDirectory("card-privacy")
        try {
            DatabaseManager.init(temp.resolve("test.sqlite"))
            DatabaseManager.dataSource.connection.use { db ->
                db.createStatement().use { sql ->
                    sql.executeUpdate("CREATE TABLE user_settings(user_id INTEGER PRIMARY KEY, timezone TEXT, quiet_enabled INTEGER, quiet_start_minutes INTEGER, quiet_end_minutes INTEGER, digest_hours INTEGER, updated_at INTEGER)")
                    sql.executeUpdate("INSERT INTO user_settings VALUES(7,'Europe/Moscow',1,1380,480,3,0)")
                }
            }
            runBlocking {
                val users = UserSettingsRepository()
                val original = users.get(7)
                assertEquals(CardPrivacy.FULL, original.cardPrivacy)
                users.save(7, original.copy(cardPrivacy = CardPrivacy.PRIVATE))
                assertEquals(original.copy(cardPrivacy = CardPrivacy.PRIVATE), UserSettingsRepository().get(7))
                val queue = MailNotificationOutboxRepository()
                queue.enqueue("7:inbox", "abc", 1, 42, MailOutboxEmailMetadata("Anna", "Hi", null, null))
                val initial = assertNotNull(queue.find("7:inbox", 1, 42))
                assertEquals(CardPrivacy.PRIVATE, queue.protectCard(initial, users.get(7).cardPrivacy))
                users.save(7, original)
                val sent = assertNotNull(queue.find("7:inbox", 1, 42))
                assertEquals(CardPrivacy.PRIVATE, queue.protectCard(sent, users.get(7).cardPrivacy))
            }
        } finally {
            DatabaseManager.close()
            temp.toFile().deleteRecursively()
        }
    }
}

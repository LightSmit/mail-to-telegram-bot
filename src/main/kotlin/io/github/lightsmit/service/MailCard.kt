package io.github.lightsmit.service

import io.github.lightsmit.telegram.BotEmoji
import io.github.lightsmit.i18n.Texts
import io.github.lightsmit.i18n.Lang
import io.github.lightsmit.mail.MailRisk
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

internal data class MailCard(
    val text: String,
    val entities: JsonArray,
    val telegramEntities: JsonArray = entities,
)

// Keep header values on one line. Telegram offsets and Kotlin String indices both use UTF-16.
private val spacing = Regex("""[\p{Z}\s\p{Cc}\u202A-\u202E\u2066-\u2069]+""")
private fun String.header(limit: Int): String {
    val value = replace(spacing, " ").trim()
    if (value.length <= limit) return value
    val end = if (value[limit - 1].isHighSurrogate()) limit - 1 else limit
    return value.substring(0, end).trimEnd() + "…"
}

private val namedAddress = Regex("""([^<>@]+)<([^<>\s@,;]+@[^<>\s@,;]+)>""")

private fun splitSender(sender: String): Pair<String, String>? {
    val match = namedAddress.matchEntire(sender) ?: return null
    val name = match.groupValues[1].trim().removeSurrounding("\"")
    if (name.isBlank() || '"' in name) return null
    return name to match.groupValues[2]
}

private val simpleLabel = Regex("""[\p{L}\p{M}][\p{L}\p{M} '’&-]{0,47}""")

internal fun mailCard(
    t: Texts,
    mailbox: String,
    recipient: String,
    sender: String,
    subject: String,
    date: String,
    files: Int?,
    vip: Boolean = false,
    code: String? = null,
    privacy: CardPrivacy = CardPrivacy.FULL,
    risks: Set<MailRisk> = emptySet(),
): MailCard {
    val text = StringBuilder()
    val icons = mutableListOf<Int>()
    val entities = buildJsonArray {
        fun styled(type: String, value: String) {
            val offset = text.length
            text.append(value)
            add(buildJsonObject {
                put("type", type)
                put("offset", offset)
                put("length", value.length)
            })
        }
        val ru = t === Lang.RU.texts
        if (risks.isNotEmpty()) {
            icons.add(text.length)
            text.append("⚠️  ")
            styled("bold", if (ru) "Возможен фишинг" else "Possible phishing")
            if (privacy == CardPrivacy.FULL) {
                val reason = when (risks.first()) {
                    MailRisk.BRAND -> if (ru) "Необычный домен для указанного сервиса" else "Unusual sender domain for this service"
                    MailRisk.SENDER -> if (ru) "Домен в имени отличается от адреса отправителя" else "Sender name and address show different domains"
                    MailRisk.DOMAIN -> if (ru) "В домене смешаны кириллица и латиница" else "A domain mixes Cyrillic and Latin letters"
                    MailRisk.TARGET -> if (ru) "Ссылка ведёт на другой домен" else "Link label and destination differ"
                    MailRisk.USERINFO -> if (ru) "В адресе ссылки есть данные перед знаком @" else "A link contains user information before @"
                    MailRisk.NUMERIC -> if (ru) "Ссылка ведёт на числовой IP-адрес" else "A link points to a numeric IP address"
                }
                text.append('\n').append(reason)
            }
            text.append("\n\n")
        }
        icons.add(text.length)
        if (privacy != CardPrivacy.FULL) {
            text.append(if (privacy == CardPrivacy.PRIVATE) "🔐  " else "✉️  ")
            styled("bold", if (ru) "Новое письмо" else "New email")
            text.append('\n')
            if (privacy == CardPrivacy.COMPACT) {
                splitSender(sender.header(800))?.first?.takeIf(simpleLabel::matches)?.let {
                    text.append(t.labelFrom).append("  ").appendLine(it)
                }
                mailbox.trim().takeIf(simpleLabel::matches)?.let {
                    text.append(if (ru) "Ящик  " else "Mailbox  ").appendLine(it)
                }
            }
            text.appendLine(if (ru) "Откройте письмо в мини-приложении." else "Open the email in the Mini App.")
            styled("italic", date)
            return@buildJsonArray
        }
        val rawSender = sender.header(800).ifBlank { t.unknownSender }
        val contact = splitSender(rawSender)
        val title = subject.header(700).ifBlank { t.noSubject }
        val nameAsTitle = contact?.first?.takeIf { title == t.noSubject }
        val from = when {
            contact == null -> rawSender
            nameAsTitle != null -> contact.second
            else -> "${contact.first}  ·  ${contact.second}"
        }
        text.append(if (vip) "⭐  " else "✉️  ")
        styled("bold", nameAsTitle ?: title)
        text.append("\n\n")
        text.append(t.labelFrom).append("  ").appendLine(from)
        val name = mailbox.header(160)
        val address = recipient.header(400)
        text.append(t.labelTo).append("  ")
        if (name.isNotEmpty() && !name.equals(address, ignoreCase = true)) {
            text.append(name).append("  ·  ")
        }
        text.appendLine(address)
        text.appendLine()
        styled("italic", date)
        if (files == null || files > 0) icons.add(text.length + "  ·  ".length)
        when {
            files == null -> text.append("  ·  ").append(t.labelAttachments).append(" ").append(t.attachmentsChecking)
            files > 0 -> text.append("  ·  📎 ").append(t.attachmentCount(files))
        }
        code?.let {
            text.append("\n\n")
            icons.add(text.length)
            text.append(t.billing.otpLine(it))
        }
    }
    val body = text.toString()
    return MailCard(body, entities, BotEmoji.atOffsets(body, icons, entities))
}

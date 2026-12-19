package io.github.lightsmit.service

import io.github.lightsmit.telegram.BotEmoji
import io.github.lightsmit.i18n.Texts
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
): MailCard {
    val text = StringBuilder()
    val icons = mutableListOf(0)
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

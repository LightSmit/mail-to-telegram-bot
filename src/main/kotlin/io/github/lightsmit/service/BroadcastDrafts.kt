package io.github.lightsmit.service

import io.github.lightsmit.telegram.TelegramClient
import io.github.lightsmit.telegram.TelegramInlineButton
import kotlinx.serialization.json.*
import java.net.URI
import java.time.Instant
import java.util.UUID

internal const val NEWS_CHANNEL_URL = "https://t.me/MailToTG"

// В черновик попадают только текст и оформление. Данные автора и пересылки не сохраняются.
internal data class BroadcastContent(val text: String, val entities: JsonArray = JsonArray(emptyList())) {
    companion object {
        private val styles = setOf("bold", "italic", "underline", "strikethrough", "spoiler", "code", "pre",
            "blockquote", "expandable_blockquote", "text_link", "custom_emoji")

        fun fromReply(source: JsonObject?, adminId: Long): BroadcastContent? {
            val reply = source ?: return null
            val author = reply["from"] as? JsonObject ?: return null
            if ((author["id"] as? JsonPrimitive)?.longOrNull != adminId) return null
            if (author["is_bot"] == JsonPrimitive(true) || "via_bot" in reply) return null
            val text = (reply["text"] as? JsonPrimitive)?.contentOrNull ?: return null
            if (text.isBlank() || text.length > 4000) return null
            val spans = mutableListOf<JsonElement>()
            for (entity in (reply["entities"] as? JsonArray).orEmpty()) {
                val fields = entity as? JsonObject ?: return null
                fun field(key: String) = fields[key] as? JsonPrimitive
                val type = field("type")?.contentOrNull ?: return null
                if (type == "text_mention") return null
                if (type !in styles) continue // Telegram сам распознаёт обычные URL и команды
                val offset = field("offset")?.intOrNull ?: return null
                val length = field("length")?.intOrNull ?: return null
                if (offset !in text.indices || length !in 1..(text.length - offset)) return null
                if (text[offset].isLowSurrogate() || text[offset + length - 1].isHighSurrogate()) return null
                val extra = when (type) {
                    "custom_emoji" -> {
                        val id = field("custom_emoji_id")?.contentOrNull ?: return null
                        if (!id.matches(Regex("[0-9]{1,32}"))) return null
                        "custom_emoji_id" to id
                    }
                    "text_link" -> {
                        val url = field("url")?.contentOrNull ?: return null
                        val uri = runCatching { URI(url) }.getOrNull() ?: return null
                        if (uri.scheme?.lowercase() !in setOf("http", "https") || uri.host.isNullOrBlank() ||
                            uri.rawUserInfo != null) return null
                        "url" to url
                    }
                    "pre" -> field("language")?.contentOrNull?.let { "language" to it }
                    else -> null
                }
                spans.add(buildJsonObject {
                    put("type", type)
                    put("offset", offset)
                    put("length", length)
                    extra?.let { put(it.first, it.second) }
                })
            }
            return BroadcastContent(text, JsonArray(spans))
        }
    }
}

internal data class BroadcastPost(
    val content: BroadcastContent,
    val audience: String,
    val button: String?,
    val draftId: String?,
    val scheduledAt: Long? = null,
) {
    val buttons: List<TelegramInlineButton> = if (button == null) emptyList() else
        listOf(TelegramInlineButton(text = button, url = NEWS_CHANNEL_URL))

    suspend fun deliver(client: TelegramClient, chatId: Long): Long =
        client.sendBroadcast(chatId, content.text, content.entities, buttons)
}

internal class BroadcastDrafts(private val now: () -> Instant = { Instant.now() }) {
    data class Draft(val id: String, val content: BroadcastContent, val until: Instant)
    data class Preview(val token: String, val post: BroadcastPost, val until: Instant)
    private val drafts = mutableMapOf<Long, Draft>()
    private val previews = mutableMapOf<Long, Preview>()

    @Synchronized fun clear(admin: Long) {
        drafts.remove(admin)
        previews.remove(admin)
    }

    @Synchronized fun save(admin: Long, content: BroadcastContent): Draft {
        clear(admin)
        val draft = Draft(UUID.randomUUID().toString(), content, now().plusSeconds(86400))
        drafts[admin] = draft
        return draft
    }

    @Synchronized fun current(admin: Long): Draft? {
        val time = now()
        previews.entries.removeIf { !it.value.until.isAfter(time) }
        drafts.entries.removeIf { !it.value.until.isAfter(time) }
        return drafts[admin]
    }

    @Synchronized fun lastPreview(admin: Long): Preview? {
        val draft = current(admin)
        return previews[admin]?.takeIf {
            it.post.draftId == null || it.post.draftId == draft?.id
        }
    }

    @Synchronized fun tested(admin: Long, post: BroadcastPost): String {
        val token = UUID.randomUUID().toString()
        previews[admin] = Preview(token, post, now().plusSeconds(3600))
        return token
    }

    // Чужой, устаревший или повторно отправленный запрос не запускает рассылку.
    @Synchronized fun consume(admin: Long, post: BroadcastPost, token: String?): Boolean {
        val draft = current(admin)
        val preview = previews[admin] ?: return false
        if (token != preview.token || post != preview.post) return false
        if (post.draftId != null && (draft == null || draft.id != post.draftId || draft.content != post.content)) return false
        previews.remove(admin)
        return true
    }
}

internal val broadcastDrafts = BroadcastDrafts()

package io.github.lightsmit.telegram

import kotlinx.serialization.json.*

internal object BotEmoji {
    data class Icon(val number: String, val glyph: String, val id: String)

    // Номера соответствуют шаблону /emoji. Идентификаторы Telegram передаются строкой.
    val icons = listOf(
        Icon("01", "✉️", "5310050397996491916"),
        Icon("03", "⭐", "5274026806477857971"),
        Icon("04", "📄", "5258477770735885832"),
        Icon("05", "📎", "5305265301917549162"),
        Icon("06", "↩️", "5309948388228243218"),
        Icon("08", "🔑", "5309781232396058273"),
        Icon("10", "✅", "5260463209562776385"),
        Icon("11", "👋", "5440431182602842059"),
        Icon("12", "🙂", "5911444565029556199"),
        Icon("13", "📖", "5258328383183396223"),
        Icon("14", "💬", "5310296851809870706"),
        Icon("15", "🌐", "5188381825701021648"),
        Icon("16", "🇷🇺", "5467784510756104319"),
        Icon("17", "🇬🇧", "5465424954507930083"),
        Icon("18", "🔐", "5258476306152038031"),
        Icon("19", "⚠️", "5420323339723881652"),
        Icon("20", "⏳", "5469759706086004414"),
        Icon("25", "🔒", "5258476306152038031"),
        Icon("26", "👥", "5258513401784573443"),
        Icon("27", "🗑", "5258130763148172425"),
        Icon("29", "🆓", "5429322850987164557"),
        Icon("30", "💼", "5258260149037965799"),
        Icon("31", "🎉", "5208541126583136130"),
        Icon("33", "☝️", "5339131110456594312"),
        Icon("34", "📣", "5260268501515377807"),
        Icon("35", "📊", "5231200819986047254"),
        Icon("38", "📨", "5323371282014702957"),
        Icon("39", "🕒", "5215484787325676090"),
    )

    val preview = icons.joinToString("\n") { "${it.glyph}  ${it.number}" }

    private fun match(text: String, start: Int): Pair<Icon, Int>? {
        val icon = icons.firstOrNull { text.startsWith(it.glyph.removeSuffix("\uFE0F"), start) } ?: return null
        var end = start + icon.glyph.removeSuffix("\uFE0F").length
        if (text.getOrNull(end) == '\uFE0F') end++
        if (end < text.length && !text[end].isWhitespace()) return null
        return icon to end
    }

    fun button(text: String, custom: Boolean): Pair<String, String?> {
        if (!custom) return text to null
        val (icon, end) = match(text, 0) ?: return text to null
        val label = text.substring(end).trimStart()
        return if (label.isEmpty()) text to null else label to icon.id
    }

    // Kotlin и Telegram считают смещения в UTF-16. Текст письма остаётся исходным.
    fun atOffsets(text: String, offsets: Collection<Int>, existing: JsonArray): JsonArray {
        val added = offsets.distinct().mapNotNull { start ->
            val (icon, end) = match(text, start) ?: return@mapNotNull null
            buildJsonObject {
                put("type", "custom_emoji")
                put("offset", start)
                put("length", end - start)
                put("custom_emoji_id", icon.id)
            }
        }
        if (added.isEmpty()) return existing
        return JsonArray((existing + added).sortedBy { it.jsonObject.getValue("offset").jsonPrimitive.int })
    }

    fun decorate(text: String, entities: JsonArray?, menu: Boolean): JsonArray {
        if (entities != null) return entities
        val offsets = mutableListOf(0)
        if (menu) {
            for (i in text.indices) {
                if (text[i] != '\n') continue
                var start = i + 1
                while (text.getOrNull(start) == ' ') start++
                if (start < text.length) offsets.add(start)
            }
            val first = text.substringBefore('\n')
            if (first.endsWith(" 🙂")) offsets.add(first.length - "🙂".length)
        }
        return atOffsets(text, offsets, JsonArray(emptyList()))
    }

    fun plain(entities: JsonArray) = JsonArray(entities.filterNot {
        it.jsonObject["type"]?.jsonPrimitive?.content == "custom_emoji"
    })

    // Повторяем только при явном отказе API. Ответ мог потеряться после успешной доставки.
    suspend fun <T> withFallback(custom: Boolean, send: suspend (Boolean) -> T): T {
        if (!custom) return send(false)
        return try {
            send(true)
        } catch (e: TelegramApiException) {
            val reason = e.description.lowercase()
            val rejected = e.errorCode in listOf(400, 403) &&
                listOf("emoji", "premium", "document_invalid", "document invalid", "entity", "entities",
                    "button_icon", "button icon", "custom_emoji_id").any { reason.contains(it) }
            if (!rejected || e.retryAfterSeconds != null || e.migrateToChatId != null) throw e
            send(false)
        }
    }
}

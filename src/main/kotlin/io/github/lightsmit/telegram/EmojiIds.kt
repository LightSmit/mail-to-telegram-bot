package io.github.lightsmit.telegram

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull

internal fun customEmojiIds(text: String, entities: JsonArray?): Map<Int, String> = buildMap {
    for (entity in entities.orEmpty()) {
        val fields = entity as? JsonObject ?: continue
        if ((fields["type"] as? JsonPrimitive)?.contentOrNull != "custom_emoji") continue
        val id = (fields["custom_emoji_id"] as? JsonPrimitive)?.contentOrNull ?: continue
        val offset = (fields["offset"] as? JsonPrimitive)?.intOrNull ?: continue
        val length = (fields["length"] as? JsonPrimitive)?.intOrNull ?: continue
        if (offset in text.indices && length in 1..(text.length - offset) &&
            id.length in 1..32 && id.all { it in '0'..'9' }
        ) put(offset, id)
    }
}

// Telegram считает позиции в единицах UTF-16. ID оставляем строкой, в том числе при копировании.
internal fun emojiReport(text: String, ids: Map<Int, String>): String {
    val hint = "Скопируйте нужные строки, замените значки кастомными эмодзи и отправьте с /emoji одним сообщением. " +
        "До 45 строк. Для одного номера нужен один кастомный эмодзи.\n\n/emoji\n" +
        "01 ✉️\n02 📬\n03 ⭐\n04 📄\n05 📎\n06 ↩️\n07 📝\n" +
        "08 🔑\n09 📋\n10 ✅\n11 👋\n12 🙂\n13 📖\n14 💬\n" +
        "15 🌐\n16 🇷🇺\n17 🇬🇧\n18 🔐\n19 ⚠️\n20 ⏳\n21 🟢\n" +
        "22 🟡\n23 🔴\n24 ⏸\n25 🔒\n26 👥\n27 🗑\n28 🎁\n" +
        "29 🆓\n30 💼\n31 🎉\n32 📤\n33 ☝️\n34 📣\n35 📊\n" +
        "36 🧩\n37 🗄\n38 📨\n39 🕒\n40 ✓\n41 ←"
    val result = mutableListOf<String>()
    val seen = mutableSetOf<String>()
    var start = 0
    for ((lineNumber, raw) in text.split('\n').withIndex()) {
        val end = start + raw.length
        val row = if (lineNumber == 0) raw.dropWhile { !it.isWhitespace() }.trim() else raw.trim()
        if (row.isNotEmpty()) {
            if (result.size >= 45) return hint
            val key = row.takeWhile { it in '0'..'9' }
            if (key.length !in 1..3 || row.getOrNull(key.length)?.isWhitespace() != true) return hint
            val code = key.toInt().toString().padStart(2, '0')
            if (!seen.add(code)) return "Повторяется номер $code. Для каждой замены нужен отдельный номер."
            val id = ids.filterKeys { it in start until end }.values.singleOrNull()
            result.add("$code = " + (id ?: "нужен один кастомный эмодзи"))
        }
        start = end + 1
    }
    return if (result.isEmpty()) hint else result.joinToString("\n")
}

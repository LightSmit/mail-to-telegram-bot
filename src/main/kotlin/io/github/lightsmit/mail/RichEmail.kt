package io.github.lightsmit.mail

import org.jsoup.Jsoup
import org.jsoup.safety.Safelist
import java.util.Base64

internal data class RichEmailImage(val id: String, val type: String, val bytes: ByteArray)
internal data class RichEmail(val html: String, val images: List<RichEmailImage>)

internal object RichEmailFormatter {
    fun format(html: String?): RichEmail? {
        if (html.isNullOrBlank()) return null
        val source = Jsoup.parse(html)
        source.select("script,style,iframe,object,form,head").remove()
        val images = mutableListOf<RichEmailImage>()
        for (image in source.select("img")) {
            val src = image.attr("src")
            val type = src.substringBefore(';').removePrefix("data:")
            val bytes = if (type in setOf("image/png", "image/jpeg") && src.startsWith("data:$type;base64,") && src.length <= 2_000_100) {
                runCatching { Base64.getDecoder().decode(src.substringAfter(',')) }.getOrNull()
            } else null
            if (bytes == null || bytes.isEmpty() || bytes.size > 1_500_000 || images.size >= 8 ||
                image.attr("width") == "1" || image.attr("height") == "1") {
                image.remove()
                continue
            }
            val id = "inline${images.size}"
            images.add(RichEmailImage(id, type, bytes))
            image.attr("src", "tg://photo?id=$id")
        }
        // Flatten layout tables; preserve their text and embedded images in reading order.
        source.select("table,tbody,thead,tfoot,tr,td,th,div,section,article,center").forEach { it.tagName("div") }
        val safe = Safelist.none().addTags("div", "p", "br", "b", "strong", "i", "em", "u", "s", "h1", "h2", "h3", "ul", "ol", "li", "blockquote", "a", "img")
            .addAttributes("a", "href").addProtocols("a", "href", "https", "http", "mailto", "tel")
            .addAttributes("img", "src").addProtocols("img", "src", "tg")
        val cleaned = Jsoup.clean(source.body().html(), "", safe, org.jsoup.nodes.Document.OutputSettings().prettyPrint(false))
        if (cleaned.isBlank() || cleaned.length > 30000) return null
        return RichEmail(cleaned, images)
    }
}

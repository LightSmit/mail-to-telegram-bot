package io.github.lightsmit.mail

import org.jsoup.Jsoup
import org.jsoup.safety.Safelist
import java.util.Base64

internal data class RichEmailImage(val id: String, val type: String, val bytes: ByteArray)
internal data class RichEmail(val html: String, val images: List<RichEmailImage>)

internal object RichEmailFormatter {
    private fun org.jsoup.nodes.Element.wrapInner(markup: String) {
        val wrapper = Jsoup.parseBodyFragment(markup)
            .body().children().first() ?: return
        val nodes = childNodes().toList()
        appendChild(wrapper)
        nodes.forEach { wrapper.appendChild(it) }
    }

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
        // Convert inline CSS emphasis before removing unsupported attributes.
        for (element in source.select("[style]")) {
            val style = element.attr("style").lowercase().replace(" ", "")
            if (element.select("table,tr,td,th,div,p,img,ul,ol").any { it !== element }) continue
            if (element.tagName() in setOf("span", "font", "div", "p", "td", "th")) {
                if (Regex("font-weight:(bold|[6-9]00)(;|$)").containsMatchIn(style)) element.wrapInner("<b></b>")
                if (style.contains("font-style:italic")) element.wrapInner("<i></i>")
                if (style.contains("text-decoration:underline")) element.wrapInner("<u></u>")
            }
        }
        // Remove spacer blocks, but preserve meaningful cells, media and preformatted text.
        for (element in source.select("p,div,section,article,center").toList().asReversed()) {
            if (element.closest("pre") != null) continue
            if (element.text().replace('\u00a0', ' ').isBlank() &&
                element.select("img,hr,table,pre").isEmpty()) element.remove()
        }
        // Process innermost tables first. Layout tables are containers, not data grids.
        for (table in source.select("table").toList().asReversed()) {
            val rows = table.select("tr").filter { it.closest("table") === table }
            for (row in rows) {
                if (row.text().replace('\u00a0', ' ').isBlank() && row.select("img,hr,table,pre").isEmpty()) row.remove()
            }
            val activeRows = rows.filter { it.parent() != null }
            val cells = activeRows.map { row -> row.children().filter { it.tagName() in setOf("td", "th") } }
            val grid = activeRows.isNotEmpty() && activeRows.size <= 80 && cells.any { it.size >= 2 } &&
                cells.all { row -> row.isNotEmpty() && row.size <= 20 && row.all { cell ->
                    cell.select("table,img,ul,ol,blockquote,hr,div,p,section,article,h1,h2,h3,h4,h5,h6").isEmpty() &&
                        !cell.hasAttr("rowspan") && !cell.hasAttr("colspan")
                } }
            if (!grid) {
                for (row in activeRows) {
                    for (cell in row.children().filter { it.tagName() in setOf("td", "th") }) cell.tagName("div")
                    row.tagName("div")
                }
                table.children().filter { it.tagName() in setOf("tbody", "thead", "tfoot") }.forEach { it.tagName("div") }
                table.tagName("div")
            }
        }
        // Rich HTML uses paragraphs for block boundaries; div alone may collapse to whitespace.
        source.select("div,section,article,center").toList().asReversed().forEach { element ->
            if (element.select("div,p,table,img,ul,ol,blockquote,hr,h1,h2,h3,h4,h5,h6,section,article,center").any { it !== element }) {
                // Block children already supply boundaries. Do not add a break for every ancestor.
                element.unwrap()
            } else if (element.text().isBlank()) {
                element.unwrap()
            } else element.tagName("p")
        }
        val safe = Safelist.none().addTags("p", "br", "b", "strong", "i", "em", "u", "s", "del", "code", "pre", "h1", "h2", "h3", "h4", "h5", "h6", "ul", "ol", "li", "blockquote", "a", "img", "hr", "table", "tbody", "thead", "tfoot", "tr", "td", "th")
            .addAttributes("a", "href").addProtocols("a", "href", "https", "http", "mailto", "tel")
            .addAttributes("img", "src").addProtocols("img", "src", "tg")
        source.outputSettings().prettyPrint(false)
        val cleaned = Jsoup.clean(source.body().html(), "", safe, org.jsoup.nodes.Document.OutputSettings().prettyPrint(false))
        if (cleaned.isBlank() || cleaned.length > 30000) return null
        return RichEmail(cleaned, images)
    }
}

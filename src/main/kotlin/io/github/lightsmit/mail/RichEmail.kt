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
            // Keep nested pairs until layout containers have been flattened.
            if (grid && activeRows.size == 1 && cells.single().size == 2 &&
                table.parent()?.closest("table") != null && cells.single().none { it.tagName() == "th" }) {
                table.attr("data-rich-pair", "1")
                for (cell in cells.single()) {
                    val size = Regex("font-size\\s*:\\s*(\\d+)px", RegexOption.IGNORE_CASE)
                        .find(cell.attr("style"))?.groupValues?.get(1)?.toIntOrNull() ?: 0
                    if (size >= 23) cell.wrapInner("<b></b>")
                    if (cell.attr("style").replace(" ", "").contains("text-align:right", true)) cell.attr("align", "right")
                }
                continue
            }
            if (!grid) {
                for (row in activeRows) {
                    for (cell in row.children().filter { it.tagName() in setOf("td", "th") }) {
                        val size = Regex("font-size\\s*:\\s*(\\d+)px", RegexOption.IGNORE_CASE)
                            .find(cell.attr("style"))?.groupValues?.get(1)?.toIntOrNull() ?: 0
                        if (size >= 23 && cell.text().isNotBlank() && cell.children().isEmpty()) {
                            cell.tagName("h3")
                        } else cell.tagName("div")
                    }
                    row.tagName("div")
                }
                table.children().filter { it.tagName() in setOf("tbody", "thead", "tfoot") }.forEach { it.tagName("div") }
                val border = table.attr("style").lowercase().replace(" ", "")
                if (Regex("border-bottom:[1-9][0-9]*px(?:solid|dashed|dotted)").containsMatchIn(border) && table.text().isNotBlank()) {
                    table.after("<hr>")
                }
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
        // Keep ordinary quotations, but avoid placing a complete structured email inside a quote card.
        source.select("blockquote").toList().asReversed().forEach { quote ->
            if (quote.select("img,table,h3").isNotEmpty()) quote.unwrap()
        }
        // Merge consecutive layout pairs into one native table, without crossing content boundaries.
        for (parent in source.select("body,blockquote").toList()) {
            var group: org.jsoup.nodes.Element? = null
            var count = 0
            for (node in parent.childNodes().toList()) {
                if (node is org.jsoup.nodes.TextNode && node.isBlank) continue
                if (node !is org.jsoup.nodes.Element || !node.hasAttr("data-rich-pair")) {
                    group = null
                    count = 0
                    continue
                }
                val row = node.select("tr").first() ?: continue
                if (group == null || count >= 20) {
                    group = node
                    count = 1
                } else {
                    val target = group.select("tbody").first() ?: group.appendElement("tbody")
                    target.appendChild(row)
                    node.remove()
                    count++
                }
            }
        }
        // A single isolated pair is better as a paragraph than a padded one-row table.
        for (table in source.select("table[data-rich-pair]")) {
            val rows = table.select("tr")
            if (rows.size != 1) continue
            val line = org.jsoup.nodes.Element("p")
            for (cell in rows.first()!!.children()) {
                if (cell.text().isBlank()) continue
                if (line.childNodeSize() > 0) line.appendText(" — ")
                cell.childNodes().toList().forEach { line.appendChild(it) }
            }
            table.replaceWith(line)
        }
        // Coalesce adjacent short layout paragraphs into compact lines, preserving inline markup.
        for (parent in source.select("body,blockquote").toList()) {
            var previous: org.jsoup.nodes.Element? = null
            var count = 0
            for (node in parent.childNodes().toList()) {
                if (node is org.jsoup.nodes.TextNode && node.isBlank) continue
                if (node !is org.jsoup.nodes.Element || node.tagName() != "p" ||
                    node.text().length > 160 || node.select("img,br,pre,table").isNotEmpty()) {
                    previous = null
                    count = 0
                    continue
                }
                if (previous != null && count < 6) {
                    previous.appendElement("br")
                    val target = previous
                    node.childNodes().toList().forEach { target.appendChild(it) }
                    node.remove()
                    count++
                } else {
                    previous = node
                    count = 1
                }
            }
        }
        val safe = Safelist.none().addTags("p", "br", "b", "strong", "i", "em", "u", "s", "del", "code", "pre", "h1", "h2", "h3", "h4", "h5", "h6", "ul", "ol", "li", "blockquote", "a", "img", "hr", "table", "tbody", "thead", "tfoot", "tr", "td", "th")
            .addAttributes("a", "href").addProtocols("a", "href", "https", "http", "mailto", "tel")
            .addAttributes("td", "align").addAttributes("th", "align")
            .addAttributes("img", "src").addProtocols("img", "src", "tg")
        source.outputSettings().prettyPrint(false)
        val cleaned = Jsoup.clean(source.body().html(), "", safe, org.jsoup.nodes.Document.OutputSettings().prettyPrint(false))
        if (cleaned.isBlank() || cleaned.length > 30000) return null
        return RichEmail(cleaned, images)
    }
}

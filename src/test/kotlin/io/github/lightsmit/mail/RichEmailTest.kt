package io.github.lightsmit.mail

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class RichEmailTest {
    @Test
    fun embeddedImageAndRemoteTracking() {
        val result = assertNotNull(RichEmailFormatter.format("""<p>Receipt</p><img src="data:image/png;base64,AQID"><img src="https://example.org/pixel"><script>alert(1)</script>"""))
        assertEquals(1, result.images.size)
        assertTrue(result.html.contains("tg://photo?id=inline0"))
        assertFalse(result.html.contains("example.org"))
        assertFalse(result.html.contains("alert"))
    }
    @Test
    fun preservesDataTablesAndFlattensLayout() {
        val result = assertNotNull(RichEmailFormatter.format("""<table><tr><td><table><tr><td>Date</td><td>Today</td></tr><tr><td>Total</td><td><span style="font-weight:700">217.95</span></td></tr></table></td></tr></table>"""))
        val body = org.jsoup.Jsoup.parseBodyFragment(result.html)
        assertEquals(1, body.select("table").size)
        assertEquals(2, body.select("tr").size)
        assertEquals("217.95", body.select("b").text())
    }

    @Test
    fun removesDecorativeSpacingWithoutLosingContent() {
        val result = assertNotNull(RichEmailFormatter.format("""<div><div><p>First</p><p>&nbsp;</p><table><tr><td>&nbsp;</td><td><br></td></tr><tr><td>Date</td><td>Today</td></tr><tr><td>Total</td><td>10</td></tr></table><p>Last</p></div></div>"""))
        val body = org.jsoup.Jsoup.parseBodyFragment(result.html)
        assertEquals(2, body.select("tr").size)
        assertEquals(0, body.select("br").size)
        assertEquals("First Date Today Total 10 Last", body.text())
    }

    @Test
    fun compactsNestedLayoutPairsAndPreservesLinks() {
        val result = assertNotNull(RichEmailFormatter.format("""<blockquote><table><tr><td><table><tr><td>Date</td><td>Today</td></tr></table></td></tr><tr><td><table><tr><td style="font-size:26px">Total</td><td style="font-size:26px">10</td></tr></table></td></tr><tr><td><a href="https://example.org">Details</a></td></tr><tr><td><img src="data:image/png;base64,AQID"></td></tr></table></blockquote>"""))
        val body = org.jsoup.Jsoup.parseBodyFragment(result.html)
        assertEquals(1, body.select("table").size)
        assertTrue(body.select("blockquote").isEmpty())
        assertEquals("Date Today", body.select("tr")[0].text())
        assertEquals("Total 10", body.select("tr")[1].text())
        assertEquals("Total 10", body.select("b").text())
        assertEquals(1, body.select("a[href]").size)
        assertEquals(1, body.select("img").size)
    }

    @Test
    fun groupsPairsWithoutCrossingSectionBoundaries() {
        val result = assertNotNull(RichEmailFormatter.format("""<table><tr><td><table style="border-bottom:1px dashed #ddd"><tr><td><table><tr><td>A</td><td style="text-align:right">1</td></tr></table></td></tr><tr><td><table><tr><td>B</td><td>2</td></tr></table></td></tr></table></td></tr><tr><td><h3>Next</h3></td></tr><tr><td><table><tr><td>C</td><td>3</td></tr></table></td></tr></table>"""))
        val body = org.jsoup.Jsoup.parseBodyFragment(result.html)
        assertEquals(1, body.select("table").size)
        assertEquals(2, body.select("tr").size)
        assertEquals("right", body.select("td")[1].attr("align"))
        assertEquals(1, body.select("hr").size)
        assertTrue(body.text().contains("C — 3"))
    }

    @Test
    fun keepsMediaOutsideLayoutTables() {
        val result = assertNotNull(RichEmailFormatter.format("""<table><tr><td>Receipt</td><td><img src="data:image/png;base64,AQID"></td></tr></table>"""))
        val body = org.jsoup.Jsoup.parseBodyFragment(result.html)
        assertTrue(body.select("table").isEmpty())
        assertEquals(1, body.select("img").size)
        assertEquals("Receipt", body.select("p").text())
    }
}

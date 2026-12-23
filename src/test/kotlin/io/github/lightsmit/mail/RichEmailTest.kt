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
}

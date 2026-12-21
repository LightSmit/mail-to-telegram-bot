package io.github.lightsmit.mail

import org.jsoup.nodes.Document
import java.net.IDN
import java.net.URI

enum class MailRisk { BRAND, SENDER, DOMAIN, TARGET, USERINFO, NUMERIC }

// Локальные признаки. Адреса не открываем и не записываем в журнал.
internal object MailChecks {
    private val brands = mapOf(
        "paypal" to listOf("paypal.com", "paypal.co.uk", "paypal.de", "paypal.fr", "paypal.me"),
        "apple" to listOf("apple.com", "icloud.com", "itunes.com"),
        "google" to listOf("google.com", "youtube.com", "googlemail.com", "googleplay.com"),
        "microsoft" to listOf("microsoft.com", "microsoftonline.com", "live.com", "office.com"),
    )
    private val ipv4 = Regex("""(?:\d{1,3}\.){3}\d{1,3}""")
    private val plainLink = Regex("""(?i)(?:https?://|www\.)[^\s<>"]{1,2048}""")
    private val labelHost = Regex("""(?i)^(?:https?://)?((?:[\p{L}\d-]{1,63}\.){1,20}[\p{L}\d-]{2,63})(?::\d+)?(?:[/?#].*)?$""")

    private fun canonical(host: String): String? {
        val raw = host.trim().trimEnd('.')
        if (raw.length !in 1..253) return null
        return try {
            IDN.toASCII(raw, IDN.USE_STD3_ASCII_RULES).lowercase()
        } catch (_: IllegalArgumentException) {
            null
        }
    }

    private fun mixed(host: String): Boolean = IDN.toUnicode(host).split('.').any { part ->
        part.any { it in 'a'..'z' || it in 'A'..'Z' } &&
            part.any { Character.UnicodeScript.of(it.code) == Character.UnicodeScript.CYRILLIC }
    }

    private fun belongs(host: String, domain: String) = host == domain || host.endsWith(".$domain")

    fun sender(from: String): Set<MailRisk> = buildSet {
        val line = from.take(1024)
        val address = line.substringAfterLast('<').substringBefore('>').trim()
        val host = canonical(address.substringAfterLast('@', "")) ?: return@buildSet
        if (mixed(host)) add(MailRisk.DOMAIN)
        val label = line.substringBefore('<', "").trim().trim('"').lowercase()
        val usual = brands[label]
        if (usual != null && usual.none { belongs(host, it) }) add(MailRisk.BRAND)
        val claimed = labelHost.matchEntire(label.substringAfterLast('@'))?.groupValues?.get(1)?.let(::canonical)
        if (claimed != null && !belongs(host, claimed.removePrefix("www."))) add(MailRisk.SENDER)
    }

    class Links {
        private var remaining = 200
        private var textBudget = 100_000
        private val found = linkedSetOf<MailRisk>()
        val risks: Set<MailRisk> get() = found.toSet()

        fun plain(text: String) {
            if (remaining <= 0 || textBudget <= 0) return
            val sample = text.take(textBudget)
            textBudget -= sample.length
            for (hit in plainLink.findAll(sample).take(60)) {
                if (remaining <= 0) break
                inspect(hit.value.trimEnd('.', ',', ')', ']'), "")
            }
        }

        fun html(doc: Document) {
            if (remaining <= 0) return
            for (link in doc.select("a[href]")) {
                if (remaining <= 0) break
                inspect(link.attr("href"), link.text().trim().ifEmpty { link.selectFirst("img")?.attr("alt").orEmpty() })
            }
        }

        private fun inspect(raw: String, label: String) {
            remaining--
            if (raw.length > 4096) return
            val value = raw.trim()
            val absolute = when {
                value.startsWith("//") -> "https:$value"
                value.startsWith("www.", true) -> "https://$value"
                else -> value
            }
            val uri = runCatching { URI(absolute) }.getOrNull() ?: return
            if (!uri.scheme.equals("https", true) && !uri.scheme.equals("http", true)) return
            val authority = uri.rawAuthority ?: return
            if ('@' in authority) found.add(MailRisk.USERINFO)
            val host = canonical(authority.substringAfterLast('@').substringBefore(':')) ?: return
            if (mixed(host)) found.add(MailRisk.DOMAIN)
            if (ipv4.matches(host)) found.add(MailRisk.NUMERIC)
            if (label.length !in 3..512) return
            val visible = labelHost.matchEntire(label)?.groupValues?.get(1)?.let(::canonical) ?: return
            if (!belongs(host, visible.removePrefix("www."))) found.add(MailRisk.TARGET)
        }
    }
}

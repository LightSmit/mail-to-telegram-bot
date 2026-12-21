package io.github.lightsmit.service

import ch.qos.logback.classic.PatternLayout
import ch.qos.logback.classic.spi.ILoggingEvent

/** Redact the rendered line, including thread name, arguments and stack traces. */
class MaskedLogLayout : PatternLayout() {
    override fun doLayout(event: ILoggingEvent): String = mask(super.doLayout(event))

    internal companion object {
        private val token = Regex("""[^\s,;<>]++""")
        private val quoted = Regex(""""[^"\r\n]*"@[^,\s;<>]*""")

        fun mask(text: String): String {
            if ('@' !in text && "%40" !in text) return text
            return token.replace(quoted.replace(text, "[email]")) { part ->
                if ('@' in part.value || "%40" in part.value) "[email]" else part.value
            }
        }
    }
}

package io.github.lightsmit.api

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.net.URLDecoder
import java.security.MessageDigest
import java.time.Instant
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

object TelegramAuthValidator {
    private const val ALGORITHM = "HmacSHA256"
    private const val CLOCK_SKEW_SECONDS = 120L
    private val hashFormat = Regex("[0-9a-f]{64}")
    private val fieldName = Regex("[a-zA-Z0-9_]+")
    private val json = Json { ignoreUnknownKeys = true }

    enum class Failure {
        EMPTY_INIT_DATA, MALFORMED, NO_HASH, NO_AUTH_DATE, EXPIRED, FUTURE_DATE,
        HASH_MISMATCH, INVALID_USER,
    }

    @Serializable
    data class User(val id: Long, @SerialName("language_code") val languageCode: String? = null)

    data class Result(
        val failure: Failure?,
        val authAgeSeconds: Long? = null,
        val user: User? = null,
    ) {
        val ok: Boolean get() = failure == null && user != null
    }

    /** Проверяем и извлекаем пользователя из одного набора полей Telegram WebApp. */
    fun inspect(
        initData: String,
        botToken: String,
        maxAgeSeconds: Long = 86_400L,
        nowSeconds: Long = Instant.now().epochSecond,
    ): Result {
        if (initData.isBlank()) return Result(Failure.EMPTY_INIT_DATA)
        if (botToken.isBlank() || maxAgeSeconds < 0 || nowSeconds < 0) return Result(Failure.MALFORMED)
        val fields = sortedMapOf<String, String>()
        try {
            for (pair in initData.splitToSequence('&')) {
                val split = pair.indexOf('=')
                if (split <= 0) return Result(Failure.MALFORMED)
                val name = URLDecoder.decode(pair.substring(0, split), Charsets.UTF_8)
                if (!fieldName.matches(name) || name in fields) return Result(Failure.MALFORMED)
                val value = URLDecoder.decode(pair.substring(split + 1), Charsets.UTF_8)
                if ('\n' in value || '\r' in value) return Result(Failure.MALFORMED)
                fields[name] = value
            }
        } catch (_: IllegalArgumentException) {
            return Result(Failure.MALFORMED)
        }

        val hash = fields.remove("hash") ?: return Result(Failure.NO_HASH)
        if (!hashFormat.matches(hash)) return Result(Failure.MALFORMED)
        val date = fields["auth_date"]?.toLongOrNull()?.takeIf { it > 0 }
            ?: return Result(Failure.NO_AUTH_DATE)
        val age = nowSeconds - date
        if (age < -CLOCK_SKEW_SECONDS) return Result(Failure.FUTURE_DATE, age)
        if (age > maxAgeSeconds) return Result(Failure.EXPIRED, age)

        // В проверку по токену бота входит и signature, если Telegram передал это поле.
        val payload = fields.entries.joinToString("\n") { (k, v) -> "$k=$v" }
        val secret = hmac("WebAppData".toByteArray(), botToken)
        val expected = try {
            hmac(secret, payload)
        } finally {
            secret.fill(0)
        }
        if (!MessageDigest.isEqual(expected, java.util.HexFormat.of().parseHex(hash))) {
            return Result(Failure.HASH_MISMATCH, age)
        }

        val rawUser = fields["user"] ?: return Result(Failure.INVALID_USER, age)
        val user = try {
            json.decodeFromString(User.serializer(), rawUser)
        } catch (_: IllegalArgumentException) {
            return Result(Failure.INVALID_USER, age)
        }
        if (user.id <= 0) return Result(Failure.INVALID_USER, age)
        return Result(null, age, user)
    }

    private fun hmac(key: ByteArray, text: String): ByteArray = Mac.getInstance(ALGORITHM).run {
        init(SecretKeySpec(key, ALGORITHM))
        doFinal(text.toByteArray(Charsets.UTF_8))
    }
}

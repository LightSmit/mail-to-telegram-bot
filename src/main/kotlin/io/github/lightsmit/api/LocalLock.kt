package io.github.lightsmit.api

import io.ktor.http.*
import io.ktor.server.application.*
import io.ktor.server.request.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import kotlinx.serialization.Serializable
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.HexFormat
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

// Проверка локальной блокировки интерфейса. Не выдаёт сессию и не заменяет авторизацию API.
internal class LocalLock(master: String, private val now: () -> Long = System::currentTimeMillis) {
    private val random = SecureRandom()
    private val hex = HexFormat.of()
    private val key = mac(master.toByteArray(), "FromMailBot/local-lock/v1")
    private val failures = mutableMapOf<Long, ArrayDeque<Long>>()
    private var cleanupAt = 0L

    private fun mac(secret: ByteArray, value: String): ByteArray =
        Mac.getInstance("HmacSHA256").run {
            init(SecretKeySpec(secret, "HmacSHA256"))
            doFinal(value.toByteArray())
        }

    private fun tag(owner: Long, nonce: String, proof: String) = mac(key, "$owner:$nonce:$proof")

    // Только сервер выбирает новый nonce. Регистрация не позволяет проверить догадку для старой записи.
    fun issue(owner: Long, proof: String): String {
        val nonce = hex.formatHex(ByteArray(16).also { random.nextBytes(it) })
        return nonce + hex.formatHex(tag(owner, nonce, proof))
    }

    // 0 означает успех, -1 — неверные данные, положительное число — время ожидания.
    @Synchronized
    fun check(owner: Long, proof: String, record: String): Long {
        val time = now()
        val cutoff = time - 900_000L
        if (time >= cleanupAt) {
            failures.entries.removeIf { it.value.last() <= cutoff }
            cleanupAt = time + 60_000L
        }
        val queue = failures.getOrPut(owner) { ArrayDeque() }
        while (queue.isNotEmpty() && queue.first() <= cutoff) queue.removeFirst()
        if (queue.size >= 5) return (queue.first() - cutoff + 999) / 1000
        if (RECORD.matches(record) && MessageDigest.isEqual(
                tag(owner, record.take(32), proof), hex.parseHex(record.drop(32)),
            )
        ) {
            // Успех на другой, в том числе только что созданной записи, не сбрасывает лимит.
            if (queue.isEmpty()) failures.remove(owner)
            return 0
        }
        queue.addLast(time)
        return if (queue.size >= 5) (queue.first() - cutoff + 999) / 1000 else -1
    }

    private companion object {
        val RECORD = Regex("[0-9a-f]{96}")
    }
}

@Serializable
private data class LockInput(val proof: String, val record: String? = null)

internal fun Route.localLockRoutes(lock: LocalLock, owner: (ApplicationCall) -> Long) {
    post("/privacy/local-lock") {
        call.response.header(HttpHeaders.CacheControl, "no-store")
        val user = owner(call)
        val input = try {
            call.receive<LockInput>()
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (_: Exception) {
            return@post call.respond(HttpStatusCode.BadRequest)
        }
        if (!Regex("[0-9a-f]{64}").matches(input.proof)) return@post call.respond(HttpStatusCode.BadRequest)
        val record = input.record
        if (record == null) {
            call.respond(mapOf("record" to lock.issue(user, input.proof)))
        } else {
            when (val wait = lock.check(user, input.proof, record)) {
                0L -> call.respond(mapOf("ok" to true))
                -1L -> call.respond(HttpStatusCode.Forbidden)
                else -> {
                    call.response.header(HttpHeaders.RetryAfter, wait.toString())
                    call.respond(HttpStatusCode.TooManyRequests, mapOf("wait" to wait))
                }
            }
        }
    }
}

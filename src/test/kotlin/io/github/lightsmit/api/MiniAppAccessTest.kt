package io.github.lightsmit.api

import io.github.lightsmit.api.TelegramAuthValidator.Failure
import io.ktor.client.request.*
import io.ktor.http.*
import io.ktor.serialization.kotlinx.json.*
import io.ktor.server.application.*
import io.ktor.server.plugins.contentnegotiation.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import io.ktor.server.testing.testApplication
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class MiniAppAccessTest {
    // Фиксированный тестовый пример. Хеши рассчитаны независимо от кода приложения.
    private val token = "local-unit-test-only"
    private val timestamp = 1_800_000_000L
    private val common = "auth_date=1800000000&query_id=test%2Bvalue%3D%3D&signature=placeholder"
    private val valid = common + "&user=%7B%22id%22%3A12345678901%2C%22first_name%22%3A%22" +
        "%D0%98%D0%B2%D0%B0%D0%BD+%26+%D0%9C%D0%B0%D0%B9%D1%8F%22%2C%22language_code%22%3A%22ru%22%7D" +
        "&hash=972dc9dcee67d2a2e9c58c7b184e49b20bdb9442f59d70c781ac5879f584f5b3"
    private val missingUser = common + "&hash=50d971dda39e7d61de0f8f6b77b87a7258afbf3c84b94e8703b8df5c339ea618"
    private val invalidUser = common + "&user=%7B%22id%22%3A0%7D" +
        "&hash=4effbc7300b90114605307da1801a9d0ecb6d200c9fe5a4cb712bf465deddbc4"
    private val clock = Clock.fixed(Instant.ofEpochSecond(timestamp), ZoneOffset.UTC)

    private fun inspect(raw: String, delta: Long = 0L) =
        TelegramAuthValidator.inspect(raw, token, nowSeconds = timestamp + delta)

    @Test
    fun signedUserAndFieldOrder() {
        val result = inspect(valid.split('&').reversed().joinToString("&"))
        assertTrue(result.ok)
        assertEquals(TelegramAuthValidator.User(12_345_678_901L, "ru"), result.user)
    }

    @Test
    fun exactTimeBoundaries() {
        assertTrue(inspect(valid, 86_400).ok)
        assertEquals(Failure.EXPIRED, inspect(valid, 86_401).failure)
        assertTrue(inspect(valid, -120).ok)
        assertEquals(Failure.FUTURE_DATE, inspect(valid, -121).failure)
    }

    @Test
    fun malformedOrUnsignedFieldsDoNotProduceAnIdentity() {
        assertEquals(Failure.EMPTY_INIT_DATA, inspect("").failure)
        assertEquals(Failure.NO_HASH, inspect(common).failure)
        assertEquals(Failure.MALFORMED, inspect("$valid&query_id=test").failure)
        assertEquals(Failure.MALFORMED, inspect("$valid&extra=%ZZ").failure)
        assertEquals(Failure.MALFORMED, inspect("$valid&extra=%0A").failure)
        val changed = inspect(valid.replace("placeholder", "modified"))
        assertEquals(Failure.HASH_MISMATCH, changed.failure)
        assertNull(changed.user)
        assertEquals(Failure.INVALID_USER, inspect(invalidUser).failure)
        assertEquals(Failure.INVALID_USER, inspect(missingUser).failure)
    }

    @Test
    fun logsUseOnlyFixedRouteLabels() {
        assertEquals("/api/files", logEndpoint("/api/files/test-ticket?inline=1"))
        assertEquals("/api/accounts", logEndpoint("/api/accounts/7/messages?query=hello"))
        assertEquals("/api/admin", logEndpoint("/api/admin/users/7"))
        assertEquals("other", logEndpoint("/unknown"))
    }

    @Test
    fun onlyAuthorizedRequestsReachNestedHandlers() = testApplication {
        val prepared = AtomicInteger()
        val handled = AtomicInteger()
        application {
            install(ContentNegotiation) { json() }
            routing {
                post("/api/inbound") { call.respondText("inbound branch") }
                get("/api/files/{token}") { call.respondText("attachment branch") }
                miniAppApi(token, { call, user ->
                    assertEquals(12_345_678_901L, user.id)
                    if (prepared.incrementAndGet() > 1) {
                        call.response.header(HttpHeaders.RetryAfter, "30")
                        call.respond(HttpStatusCode.TooManyRequests, mapOf("error" to "slow down"))
                    }
                }, clock) {
                    route("/sample") {
                        get("/items") {
                            handled.incrementAndGet()
                            call.respondText("ok")
                        }
                    }
                }
            }
        }
        val url = "/api/sample/items"
        assertEquals(HttpStatusCode.Unauthorized, client.get(url).status)
        assertEquals(HttpStatusCode.BadRequest, client.get(url) { header(INIT_DATA_HEADER, missingUser) }.status)
        assertEquals(HttpStatusCode.OK, client.post("/api/inbound").status)
        assertEquals(HttpStatusCode.OK, client.get("/api/files/example").status)
        assertEquals(0, prepared.get())
        assertEquals(0, handled.get())
        assertEquals(HttpStatusCode.OK, client.get(url) { header(INIT_DATA_HEADER, valid) }.status)
        val limited = client.get(url) { header(INIT_DATA_HEADER, valid) }
        assertEquals(HttpStatusCode.TooManyRequests, limited.status)
        assertEquals("30", limited.headers[HttpHeaders.RetryAfter])
        assertEquals(1, handled.get())
    }
}

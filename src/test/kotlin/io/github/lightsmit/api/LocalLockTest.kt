package io.github.lightsmit.api

import io.ktor.client.request.*
import io.ktor.client.statement.bodyAsText
import io.ktor.http.*
import io.ktor.serialization.kotlinx.json.*
import io.ktor.server.application.install
import io.ktor.server.plugins.contentnegotiation.*
import io.ktor.server.routing.*
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.*
import kotlin.test.*

class LocalLockTest {
    private var time = 10_000L
    private val lock = LocalLock("test-key") { time }
    private val proof = "a".repeat(64)
    private val other = "b".repeat(64)
    private val record = lock.issue(1, proof)

    @Test fun enrollmentUsesFreshRandomness() {
        assertNotEquals(record, lock.issue(1, proof))
        assertEquals(96, record.length)
        assertEquals(0L, lock.check(1, proof, record))
    }

    @Test fun boundToUserAndKey() {
        assertEquals(-1L, lock.check(2, proof, record))
        assertEquals(-1L, LocalLock("other").check(1, proof, record))
        assertEquals(-1L, lock.check(1, other, record))
    }

    @Test fun malformedRecordsRejected() {
        assertEquals(-1L, lock.check(1, proof, record.dropLast(1)))
        assertEquals(-1L, lock.check(1, proof, "z".repeat(96)))
    }

    @Test fun failuresSurviveAnotherEnrollmentAndExpire() {
        repeat(4) { assertEquals(-1L, lock.check(1, other, record)) }
        val second = lock.issue(1, other)
        assertEquals(0L, lock.check(1, other, second))
        assertEquals(900L, lock.check(1, other, record))
        assertEquals(900L, lock.check(1, proof, record))
        assertEquals(0L, lock.check(2, proof, lock.issue(2, proof)))
        time += 899_999
        assertEquals(1L, lock.check(1, proof, record))
        time++
        assertEquals(0L, lock.check(1, proof, record))
    }

    @Test fun apiRoundTrip() = testApplication {
        application {
            install(ContentNegotiation) { json() }
            routing { localLockRoutes(lock) { 1L } }
        }
        suspend fun submit(value: String, saved: String? = null) = client.post("/privacy/local-lock") {
            contentType(ContentType.Application.Json)
            setBody(buildJsonObject {
                put("proof", value)
                if (saved != null) put("record", saved)
            }.toString())
        }
        assertEquals(HttpStatusCode.BadRequest, submit("invalid").status)
        val issued = submit(proof)
        assertEquals(HttpStatusCode.OK, issued.status)
        assertEquals("no-store", issued.headers[HttpHeaders.CacheControl])
        val saved = Json.parseToJsonElement(issued.bodyAsText()).jsonObject.getValue("record").jsonPrimitive.content
        assertEquals(HttpStatusCode.OK, submit(proof, saved).status)
        repeat(4) { assertEquals(HttpStatusCode.Forbidden, submit(other, saved).status) }
        val limited = submit(other, saved)
        assertEquals(HttpStatusCode.TooManyRequests, limited.status)
        assertEquals("900", limited.headers[HttpHeaders.RetryAfter])
    }
}

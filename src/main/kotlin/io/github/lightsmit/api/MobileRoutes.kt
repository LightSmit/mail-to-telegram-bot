package io.github.lightsmit.api

import io.github.lightsmit.service.MailAccountService
import io.github.lightsmit.service.MailboxQuota
import io.ktor.http.*
import io.ktor.server.application.*
import io.ktor.server.request.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.Serializable

@Serializable
internal data class MobilePoll(val id: String, val secret: String)
@Serializable
internal data class MobileMailbox(val id: Long, val name: String, val email: String, val status: String, val overLimit: Boolean)
@Serializable
internal data class MobileProfile(val mailboxes: List<MobileMailbox>)

internal fun Route.mobileRoutes(auth: MobileAuth, accounts: MailAccountService, quota: MailboxQuota?) {
    route("/api/mobile/v1") {
        fun ApplicationCall.noCache() { response.header(HttpHeaders.CacheControl, "no-store") }
        fun ApplicationCall.bearer() = request.headers[HttpHeaders.Authorization].orEmpty()
            .takeIf { it.startsWith("Bearer ") }?.removePrefix("Bearer ").orEmpty()
        post("/pair") {
            call.noCache()
            val challenge = auth.start()
            if (challenge == null) call.respond(HttpStatusCode.TooManyRequests, mapOf("error" to "slow_down"))
            else call.respond(challenge)
        }
        post("/exchange") {
            call.noCache()
            val request = try { call.receive<MobilePoll>() }
            catch (e: CancellationException) { throw e }
            catch (_: Exception) {
                call.respond(HttpStatusCode.BadRequest, mapOf("error" to "invalid_request")); return@post
            }
            call.respond(auth.exchange(request.id, request.secret))
        }
        get("/session") {
            call.noCache()
            if (!auth.takeSessionRequest()) {
                call.respond(HttpStatusCode.TooManyRequests, mapOf("error" to "slow_down")); return@get
            }
            val owner = auth.authenticate(call.bearer())
            if (owner == null) {
                call.respond(HttpStatusCode.Unauthorized, mapOf("error" to "unauthorized")); return@get
            }
            // Never bypass the Mini App's independent account lock. Native unlock is a later release.
            if (accountGate.run(owner, "", GateInput("status")).status != "off") {
                call.respond(HttpStatusCode(423, "Locked"), mapOf("error" to "account_locked")); return@get
            }
            val overLimit = quota?.overLimitIds(owner).orEmpty()
            call.respond(MobileProfile(accounts.list(owner).map {
                MobileMailbox(it.id, it.name, it.username, accounts.health(it.id).status.name, it.id in overLimit)
            }))
        }
        post("/logout") {
            call.noCache()
            if (!auth.takeSessionRequest()) {
                call.respond(HttpStatusCode.TooManyRequests, mapOf("error" to "slow_down")); return@post
            }
            auth.revoke(call.bearer())
            call.respond(HttpStatusCode.NoContent)
        }
    }
}

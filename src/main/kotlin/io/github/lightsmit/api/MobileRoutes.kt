package io.github.lightsmit.api

import io.github.lightsmit.mail.MailFolderRole
import io.github.lightsmit.service.BrowseFailure
import io.github.lightsmit.service.BrowseResult
import io.github.lightsmit.service.MailBrowserService
import io.github.lightsmit.service.MailAccountService
import io.github.lightsmit.service.MailboxQuota
import io.ktor.http.*
import io.ktor.server.application.*
import io.ktor.server.request.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.nio.file.Files
import java.nio.file.LinkOption
import kotlinx.coroutines.sync.Semaphore
import kotlinx.serialization.Serializable

@Serializable
internal data class MobilePoll(val id: String, val secret: String)
@Serializable
internal data class MobileMailbox(val id: Long, val name: String, val email: String, val status: String, val overLimit: Boolean)
@Serializable
internal data class MobileProfile(val mailboxes: List<MobileMailbox>)
@Serializable
internal data class MobileFlagInput(val flag: String, val value: Boolean)

@Serializable
internal data class MobileFileInfo(val index: Int, val name: String, val type: String, val size: Long)
@Serializable
internal data class MobileFiles(val items: List<MobileFileInfo>, val skipped: List<String>)

internal const val MOBILE_MAX_FILE_BYTES = 25 * 1024 * 1024
internal fun mobileFileSizeAllowed(size: Long): Boolean = size in 1L..MOBILE_MAX_FILE_BYTES.toLong()

internal enum class MobileFlag { SEEN, STARRED }
internal fun mobileFlag(name: String): MobileFlag? = when (name) {
    "seen" -> MobileFlag.SEEN
    "starred" -> MobileFlag.STARRED
    else -> null
}
internal fun mobileUidAllowed(expected: Long, actual: Long, uid: Long, uids: Collection<Long>): Boolean =
    expected > 0 && uid > 0 && expected == actual && uid in uids

internal fun Route.mobileRoutes(
    auth: MobileAuth,
    accounts: MailAccountService,
    quota: MailboxQuota?,
    browser: MailBrowserService?,
    freeLimit: Int,
    hasPro: suspend (Long) -> Boolean,
) {
    val reads = Semaphore(2)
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
        // A separate bearer-only path. Never accept a client-supplied owner ID.
        suspend fun ApplicationCall.mailOwner(accountId: Long, rateLimit: Boolean = true): Long? {
            noCache()
            if (rateLimit && !auth.takeSessionRequest()) {
                respond(HttpStatusCode.TooManyRequests, mapOf("error" to "slow_down")); return null
            }
            val owner = auth.authenticate(bearer())
            if (owner == null) {
                respond(HttpStatusCode.Unauthorized, mapOf("error" to "unauthorized")); return null
            }
            if (accountGate.run(owner, "", GateInput("status")).status != "off") {
                respond(HttpStatusCode(423, "Locked"), mapOf("error" to "account_locked")); return null
            }
            if (accounts.list(owner).none { it.id == accountId }) {
                respond(HttpStatusCode.NotFound, mapOf("error" to "mailbox_not_found")); return null
            }
            if (accountId in quota?.overLimitIds(owner).orEmpty()) {
                respond(HttpStatusCode.PaymentRequired, mapOf("error" to "mailbox_over_limit")); return null
            }
            return owner
        }

        suspend fun ApplicationCall.browseFailure(result: BrowseResult<*>) {
            when (result) {
                BrowseResult.MailboxNotFound, BrowseResult.MessageNotFound ->
                    respond(HttpStatusCode.NotFound, mapOf("error" to "mail_not_found"))
                is BrowseResult.Failed -> respond(
                    if (result.reason == BrowseFailure.FORWARD_MODE) HttpStatusCode.UnprocessableEntity
                    else if (result.reason == BrowseFailure.TIMEOUT) HttpStatusCode.GatewayTimeout
                    else HttpStatusCode.BadGateway,
                    mapOf("error" to result.reason.name.lowercase()),
                )
                is BrowseResult.Ok -> respond(HttpStatusCode.InternalServerError, mapOf("error" to "unexpected_result"))
            }
        }

        get("/accounts/{id}/messages") {
            call.noCache()
            val accountId = call.parameters["id"]?.toLongOrNull()?.takeIf { it > 0 }
                ?: return@get call.respond(HttpStatusCode.BadRequest, mapOf("error" to "invalid_account"))
            val owner = call.mailOwner(accountId) ?: return@get
            val service = browser ?: return@get call.respond(HttpStatusCode.ServiceUnavailable, mapOf("error" to "browse_unavailable"))
            val query = call.request.queryParameters
            val offset = (query["offset"] ?: "0").toIntOrNull()?.takeIf { it in 0..100_000 }
            val requested = (query["limit"] ?: "20").toIntOrNull()?.takeIf { it in 1..50 }
            if (offset == null || requested == null || query["folder"]?.let { it != "inbox" } == true) {
                return@get call.respond(HttpStatusCode.BadRequest, mapOf("error" to "invalid_page"))
            }
            val pro = hasPro(owner)
            val limit = mobileBrowseLimit(pro, freeLimit, offset, requested)
                ?: return@get call.respond(HttpStatusCode.PaymentRequired, mapOf("error" to "pro_required"))
            if (!reads.tryAcquire()) return@get call.respond(HttpStatusCode.TooManyRequests, mapOf("error" to "busy"))
            try {
                val result = service.list(owner, accountId, MailFolderRole.INBOX, offset, limit, null, false)
                if (call.mailOwner(accountId, rateLimit = false) == null) return@get
                if (pro && !hasPro(owner)) return@get call.respond(HttpStatusCode.PaymentRequired, mapOf("error" to "plan_changed"))
                if (result is BrowseResult.Ok) {
                    val page = result.value.toDto()
                    call.respond(if (pro) page else page.copy(
                        hasMore = page.hasMore && offset + page.items.size < freeLimit,
                        limited = page.hasMore && offset + page.items.size >= freeLimit,
                    ))
                } else call.browseFailure(result)
            } finally { reads.release() }
        }

        get("/accounts/{id}/messages/{uid}") {
            call.noCache()
            val accountId = call.parameters["id"]?.toLongOrNull()?.takeIf { it > 0 }
                ?: return@get call.respond(HttpStatusCode.BadRequest, mapOf("error" to "invalid_account"))
            val owner = call.mailOwner(accountId) ?: return@get
            val service = browser ?: return@get call.respond(HttpStatusCode.ServiceUnavailable, mapOf("error" to "browse_unavailable"))
            val uid = call.parameters["uid"]?.toLongOrNull()?.takeIf { it > 0 }
            val validity = call.request.queryParameters["v"]?.toLongOrNull()?.takeIf { it > 0 }
            if (uid == null || validity == null || call.request.queryParameters["folder"]?.let { it != "inbox" } == true) {
                return@get call.respond(HttpStatusCode.BadRequest, mapOf("error" to "invalid_message"))
            }
            if (!reads.tryAcquire()) return@get call.respond(HttpStatusCode.TooManyRequests, mapOf("error" to "busy"))
            try {
                val pro = hasPro(owner)
                // Free users cannot guess old UIDs to bypass the list limit.
                if (!pro) {
                    val recent = service.list(owner, accountId, MailFolderRole.INBOX, 0, freeLimit, null, false)
                    if (recent !is BrowseResult.Ok) return@get call.browseFailure(recent)
                    if (recent.value.uidValidity != validity || recent.value.items.none { it.uid == uid }) {
                        return@get call.respond(HttpStatusCode.PaymentRequired, mapOf("error" to "pro_required"))
                    }
                }
                val result = service.read(owner, accountId, MailFolderRole.INBOX, validity, uid)
                if (call.mailOwner(accountId, rateLimit = false) == null) return@get
                if (pro && !hasPro(owner)) return@get call.respond(HttpStatusCode.PaymentRequired, mapOf("error" to "plan_changed"))
                if (result is BrowseResult.Ok) call.respond(result.value.toDto())
                else call.browseFailure(result)
            } finally { reads.release() }
        }

        // Explicit idempotent values, never toggle based on a stale client snapshot.
        post("/accounts/{id}/messages/{uid}/flags") {
            call.noCache()
            val accountId = call.parameters["id"]?.toLongOrNull()?.takeIf { it > 0 }
                ?: return@post call.respond(HttpStatusCode.BadRequest, mapOf("error" to "invalid_account"))
            val owner = call.mailOwner(accountId) ?: return@post
            val service = browser ?: return@post call.respond(HttpStatusCode.ServiceUnavailable, mapOf("error" to "browse_unavailable"))
            val uid = call.parameters["uid"]?.toLongOrNull()?.takeIf { it > 0 }
            val validity = call.request.queryParameters["v"]?.toLongOrNull()?.takeIf { it > 0 }
            if (uid == null || validity == null || call.request.queryParameters["folder"]?.let { it != "inbox" } == true) {
                return@post call.respond(HttpStatusCode.BadRequest, mapOf("error" to "invalid_message"))
            }
            val input = try { call.receive<MobileFlagInput>() }
            catch (e: CancellationException) { throw e }
            catch (_: Exception) {
                return@post call.respond(HttpStatusCode.BadRequest, mapOf("error" to "invalid_request"))
            }
            val flag = mobileFlag(input.flag)
                ?: return@post call.respond(HttpStatusCode.BadRequest, mapOf("error" to "invalid_flag"))
            if (!reads.tryAcquire()) return@post call.respond(HttpStatusCode.TooManyRequests, mapOf("error" to "busy"))
            try {
                val pro = hasPro(owner)
                if (!pro) {
                    val recent = service.list(owner, accountId, MailFolderRole.INBOX, 0, freeLimit, null, false)
                    if (recent !is BrowseResult.Ok) return@post call.browseFailure(recent)
                    if (!mobileUidAllowed(validity, recent.value.uidValidity, uid, recent.value.items.map { it.uid })) {
                        return@post call.respond(HttpStatusCode.PaymentRequired, mapOf("error" to "pro_required"))
                    }
                }
                // The Mini App's star store is local, so validate the UID before writing there too.
                if (flag == MobileFlag.STARRED) {
                    val valid = service.validateInboxUid(owner, accountId, validity, uid)
                    if (valid !is BrowseResult.Ok) return@post call.browseFailure(valid)
                }
                if (call.mailOwner(accountId, rateLimit = false) == null) return@post
                if (pro && !hasPro(owner)) return@post call.respond(HttpStatusCode.PaymentRequired, mapOf("error" to "plan_changed"))
                val result = when (flag) {
                    MobileFlag.SEEN -> service.markRead(owner, accountId, validity, uid, seen = input.value)
                    MobileFlag.STARRED -> service.star(owner, accountId, MailFolderRole.INBOX, validity, uid, input.value)
                }
                if (call.mailOwner(accountId, rateLimit = false) == null) return@post
                if (result is BrowseResult.Ok) call.respond(HttpStatusCode.NoContent)
                else call.browseFailure(result)
            } finally { reads.release() }
        }

        route("/accounts/{id}/messages/{uid}/files") {
            suspend fun ApplicationCall.mobileFiles(index: Int?) {
                noCache()
                val accountId = parameters["id"]?.toLongOrNull()?.takeIf { it > 0 }
                    ?: return respond(HttpStatusCode.BadRequest, mapOf("error" to "invalid_account"))
                val owner = mailOwner(accountId) ?: return
                val service = browser ?: return respond(HttpStatusCode.ServiceUnavailable, mapOf("error" to "browse_unavailable"))
                val uid = parameters["uid"]?.toLongOrNull()?.takeIf { it > 0 }
                val validity = request.queryParameters["v"]?.toLongOrNull()?.takeIf { it > 0 }
                if (uid == null || validity == null || request.queryParameters["folder"]?.let { it != "inbox" } == true) {
                    return respond(HttpStatusCode.BadRequest, mapOf("error" to "invalid_message"))
                }
                if (!reads.tryAcquire()) return respond(HttpStatusCode.TooManyRequests, mapOf("error" to "busy"))
                try {
                    val pro = hasPro(owner)
                    if (!pro) {
                        val recent = service.list(owner, accountId, MailFolderRole.INBOX, 0, freeLimit, null, false)
                        if (recent !is BrowseResult.Ok) return browseFailure(recent)
                        if (!mobileUidAllowed(validity, recent.value.uidValidity, uid, recent.value.items.map { it.uid })) {
                            return respond(HttpStatusCode.PaymentRequired, mapOf("error" to "pro_required"))
                        }
                    }
                    val valid = service.validateInboxUid(owner, accountId, validity, uid)
                    if (valid !is BrowseResult.Ok) return browseFailure(valid)
                    val result = service.files(owner, accountId, validity, uid)
                    if (result !is BrowseResult.Ok) return browseFailure(result)
                    if (mailOwner(accountId, rateLimit = false) == null) return
                    if (pro && !hasPro(owner)) return respond(HttpStatusCode.PaymentRequired, mapOf("error" to "plan_changed"))
                    if (index == null) {
                        return respond(MobileFiles(
                            result.value.attachments.mapIndexed { i, file ->
                                MobileFileInfo(i, file.fileName, file.contentType, file.sizeBytes)
                            },
                            result.value.skippedAttachments.map { it.fileName },
                        ))
                    }
                    val file = result.value.attachments.getOrNull(index)
                        ?: return respond(HttpStatusCode.NotFound, mapOf("error" to "file_not_found"))
                    if (!mobileFileSizeAllowed(file.sizeBytes)) {
                        return respond(HttpStatusCode.PayloadTooLarge, mapOf("error" to "file_size"))
                    }
                    // No path from the client, no public signed link, never serve active content inline.
                    val bytes = try {
                        withContext(Dispatchers.IO) {
                            if (!Files.isRegularFile(file.tempFile, LinkOption.NOFOLLOW_LINKS) ||
                                !mobileFileSizeAllowed(Files.size(file.tempFile))) null
                            else Files.newInputStream(file.tempFile, LinkOption.NOFOLLOW_LINKS).use {
                                it.readNBytes(MOBILE_MAX_FILE_BYTES + 1)
                            }
                        }
                    } catch (e: CancellationException) { throw e }
                    catch (_: Exception) { null }
                    if (bytes == null || bytes.size.toLong() != file.sizeBytes || !mobileFileSizeAllowed(bytes.size.toLong())) {
                        return respond(HttpStatusCode.Conflict, mapOf("error" to "file_changed"))
                    }
                    if (mailOwner(accountId, rateLimit = false) == null) return
                    if (pro && !hasPro(owner)) return respond(HttpStatusCode.PaymentRequired, mapOf("error" to "plan_changed"))
                    response.header(HttpHeaders.ContentDisposition, "attachment")
                    response.header("X-Content-Type-Options", "nosniff")
                    response.header("Content-Security-Policy", "default-src 'none'; sandbox")
                    respondBytes(bytes, ContentType.Application.OctetStream)
                } finally { reads.release() }
            }
            get { call.mobileFiles(null) }
            get("/{index}") {
                val index = call.parameters["index"]?.toIntOrNull()?.takeIf { it >= 0 }
                    ?: return@get call.respond(HttpStatusCode.BadRequest, mapOf("error" to "invalid_index"))
                call.mobileFiles(index)
            }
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


// Keep the mobile Free window bounded by the server's existing Mini App limit.
internal fun mobileBrowseLimit(pro: Boolean, freeLimit: Int, offset: Int, requested: Int): Int? {
    if (offset !in 0..100_000 || requested !in 1..50 || freeLimit !in 1..50) return null
    if (pro) return requested
    if (offset >= freeLimit) return null
    return minOf(requested, freeLimit - offset)
}

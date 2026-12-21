package io.github.lightsmit.service

import io.github.lightsmit.api.RateLimiter
import io.github.lightsmit.storage.SupportRoutes
import io.github.lightsmit.storage.SupportTicket
import io.github.lightsmit.storage.SupportTicketRepository
import io.github.lightsmit.storage.SupportThread
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.Serializable
import org.slf4j.LoggerFactory

@Serializable
data class SupportWrite(val text: String, val payment: Boolean = false)

@Serializable
data class SupportResult(val id: Long, val delivery: String)

class SupportTicketService(
    private val operator: Long?,
    private val admins: Set<Long>,
    private val send: suspend (Long, String) -> Long,
) {
    private val tickets = SupportTicketRepository()
    private val routes = SupportRoutes()
    private val limiter = RateLimiter(5, 600)
    private val logger = LoggerFactory.getLogger(SupportTicketService::class.java)

    fun allowed(actor: Long, admin: Boolean) = !admin || actor in admins

    suspend fun list(actor: Long, admin: Boolean, filter: String, query: String, offset: Int): List<SupportTicket> {
        require(allowed(actor, admin))
        return tickets.list(actor, admin, filter, query, offset)
    }

    suspend fun thread(actor: Long, admin: Boolean, id: Long): SupportThread? =
        if (allowed(actor, admin)) tickets.thread(id, actor, admin) else null

    suspend fun create(actor: Long, payment: Boolean, english: Boolean, text: String): SupportResult? {
        val body = text.trim()
        if (operator == null || actor == operator || body.isEmpty() || body.length > 3400 || !limiter.tryAcquire(actor)) return null
        val (id, message) = tickets.create(actor, payment, english, body)
        return deliver(id, message, actor, payment, english, false, body)
    }

    suspend fun reply(actor: Long, admin: Boolean, id: Long, text: String): SupportResult? {
        val body = text.trim()
        if (operator == null || !allowed(actor, admin) || body.isEmpty() || body.length > 3400 ||
            (!admin && !limiter.tryAcquire(actor))) return null
        val (ticket, message) = tickets.append(id, actor, admin, body) ?: return null
        return deliver(id, message, ticket.userId, ticket.payment, ticket.english, admin, body)
    }

    suspend fun status(actor: Long, admin: Boolean, id: Long, reopen: Boolean): Boolean =
        allowed(actor, admin) && tickets.status(id, actor, admin, reopen)

    private suspend fun deliver(id: Long, message: Long, user: Long, payment: Boolean, english: Boolean, admin: Boolean, body: String): SupportResult {
        val recipient = if (admin) user else checkNotNull(operator)
        val topic = if (payment) "Оплата" else "Вопрос"
        val language = if (english) "EN" else "RU"
        val text = if (!admin) {
            "💬 Поддержка · #$id · $topic · $language\nID $user\n\n$body\n\nОтветьте на сообщение в течение 7 дней или откройте обращение в Mini App."
        } else if (english) {
            "💬 Support · #$id\n\n$body\n\nReply here within 7 days or open your ticket in the Mini App."
        } else {
            "💬 Поддержка · #$id\n\n$body\n\nОтветьте здесь в течение 7 дней или откройте обращение в Mini App."
        }
        // The text is committed before attempting Telegram. An ambiguous send is never retried automatically.
        val state = try {
            val sent = send(recipient, text)
            try {
                routes.remember(checkNotNull(operator), recipient, sent, SupportRoutes.Route(user, payment, english, id))
                "sent"
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                logger.warn("Support reply route issue: {}", e.javaClass.simpleName)
                "sent_no_route"
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.warn("Support notification issue: {}", e.javaClass.simpleName)
            "unknown"
        }
        tickets.delivered(message, state)
        return SupportResult(id, state)
    }
}

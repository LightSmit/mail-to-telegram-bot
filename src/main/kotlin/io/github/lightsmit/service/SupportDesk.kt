package io.github.lightsmit.service

import io.github.lightsmit.api.RateLimiter
import io.github.lightsmit.storage.SupportRoutes
import io.github.lightsmit.storage.SupportRoutes.Route
import io.github.lightsmit.telegram.TelegramMessageUpdate
import kotlinx.coroutines.CancellationException
import org.slf4j.LoggerFactory

/** Переписка только по явному Reply. Произвольные сообщения чата не уходят в поддержку. */
internal class SupportDesk(
    private val operator: Long?,
    private val routes: SupportRoutes,
    private val send: suspend (Long, String) -> Long,
    private val prompt: suspend (Long, String, String) -> Long,
    private val tickets: SupportTicketService? = null,
) {
    private val logger = LoggerFactory.getLogger(SupportDesk::class.java)
    private val questions = RateLimiter(5, 600)
    private val prompts = RateLimiter(5, 60)

    suspend fun handle(msg: TelegramMessageUpdate, command: String?, english: Boolean): Boolean {
        val chat = msg.chatId
        if (msg.chatType != "private" || chat != msg.fromUserId || msg.payment != null) return false
        val body = msg.text.orEmpty().trim()
        val open = command == "/support" || command == "/paysupport" ||
            (command == "/start" && body.substringAfter(' ', "").trim() == "support")
        if (!open && (msg.replyToId == null || body.startsWith("/"))) return false
        fun tr(ru: String, en: String) = if (english) en else ru
        val unavailable = tr("Поддержка временно недоступна. Попробуйте позже.", "Support is unavailable. Try again later.")
        val slow = tr("Слишком много обращений. Попробуйте позже.", "Too many requests. Please try again later.")
        var sent = false
        try {
            if (operator == null) {
                if (!open && !msg.supportHint) return false
                send(chat, unavailable)
                return true
            }
            if (open) {
                if (chat == operator) {
                    send(chat, "Вы принимаете обращения. Чтобы ответить, выберите «Ответить» на сообщении с вопросом пользователя.")
                    return true
                }
                if (!prompts.tryAcquire(chat)) {
                    send(chat, slow)
                    return true
                }
                val payment = command == "/paysupport"
                val intro = if (payment) tr("Укажите дату оплаты и тариф. ", "Include the payment date and plan. ") else ""
                val text = tr(
                    "💬 Поддержка\n\n${intro}Опишите вопрос в ответе на это сообщение. Администратор увидит текст и ваш Telegram ID. Не отправляйте пароли и коды. Чтобы отменить, закройте поле ответа.",
                    "💬 Support\n\n${intro}Reply to this message with your question. The admin will see your text and Telegram ID. Never send passwords or codes. Dismiss the reply to cancel.",
                )
                val id = prompt(chat, text, tr("Ваш вопрос", "Your question"))
                routes.remember(operator, chat, id, Route(chat, payment, english))
                return true
            }

            val route = routes.find(operator, chat, msg.replyToId ?: return false)
            if (route == null) {
                if (!msg.supportHint) return false
                send(chat, tr("Этот диалог больше не активен. Откройте /support.", "This conversation expired. Open /support."))
                return true
            }
            if (body.isBlank() || body.length > 3400 || msg.forwarded) {
                send(chat, tr(
                    "Ответьте своим текстом до 3400 символов, без пересылок и файлов.",
                    "Please reply with your own text, up to 3400 characters. No forwards or files.",
                ))
                return true
            }
            val answering = chat == operator
            if (tickets != null && (!answering || route.ticketId != null)) {
                val result = if (route.ticketId == null) tickets.create(chat, route.payment, route.english, body)
                    else tickets.reply(chat, answering, route.ticketId, body)
                if (result == null) {
                    send(chat, tr("Обращение закрыто или достигнут лимит. Откройте Mini App или /support.", "Ticket closed or rate limit reached. Open the Mini App or /support."))
                } else {
                    val note = if (result.delivery == "sent") tr("Сообщение сохранено и отправлено.", "Message saved and sent.")
                        else tr("Сообщение сохранено. Доставка в чат не подтверждена; история доступна в Mini App.", "Message saved. Chat delivery not confirmed; history is in the Mini App.")
                    send(chat, "#${result.id} · $note")
                }
                return true
            }
            if (!answering && !questions.tryAcquire(chat)) {
                send(chat, slow)
                return true
            }
            val target = if (answering) route.user else operator
            val outgoing = if (answering) {
                // Новое сообщение от бота. Не копируем автора, цитаты или сущности администратора.
                if (route.english) "💬 Support\n\n$body\n\nReply here to continue."
                else "💬 Поддержка\n\n$body\n\nЧтобы продолжить, ответьте на это сообщение."
            } else {
                val topic = if (route.payment) "Оплата" else "Вопрос"
                val language = if (route.english) "EN" else "RU"
                "💬 Поддержка · $topic · $language\nID $chat\n\n$body\n\nОтветьте текстом через «Ответить» в течение 7 дней."
            }
            val id = send(target, outgoing)
            sent = true
            routes.remember(operator, target, id, route)
            send(chat, if (answering) "Ответ отправлен." else tr("Вопрос отправлен. Ответ придёт сюда.", "Sent. You will receive a reply here."))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.warn("Support delivery issue: {}", e.javaClass.simpleName)
            val note = if (sent) tr(
                "Сообщение отправлено, но продолжение диалога не подтверждено.",
                "Message sent, but follow-up is not confirmed.",
            ) else tr("Не удалось подтвердить доставку. Проверьте чат и повторите позже.", "Delivery could not be confirmed. Check the chat and retry later.")
            try {
                send(chat, note)
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                logger.warn("Support status message failed")
            }
        }
        return true
    }
}

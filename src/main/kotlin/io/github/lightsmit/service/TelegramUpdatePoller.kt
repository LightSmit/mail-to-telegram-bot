package io.github.lightsmit.service

import io.github.lightsmit.telegram.BotEmoji
import io.github.lightsmit.billing.InvoiceLinks
import io.github.lightsmit.billing.ReferralService
import io.github.lightsmit.billing.SubscriptionService
import io.github.lightsmit.config.MailAccountConfig
import io.github.lightsmit.i18n.Lang
import io.github.lightsmit.i18n.LANGUAGE_PROMPT
import io.github.lightsmit.i18n.Texts
import io.github.lightsmit.i18n.botCommands
import io.github.lightsmit.telegram.TelegramInlineButton
import io.github.lightsmit.storage.BotUserRepository
import io.github.lightsmit.storage.TelegramUpdateStateRepository
import io.github.lightsmit.telegram.MailViewAction
import io.github.lightsmit.telegram.MailViewCallbackCodec
import io.github.lightsmit.telegram.TelegramApiException
import io.github.lightsmit.telegram.TelegramCallbackQueryUpdate
import io.github.lightsmit.telegram.TelegramChatMemberUpdate
import io.github.lightsmit.telegram.TelegramClient
import io.github.lightsmit.telegram.TelegramMessageUpdate
import io.github.lightsmit.telegram.TelegramPreCheckoutQuery
import io.github.lightsmit.telegram.TelegramSuccessfulPayment
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.withTimeoutOrNull
import org.slf4j.LoggerFactory
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap

class TelegramUpdatePoller(
    private val registry: MailAccountRegistry,
    private val pollingClient: TelegramClient,
    private val controlClient: TelegramClient,
    private val forwardingService: MailForwardingService,
    private val stateRepository: TelegramUpdateStateRepository,
    // Адрес Mini App для кнопки в приветствии; null - кнопку не показываем
    private val miniAppUrl: String? = null,
    // Для команды /mailboxes: список ящиков пользователя и их статус
    private val accountService: MailAccountService? = null,
    // Учет пользователей бота (статистика, рассылки)
    private val botUsers: BotUserRepository? = null,
    // Команды администратора: /admin, /broadcast, /backup
    private val adminService: AdminService? = null,
    // Ответ на письмо из Telegram; null - кнопка "Ответить" не работает
    private val replyService: MailReplyService? = null,
    // Удаление всех данных пользователя по команде /delete_my_data
    private val userData: UserDataService? = null,
    // Тарифы и оплата звездами (/premium, приглашения); null - без тарифов
    private val subscriptions: SubscriptionService? = null,
    private val invoiceLinks: InvoiceLinks? = null,
    // Лимит ящиков по тарифу: для статуса в /mailboxes
    private val quota: MailboxQuota? = null,
    // Пересылка писем в групповые чаты (Business)
    private val groupLinks: GroupLinkService? = null,
    // Приглашение друзей (/referral, ссылки ?start=ref_)
    private val referrals: ReferralService? = null,
    // Воронка новых пользователей (null - выключена)
    private val funnel: FunnelService? = null,
    // Имя бота для реферальной ссылки
    private val botUsername: suspend () -> String? = { null },
    private val supportAdminId: Long? = null,
    private val supportTickets: SupportTicketService? = null,
    private val mobileAuth: io.github.lightsmit.api.MobileAuth? = null,
) {

    private val logger =
        LoggerFactory.getLogger(TelegramUpdatePoller::class.java)

    private val support by lazy {
        SupportDesk(
            operator = supportAdminId?.takeIf { it > 0 && adminService?.isAdmin(it) == true },
            routes = io.github.lightsmit.storage.SupportRoutes(),
            send = controlClient::sendMessage,
            prompt = controlClient::sendMessageForceReply,
            tickets = supportTickets,
        )
    }

    private val inProgressEmails =
        ConcurrentHashMap.newKeySet<String>()

    suspend fun run() = supervisorScope {
        var nextOffset = stateRepository.findNextOffset()

        while (currentCoroutineContext().isActive) {
            try {
                val batch = pollingClient.getCallbackQueryUpdates(
                    offset = nextOffset,
                    timeoutSeconds = LONG_POLL_TIMEOUT_SECONDS,
                )
                BotHealth.telegramPolled()

                batch.nextOffset?.let { offset ->
                    stateRepository.saveNextOffset(offset)
                    nextOffset = offset
                }

                for (callbackQuery in batch.callbackQueries) {
                    launch {
                        handleCallbackQuery(callbackQuery)
                    }
                }

                for (message in batch.messages) {
                    launch {
                        handleMessage(message)
                    }
                }

                for (query in batch.preCheckoutQueries) {
                    launch {
                        handlePreCheckout(query)
                    }
                }

                for (member in batch.chatMemberUpdates) {
                    launch {
                        handleChatMember(member)
                    }
                }
            } catch (exception: CancellationException) {
                throw exception
            } catch (exception: Exception) {
                // Текст ошибки Telegram (например, 502 Bad Gateway) показывает, на чьей стороне сбой
                logger.warn(
                    "Telegram update polling failed: {} ({})",
                    exception.javaClass.simpleName,
                    exception.message?.take(200),
                )
                delay(POLL_RETRY_DELAY_MILLIS)
            }
        }
    }

    private suspend fun handleCallbackQuery(
        update: TelegramCallbackQueryUpdate,
    ) {
        val mobileCallback = update.data?.takeIf { it.startsWith("mobile_ok:") }
        if (mobileCallback != null) {
            val ok = update.chatId == update.fromUserId && update.fromUserId > 0 &&
                mobileAuth?.confirm(mobileCallback.removePrefix("mobile_ok:"), update.fromUserId) == true
            answerSafely(update.callbackQueryId, if (ok) "Вход подтверждён. Вернитесь в FromMail." else "Запрос недоступен.", showAlert = true)
            return
        }
        touchUser(update.fromUserId, update.languageCode)
        var t = textsFor(update.fromUserId, update.languageCode)

        // Кнопки работают в личном чате с ботом и в группе, к которой привязан ящик (Business)
        val chatId = update.chatId
        val inGroup = chatId != null && chatId != update.fromUserId
        if (chatId == null || (inGroup && chatId > 0)) {
            answerSafely(
                callbackQueryId = update.callbackQueryId,
                text = t.accessDenied,
                showAlert = true,
            )
            return
        }

        if (!inGroup) {
            update.data?.takeIf { data -> data.startsWith(LANGUAGE_CALLBACK_PREFIX) }?.let { data ->
                chooseLanguage(update, data.removePrefix(LANGUAGE_CALLBACK_PREFIX))
                return
            }
            if (update.data == TRIAL_CALLBACK) {
                startTrial(update, t)
                return
            }
        }

        val request = update.data
            ?.let(MailViewCallbackCodec::decode)

        if (request == null) {
            answerSafely(
                callbackQueryId = update.callbackQueryId,
                text = t.badButton,
                showAlert = true,
            )
            return
        }

        // В личном чате ищем только среди ящиков нажавшего, в группе - среди ящиков этой группы:
        // чужие письма открыть нельзя
        val account = if (inGroup) {
            registry.findForGroupCallback(accountCode = request.accountCode, groupChatId = chatId)
        } else {
            registry.findForCallback(accountCode = request.accountCode, ownerChatId = update.fromUserId)
        }

        if (account == null) {
            answerSafely(
                callbackQueryId = update.callbackQueryId,
                text = t.mailboxGone,
                showAlert = true,
            )
            return
        }

        // В группе карточки на языке владельца ящика
        if (inGroup) {
            t = textsFor(account.ownerChatId, null)
        }

        if (!forwardingService.allowChatActions(account, request.uidValidity, request.uid)) {
            val hint = if (t === io.github.lightsmit.i18n.Lang.RU.texts)
                "Для просмотра письма откройте мини-приложение." else "Open the Mini App to view this email."
            answerSafely(update.callbackQueryId, hint, showAlert = true)
            return
        }

        if (inGroup && request.action == MailViewAction.REPLY) {
            answerSafely(update.callbackQueryId, t.replyDisabled, showAlert = true)
            return
        }
        // Отписку от рассылок ящика делает только его владелец, не участники группы
        if (inGroup && request.action == MailViewAction.UNSUBSCRIBE) {
            answerSafely(update.callbackQueryId, t.unsubscribeNotAvailable, showAlert = true)
            return
        }

        if (
            request.action in setOf(
                MailViewAction.TEXT,
                MailViewAction.BACK,
            ) &&
            update.messageId == null
        ) {
            answerSafely(
                callbackQueryId = update.callbackQueryId,
                text = t.cannotFindMessage,
                showAlert = true,
            )
            return
        }

        val emailKey = buildString {
            append(account.ownerChatId)
            append(':')
            append(request.accountCode)
            append(':')
            append(request.uidValidity)
            append(':')
            append(request.uid)
        }

        if (!inProgressEmails.add(emailKey)) {
            answerSafely(
                callbackQueryId = update.callbackQueryId,
                text = t.alreadyProcessing,
                showAlert = false,
            )
            return
        }

        try {
            when (request.action) {
                MailViewAction.TEXT -> {
                    performActionWithAcknowledgement(
                        callbackQueryId = update.callbackQueryId,
                        text = t.openingText,
                    ) {
                        forwardingService.openTextView(
                            account = account,
                            expectedUidValidity = request.uidValidity,
                            uid = request.uid,
                            sourceMessageId = requireNotNull(
                                update.messageId,
                            ),
                            chatId = chatId,
                        )
                    }
                }

                MailViewAction.ATTACHMENTS -> {
                    performActionWithAcknowledgement(
                        callbackQueryId = update.callbackQueryId,
                        text = t.sendingAttachmentsShort,
                    ) {
                        forwardingService.sendAttachments(
                            account = account,
                            expectedUidValidity = request.uidValidity,
                            uid = request.uid,
                            chatId = chatId,
                        )
                    }
                }

                MailViewAction.READ -> {
                    val marked = forwardingService.markAsRead(
                        account = account,
                        expectedUidValidity = request.uidValidity,
                        uid = request.uid,
                    )
                    answerSafely(
                        callbackQueryId = update.callbackQueryId,
                        text = if (marked) t.markedRead else t.messageGone,
                        showAlert = !marked,
                    )
                }

                MailViewAction.REPLY -> {
                    startReply(update.callbackQueryId, account, request.uidValidity, request.uid, t)
                }

                MailViewAction.UNSUBSCRIBE -> {
                    val outcome = forwardingService.unsubscribe(
                        account = account,
                        expectedUidValidity = request.uidValidity,
                        uid = request.uid,
                        chatId = chatId,
                    )
                    val text = when (outcome) {
                        MailForwardingService.UnsubscribeOutcome.DONE -> t.unsubscribeDone
                        MailForwardingService.UnsubscribeOutcome.PAGE_SENT -> null
                        MailForwardingService.UnsubscribeOutcome.FAILED -> t.unsubscribeFailed
                        MailForwardingService.UnsubscribeOutcome.NOT_AVAILABLE -> t.unsubscribeNotAvailable
                        MailForwardingService.UnsubscribeOutcome.PRO_REQUIRED -> t.unsubscribePro
                        MailForwardingService.UnsubscribeOutcome.GONE -> t.messageGone
                    }
                    answerSafely(
                        callbackQueryId = update.callbackQueryId,
                        text = text,
                        showAlert = text != null,
                    )
                }

                MailViewAction.BACK -> {
                    performActionWithAcknowledgement(
                        callbackQueryId = update.callbackQueryId,
                        text = null,
                    ) {
                        forwardingService.returnToSummary(
                            account = account,
                            expectedUidValidity = request.uidValidity,
                            uid = request.uid,
                            sourceMessageId = requireNotNull(
                                update.messageId,
                            ),
                            chatId = chatId,
                        )
                    }
                }
            }
        } catch (exception: CancellationException) {
            throw exception
        } catch (exception: Exception) {
            logger.warn(
                "Failed to process action {} for email UID {} from mailbox {}: {}",
                request.action,
                request.uid,
                account.username,
                exception.javaClass.simpleName,
            )

            runCatching {
                controlClient.sendMessage(
                    chatId = chatId,
                    text = t.actionFailed,
                )
            }
        } finally {
            inProgressEmails.remove(emailKey)
        }
    }

    // Команды и обращения обрабатываются в личном чате, у групп отдельный обработчик.
    private suspend fun handleMessage(
        message: TelegramMessageUpdate,
    ) {
        if (message.chatType == "group" || message.chatType == "supergroup") {
            handleGroupMessage(message)
            return
        }
        if (message.chatType != "private") return
        touchUser(message.fromUserId, message.languageCode, message.username, message.firstName)
        val t = textsFor(message.fromUserId, message.languageCode)

        message.payment?.let { payment ->
            handlePayment(message.chatId, message.fromUserId, payment, t)
            return
        }

        val fullText = message.text?.trim().orEmpty()
        val firstToken = fullText.substringBefore(' ').substringBefore('\n')
        val command = firstToken
            .substringBefore('@')
            .lowercase()
            .takeIf { fullText.isNotEmpty() }

        val mobileId = fullText.substringAfter(' ', "").trim().takeIf { it.startsWith("mobile_") }
        if (command == "/start" && mobileId != null) {
            val code = if (message.chatId == message.fromUserId && !message.forwarded)
                mobileAuth?.prompt(mobileId.removePrefix("mobile_"), message.fromUserId) else null
            if (code == null) {
                sendPlain(message.chatId, "Запрос входа FromMail недоступен.")
            } else {
                controlClient.sendMessageWithButtons(
                    chatId = message.chatId,
                    text = "Вход в FromMail для iOS. Код: $code. Подтверждайте только если сами начали вход в приложении и код совпадает. Никому не пересылайте эту ссылку и не подтверждайте чужой запрос.",
                    buttons = listOf(TelegramInlineButton(text = "Подтвердить вход", callbackData = "mobile_ok:" + mobileId.removePrefix("mobile_"))),
                )
            }
            return
        }

        val admin = adminService?.takeIf { service -> service.isAdmin(message.fromUserId) }
        if (admin != null && message.chatId == message.fromUserId && command == "/draft") {
            val answer = if (fullText.substringAfter(' ', "").trim() == "clear") {
                broadcastDrafts.clear(message.fromUserId)
                "Черновик удалён."
            } else {
                val content = BroadcastContent.fromReply(message.draftReply, message.fromUserId)
                if (content == null) {
                    "Отправьте боту своё оформленное текстовое сообщение до 4000 символов. " +
                        "Ответьте на него командой /draft. Для скрытых ссылок используйте HTTP или HTTPS. " +
                        "Упоминания по ID не поддерживаются. Для удаления отправьте /draft clear."
                } else {
                    broadcastDrafts.save(message.fromUserId, content)
                    "Черновик сохранён на 24 часа или до перезапуска бота. " +
                        "Откройте «Админ → Рассылка → Из Telegram» и отправьте себе для проверки. " +
                        "Для удаления отправьте /draft clear."
                }
            }
            sendPlain(message.chatId, answer)
            return
        }
        if (admin != null && message.chatId == message.fromUserId && command == "/emojitest") {
            try {
                controlClient.sendMessageWithButtons(
                    chatId = message.chatId,
                    text = BotEmoji.preview + "\n\nКнопки копируют номер значка.",
                    buttons = listOf(
                        TelegramInlineButton(text = "📎 Вложения", copyText = "05"),
                        TelegramInlineButton(text = "↩ Ответить", copyText = "06"),
                    ),
                    menu = true,
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                logger.warn("Emoji preview failed: {}", e.javaClass.simpleName)
            }
            return
        }
        if (admin != null && message.chatId == message.fromUserId && command == "/emoji") {
            sendPlain(message.chatId, io.github.lightsmit.telegram.emojiReport(message.text.orEmpty(), message.emojiIds))
            return
        }

        // Разбираем явные ответы поддержке до обработки писем и команд администратора.
        if (command == "/support" || command == "/paysupport" ||
            (command == "/start" && fullText.substringAfter(' ', "").trim() == "support") ||
            message.replyToId != null
        ) {
            if (support.handle(message, command, t === io.github.lightsmit.i18n.EnTexts)) {
                replyService?.cancel(message.fromUserId)
                return
            }
        }

        if (admin != null && command != null && handleAdminCommand(admin, message.chatId, message.fromUserId, command, fullText.removePrefix(firstToken).trim())) {
            return
        }

        // Ответ на письмо: ждем текст после нажатия "Ответить"
        val replies = replyService
        if (replies != null && replies.isWaiting(message.fromUserId)) {
            when {
                command == "/cancel" -> {
                    replies.cancel(message.fromUserId)
                    sendPlain(message.chatId, t.replyCancelled)
                    return
                }
                message.text == null -> {
                    sendPlain(message.chatId, t.replyTextOnly)
                    return
                }
                !fullText.startsWith("/") -> {
                    sendReply(replies, message.chatId, message.fromUserId, message.text, t)
                    return
                }
            }
        }

        if (command == "/cancel") {
            sendPlain(message.chatId, t.nothingToCancel)
            return
        }

        if (command == "/delete_my_data" || command == "/delete_my_data_confirm") {
            handleDeleteData(message.chatId, message.fromUserId, confirmed = command == "/delete_my_data_confirm", t = t)
            return
        }

        if (command == "/language") {
            askLanguage(message.chatId)
            return
        }

        if (command == "/news") {
            val english = t === io.github.lightsmit.i18n.EnTexts
            try {
                controlClient.sendMessageWithButtons(
                    chatId = message.chatId,
                    text = if (english) "📣 Mail to Telegram news, updates and tips"
                        else "📣 Новости, анонсы и советы по работе с Mail to Telegram",
                    buttons = listOf(TelegramInlineButton(
                        text = if (english) "Open channel" else "Открыть канал", url = NEWS_CHANNEL_URL,
                    )),
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                logger.warn("News link failed: {}", e.javaClass.simpleName)
            }
            return
        }

        if (command == "/premium") {
            sendPremium(message.chatId, message.fromUserId, t)
            return
        }

        // Ссылка-приглашение: t.me/бот?start=vip_код приходит как "/start vip_код"
        val startArgument = fullText.removePrefix(firstToken).trim()
        if (command == "/start") {
            // Новый пользователь и откуда он пришел: t.me/бот?start=src_habr -> habr
            funnel?.onStart(message.fromUserId, startArgument)
        }
        if (command == "/start" && startArgument.startsWith(SubscriptionService.INVITE_PREFIX)) {
            redeemInvite(message.chatId, message.fromUserId, startArgument, t)
        }
        if (command == "/start" && startArgument.startsWith(ReferralService.PREFIX)) {
            registerReferral(message.fromUserId, startArgument)
        }

        if (command == "/referral") {
            sendReferral(message.chatId, message.fromUserId, t)
            return
        }

        val text = when (command) {
            "/start" -> buildString {
                append(t.start())
                if (subscriptions?.enabled == true) append("\n").append(t.billing.startPremiumLine)
                if (referrals?.enabled == true) append("\n").append(t.billing.startReferralLine)
            }
            "/help" -> t.help(replyEnabled = replyService != null) + "\n/support — " + t.commandSupport
            "/mailboxes" -> mailboxesText(message.fromUserId, t)
            else -> t.defaultReply
        }

        try {
            if (miniAppUrl != null) {
                controlClient.sendMessageWithWebAppButton(
                    chatId = message.chatId,
                    text = text,
                    buttonText = t.openApp,
                    webAppUrl = miniAppUrl,
                    menu = true,
                )
            } else {
                controlClient.sendMenu(chatId = message.chatId, text = text)
            }
        } catch (exception: CancellationException) {
            throw exception
        } catch (exception: Exception) {
            logger.warn("Failed to answer message from {}: {}", message.fromUserId, exception.javaClass.simpleName)
        }
    }

    // true - команда администратора обработана
    private suspend fun handleAdminCommand(
        admin: AdminService,
        chatId: Long,
        adminId: Long,
        command: String,
        argument: String,
    ): Boolean {
        val reply: String = try {
            when (command) {
                "/admin", "/stats" -> admin.statsText()
                "/broadcast" -> admin.prepareBroadcast(adminId, argument)
                "/broadcast_cancel" -> admin.cancelBroadcast(adminId)
                "/broadcast_send" -> {
                    sendPlain(chatId, "Начинаю рассылку. Пришлю итог, когда закончу.")
                    admin.sendBroadcast(adminId)
                }
                "/backup" -> admin.backupText()
                "/grant" -> admin.grantText(argument)
                "/revoke" -> admin.revokeText(argument)
                "/invite" -> admin.inviteText(adminId, argument)
                "/subs" -> admin.subscriptionsText()
                "/users" -> admin.usersText()
                "/refs" -> admin.referralsText()
                "/refund" -> admin.refundText(argument)
                "/reset_trials" -> admin.resetTrialsText(argument)
                "/funnel" -> admin.funnelText(argument)
                "/stuck" -> admin.stuckText()
                else -> return false
            }
        } catch (exception: CancellationException) {
            throw exception
        } catch (exception: Exception) {
            logger.warn("Admin command {} failed: {}", command, exception.javaClass.simpleName)
            "Команда не выполнена: ${exception.javaClass.simpleName}. Подробности в логе сервера."
        }

        sendPlain(chatId, reply, menu = command in setOf("/admin", "/stats", "/funnel"))
        return true
    }

    private suspend fun startReply(
        callbackQueryId: String,
        account: MailAccountConfig,
        uidValidity: Long,
        uid: Long,
        t: Texts,
    ) {
        val replies = replyService
        if (replies == null) {
            answerSafely(callbackQueryId, t.replyDisabled, showAlert = true)
            return
        }

        when (val result = replies.start(account, uidValidity, uid)) {
            is MailReplyService.StartResult.Ready -> {
                answerSafely(callbackQueryId, null, showAlert = false)
                controlClient.sendMessageForceReply(
                    chatId = account.ownerChatId,
                    text = t.replyPrompt(
                        subject = result.subject.ifBlank { t.noSubject }.take(200),
                        recipients = result.recipients.take(300),
                        mailbox = account.username,
                    ),
                    placeholder = t.replyPlaceholder,
                )
            }
            MailReplyService.StartResult.NotFound -> answerSafely(
                callbackQueryId, t.messageGone, showAlert = true,
            )
            MailReplyService.StartResult.NoRecipient -> answerSafely(
                callbackQueryId, t.replyNoRecipient, showAlert = true,
            )
            MailReplyService.StartResult.Unsupported -> answerSafely(
                callbackQueryId, t.replyUnsupported, showAlert = true,
            )
        }
    }

    private suspend fun sendReply(
        replies: MailReplyService,
        chatId: Long,
        userId: Long,
        body: String,
        t: Texts,
    ) {
        val text = when (val result = replies.send(userId, body)) {
            is MailReplyService.SendResult.Sent -> t.replySent(result.recipients)
            MailReplyService.SendResult.NoPending -> t.replyExpired
            MailReplyService.SendResult.TooLong -> t.replyTooLong(MailReplyService.MAX_BODY_LENGTH)
            MailReplyService.SendResult.MailboxGone -> t.replyMailboxGone
            MailReplyService.SendResult.AuthFailed -> t.replyAuthFailed
            MailReplyService.SendResult.Failed -> t.replyFailed
        }
        sendPlain(chatId, text)
    }

    // Сначала предупреждение, удаление - только отдельной командой подтверждения
    private suspend fun handleDeleteData(chatId: Long, userId: Long, confirmed: Boolean, t: Texts) {
        val service = userData ?: return
        val text = try {
            if (!confirmed) {
                t.deleteWarning(service.mailboxCount(userId))
            } else {
                t.deleteDone(service.deleteAll(userId), service.backupKeepDays)
            }
        } catch (exception: CancellationException) {
            throw exception
        } catch (exception: Exception) {
            logger.warn("Failed to delete data of user {}: {}", userId, exception.javaClass.simpleName)
            t.deleteFailed
        }
        sendPlain(chatId, text)
    }

    private suspend fun sendPlain(chatId: Long, text: String, menu: Boolean = false) {
        try {
            if (menu) controlClient.sendMenu(chatId, text) else controlClient.sendMessage(chatId, text)
        } catch (exception: CancellationException) {
            throw exception
        } catch (exception: Exception) {
            logger.warn("Failed to send message to {}: {}", chatId, exception.javaClass.simpleName)
        }
    }

    // Язык: из текущего сообщения Telegram, иначе последний известный
    // Язык ответа: выбранный вручную (/language), иначе из этого сообщения Telegram, иначе сохраненный
    private suspend fun textsFor(userId: Long, languageCode: String?): Texts {
        val users = botUsers ?: return Lang.fromCode(languageCode).texts
        return runCatching { users.resolve(userId, languageCode) }.getOrElse { Lang.fromCode(languageCode) }.texts
    }

    /** Кнопки выбора языка; вопрос на двух языках, чтобы его понял любой. */
    private suspend fun askLanguage(chatId: Long) {
        try {
            controlClient.sendMessageWithButtons(
                chatId = chatId,
                text = LANGUAGE_PROMPT,
                buttons = listOf(
                    TelegramInlineButton(text = "🇷🇺 Русский", callbackData = LANGUAGE_CALLBACK_PREFIX + "ru"),
                    TelegramInlineButton(text = "🇬🇧 English", callbackData = LANGUAGE_CALLBACK_PREFIX + "en"),
                ),
            )
        } catch (exception: CancellationException) {
            throw exception
        } catch (exception: Exception) {
            logger.warn("Failed to send language choice to {}: {}", chatId, exception.javaClass.simpleName)
        }
    }

    // Нажали "Русский" или "English": запоминаем выбор, переводим меню команд в этом чате
    private suspend fun chooseLanguage(update: TelegramCallbackQueryUpdate, code: String) {
        val lang = if (code == "en") Lang.EN else Lang.RU
        val users = botUsers
        if (users == null) {
            answerSafely(update.callbackQueryId, null, showAlert = false)
            return
        }

        users.setLanguage(update.fromUserId, lang)
        val texts = lang.texts
        answerSafely(update.callbackQueryId, texts.languageSet, showAlert = false)

        runCatching {
            controlClient.setMyCommands(
                commands = botCommands(texts, billingEnabled = subscriptions?.enabled == true),
                chatId = update.fromUserId,
            )
        }

        val chatId = update.chatId ?: update.fromUserId
        try {
            if (miniAppUrl != null) {
                controlClient.sendMessageWithWebAppButton(
                    chatId = chatId,
                    text = texts.languageSet,
                    buttonText = texts.openApp,
                    webAppUrl = miniAppUrl,
                )
            } else {
                controlClient.sendMessage(chatId = chatId, text = texts.languageSet)
            }
        } catch (exception: CancellationException) {
            throw exception
        } catch (exception: Exception) {
            logger.warn("Failed to confirm language for {}: {}", update.fromUserId, exception.javaClass.simpleName)
        }
    }

    private suspend fun touchUser(userId: Long, languageCode: String?, username: String? = null, firstName: String? = null) {
        try {
            botUsers?.touch(userId, languageCode, username, firstName)
        } catch (exception: CancellationException) {
            throw exception
        } catch (exception: Exception) {
            logger.debug("Failed to record bot user {}: {}", userId, exception.javaClass.simpleName)
        }
    }

    private suspend fun mailboxesText(ownerChatId: Long, t: Texts): String {
        val service = accountService ?: return t.mailboxesAppOnly
        val accounts = service.list(ownerChatId)

        if (accounts.isEmpty()) {
            return t.mailboxesEmpty
        }

        val overLimit = quota?.overLimitIds(ownerChatId).orEmpty()
        val limit = quota?.limit(ownerChatId) ?: accounts.size

        return buildString {
            appendLine(t.mailboxesTitle)
            accounts.forEach { account ->
                val health = service.health(account.id)
                val (mark, status) = if (account.filters.isPausedAt()) {
                    "⏸" to t.statusPaused
                } else if (account.id in overLimit) {
                    "🔒" to t.billing.statusOverLimit(limit)
                } else when (health.status) {
                    MailboxStatus.OK -> "🟢" to t.statusOk
                    MailboxStatus.CONNECTING -> "🟡" to t.statusConnecting
                    MailboxStatus.ERROR -> "🔴" to (health.problem?.text(t)?.replaceFirstChar(Char::lowercase) ?: t.statusErrorFallback)
                }
                appendLine()
                append(mark).append(' ').append(account.username)
                if (account.name != account.username) append(" (").append(account.name).append(')')
                appendLine()
                append("    ").append(status)
                account.groupChatId?.let {
                    appendLine()
                    append("    👥 ").append(account.groupTitle ?: "group")
                }
            }
            appendLine()
            appendLine()
            append(t.mailboxesFooter)
        }
    }

    // Тариф и кнопки оплаты
    private suspend fun sendPremium(chatId: Long, userId: Long, t: Texts) {
        val service = subscriptions
        if (service == null || !service.enabled) {
            sendPlain(chatId, t.billing.billingOff)
            return
        }

        val offers = service.config.offersOnSale.filter { offer -> service.canBuy(userId, offer) }
        val status = service.status(userId)
        val text = t.billing.premium(status, service.config, offers)
        val lang = if (t === Lang.EN.texts) Lang.EN else Lang.RU
        // Пробный период еще не использован: кнопка «Попробовать Pro» первой
        val trialButton = listOfNotNull(
            TelegramInlineButton(text = t.billing.trialButton(service.config.trialDays), callbackData = TRIAL_CALLBACK)
                .takeIf { status.trialAvailable },
        )
        val buttons = trialButton + offers.mapNotNull { offer ->
            val link = runCatching { invoiceLinks?.link(offer, lang) }
                .onFailure { exception -> logger.warn("Failed to create invoice link for {}: {}", offer, exception.javaClass.simpleName) }
                .getOrNull()
                ?: return@mapNotNull null
            TelegramInlineButton(text = t.billing.buyButton(offer, service.config.price(offer)), url = link)
        }

        try {
            if (buttons.isEmpty()) {
                controlClient.sendMenu(chatId = chatId, text = text)
            } else {
                controlClient.sendMessageWithButtons(chatId = chatId, text = text, buttons = buttons, perRow = 1, menu = true)
            }
        } catch (exception: CancellationException) {
            throw exception
        } catch (exception: Exception) {
            logger.warn("Failed to send plans to {}: {}", chatId, exception.javaClass.simpleName)
        }
    }

    // Кнопка «Попробовать Pro» из /premium: включает пробный период один раз
    private suspend fun startTrial(update: TelegramCallbackQueryUpdate, t: Texts) {
        val trial = subscriptions?.startTrial(update.fromUserId)
        if (trial == null) {
            answerSafely(callbackQueryId = update.callbackQueryId, text = t.billing.trialUnavailable, showAlert = true)
            return
        }
        answerSafely(callbackQueryId = update.callbackQueryId, text = null, showAlert = false)
        funnel?.record(update.fromUserId, FunnelStep.TRIAL)
        sendPlain(update.fromUserId, t.billing.trialStarted(trial.expiresAt))
    }

    // Перед оплатой Telegram спрашивает бота, можно ли ее принять (ответить нужно за 10 секунд)
    private suspend fun handlePreCheckout(query: TelegramPreCheckoutQuery) {
        val service = subscriptions
        val offer = service?.let {
            runCatching { it.validateCheckout(query.fromUserId, query.payload, query.currency, query.totalAmount) }.getOrNull()
        }
        val t = textsFor(query.fromUserId, query.languageCode)
        try {
            controlClient.answerPreCheckoutQuery(
                queryId = query.id,
                ok = offer != null,
                errorMessage = if (offer == null) t.billing.checkoutRejected else null,
            )
        } catch (exception: CancellationException) {
            throw exception
        } catch (exception: Exception) {
            logger.warn("Failed to answer pre-checkout query from {}: {}", query.fromUserId, exception.javaClass.simpleName)
        }
        logger.info("Pre-checkout from {} for {}: {}", query.fromUserId, query.payload, if (offer != null) "accepted" else "rejected")
    }

    // Оплата прошла: подключаем тариф
    private suspend fun handlePayment(chatId: Long, userId: Long, payment: TelegramSuccessfulPayment, t: Texts) {
        val service = subscriptions
        if (service == null) {
            logger.warn("Payment {} from {} received, but subscriptions are not configured", payment.chargeId, userId)
            sendPlain(chatId, t.billing.paymentUnknown)
            return
        }

        val subscription = try {
            service.onPayment(
                userId = userId,
                payload = payment.payload,
                amount = payment.totalAmount,
                chargeId = payment.chargeId,
                subscriptionExpiresAt = payment.subscriptionExpirationDate?.let(Instant::ofEpochSecond),
                firstRecurring = payment.firstRecurring,
            )
        } catch (exception: CancellationException) {
            throw exception
        } catch (exception: Exception) {
            logger.warn("Failed to process payment {} from {}: {}", payment.chargeId, userId, exception.javaClass.simpleName)
            null
        }

        if (subscription == null) {
            sendPlain(chatId, t.billing.paymentUnknown)
            return
        }
        funnel?.record(userId, FunnelStep.PAID, subscription.plan.name.lowercase())
        // Об автопродлениях не пишем: человек и так видит списание в Telegram
        if (!payment.recurring || payment.firstRecurring) {
            sendPlain(chatId, t.billing.paymentDone(subscription.plan, subscription.expiresAt, subscription.recurring))
        }
    }

    // В группах бот молчит: отвечает только на привязку ящика и следит за сменой ID группы
    private suspend fun handleGroupMessage(message: TelegramMessageUpdate) {
        val links = groupLinks ?: return

        message.migrateToChatId?.let { newChatId ->
            runCatching { links.onMigrated(message.chatId, newChatId) }
                .onFailure { exception -> logger.warn("Failed to move group {}: {}", message.chatId, exception.javaClass.simpleName) }
            return
        }

        val text = message.text?.trim() ?: return
        val firstToken = text.substringBefore(' ')
        if (!firstToken.substringBefore('@').equals("/start", ignoreCase = true)) return
        val code = text.removePrefix(firstToken).trim()
        if (!code.startsWith(GroupLinkService.CODE_PREFIX)) return

        val t = textsFor(message.fromUserId, message.languageCode)

        // Анонимный админ пишет от имени группы: кто он, бот не знает, поэтому владельца не узнать.
        // Код не тратим: после смены профиля ссылку можно открыть снова
        if (message.senderChatId != null || message.fromUserId == ANONYMOUS_ADMIN_ID) {
            sendPlain(message.chatId, t.billing.groupAnonymous)
            return
        }

        val reply = try {
            when (val result = links.link(code, message.fromUserId, message.chatId, message.chatTitle)) {
                is GroupLinkService.LinkResult.Linked -> t.billing.groupLinked(result.account.name, result.account.username)
                GroupLinkService.LinkResult.Expired -> t.billing.groupLinkExpired
                GroupLinkService.LinkResult.WrongUser -> t.billing.groupWrongUser
                GroupLinkService.LinkResult.NeedBusiness -> t.billing.groupNeedBusiness
            }
        } catch (exception: CancellationException) {
            throw exception
        } catch (exception: Exception) {
            logger.warn("Failed to link group {}: {}", message.chatId, exception.javaClass.simpleName)
            t.actionFailed
        }
        sendPlain(message.chatId, reply)
    }

    // Бота удалили из группы: письма привязанных ящиков возвращаются владельцам в личный чат
    private suspend fun handleChatMember(update: TelegramChatMemberUpdate) {
        val links = groupLinks ?: return
        if (update.chatType != "group" && update.chatType != "supergroup") return
        if (update.newStatus != "left" && update.newStatus != "kicked") return

        val unlinked = try {
            links.onRemovedFromGroup(update.chatId)
        } catch (exception: CancellationException) {
            throw exception
        } catch (exception: Exception) {
            logger.warn("Failed to unlink group {}: {}", update.chatId, exception.javaClass.simpleName)
            return
        }
        unlinked.forEach { account ->
            val t = textsFor(account.ownerChatId, null)
            sendPlain(account.ownerChatId, t.billing.groupRemoved(account.name, account.username, update.chatTitle ?: "?"))
        }
    }

    // Новый пользователь пришел по ссылке друга: сообщаем другу
    private suspend fun registerReferral(userId: Long, code: String) {
        val service = referrals ?: return
        val result = try {
            service.register(userId, code)
        } catch (exception: CancellationException) {
            throw exception
        } catch (exception: Exception) {
            logger.warn("Failed to register referral for {}: {}", userId, exception.javaClass.simpleName)
            return
        }
        if (result is ReferralService.RegisterResult.Registered) {
            sendPlain(result.referrerId, textsFor(result.referrerId, null).billing.referralNewcomer)
        }
    }

    // Своя ссылка-приглашение и счетчик друзей
    private suspend fun sendReferral(chatId: Long, userId: Long, t: Texts) {
        val service = referrals
        val username = botUsername()
        if (service == null || !service.enabled || username == null) {
            sendPlain(chatId, t.billing.referralOff)
            return
        }

        val link = "https://t.me/$username?start=${service.code(userId)}"
        val stats = service.stats(userId)
        val text = t.billing.referralInfo(link, stats.invited, stats.qualified, stats.goal, stats.towardsNext, stats.rewards)
        val share = "https://t.me/share/url?url=" + urlEncode(link) + "&text=" + urlEncode(t.billing.referralShareText)
        try {
            controlClient.sendMessageWithButtons(
                chatId = chatId,
                text = text,
                buttons = listOf(TelegramInlineButton(text = t.billing.referralShareButton, url = share)),
                perRow = 1,
            )
        } catch (exception: CancellationException) {
            throw exception
        } catch (exception: Exception) {
            logger.warn("Failed to send referral link to {}: {}", chatId, exception.javaClass.simpleName)
        }
    }

    // URLEncoder кодирует пробел как "+", а Telegram в ссылке t.me/share показывает его как есть: нужен %20
    private fun urlEncode(value: String): String =
        java.net.URLEncoder.encode(value, Charsets.UTF_8).replace("+", "%20")

    private suspend fun redeemInvite(chatId: Long, userId: Long, code: String, t: Texts) {
        val service = subscriptions ?: return
        val text = try {
            when (val result = service.redeemInvite(code, userId)) {
                is SubscriptionService.InviteResult.Activated ->
                    t.billing.inviteActivated(result.subscription.plan, result.subscription.expiresAt)
                SubscriptionService.InviteResult.NotFound -> t.billing.inviteNotFound
                SubscriptionService.InviteResult.AlreadyUsed -> t.billing.inviteUsed
                SubscriptionService.InviteResult.AlreadyYours -> t.billing.inviteAlreadyYours
            }
        } catch (exception: CancellationException) {
            throw exception
        } catch (exception: Exception) {
            logger.warn("Failed to redeem invite for {}: {}", userId, exception.javaClass.simpleName)
            t.actionFailed
        }
        sendPlain(chatId, text)
    }

    private suspend fun performActionWithAcknowledgement(
        callbackQueryId: String,
        text: String?,
        action: suspend () -> Unit,
    ) = supervisorScope {
        launch {
            answerSafely(
                callbackQueryId = callbackQueryId,
                text = text,
                showAlert = false,
            )
        }

        action()
    }

    private suspend fun answerSafely(
        callbackQueryId: String,
        text: String?,
        showAlert: Boolean,
    ) {
        try {
            withTimeoutOrNull(CALLBACK_ANSWER_TIMEOUT_MILLIS) {
                controlClient.answerCallbackQuery(
                    callbackQueryId = callbackQueryId,
                    text = text,
                    showAlert = showAlert,
                )
            }
        } catch (exception: TelegramApiException) {
            if (
                !exception.description.contains(
                    other = "query is too old",
                    ignoreCase = true,
                )
            ) {
                logger.warn(
                    "Failed to answer callback query: TelegramApiException",
                )
            }
        } catch (exception: Exception) {
            logger.warn(
                "Failed to answer callback query: {}",
                exception.javaClass.simpleName,
            )
        }
    }

    private companion object {
        const val LANGUAGE_CALLBACK_PREFIX = "lang:"
        // Кнопка «Попробовать Pro» в /premium
        const val TRIAL_CALLBACK = "trial:start"
        // @GroupAnonymousBot: от его имени приходят сообщения анонимных админов групп
        const val ANONYMOUS_ADMIN_ID = 1_087_968_824L
        const val LONG_POLL_TIMEOUT_SECONDS = 25
        const val POLL_RETRY_DELAY_MILLIS = 1_000L
        const val CALLBACK_ANSWER_TIMEOUT_MILLIS = 5_000L
    }
}

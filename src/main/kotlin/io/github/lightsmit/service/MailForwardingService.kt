package io.github.lightsmit.service

import io.github.lightsmit.billing.Plan
import io.github.lightsmit.config.MailAccountConfig
import io.github.lightsmit.i18n.Lang
import io.github.lightsmit.i18n.Texts
import io.github.lightsmit.config.MailAccountKeys
import io.github.lightsmit.mail.EmailSummary
import io.github.lightsmit.mail.MailChecks
import io.github.lightsmit.mail.ImapMailClient
import io.github.lightsmit.mail.OtpExtractor
import io.github.lightsmit.storage.InboundMessageRepository
import io.github.lightsmit.storage.MailNotificationOutboxRepository
import io.github.lightsmit.storage.MailOutboxEmailMetadata
import io.github.lightsmit.storage.MailOutboxItem
import io.github.lightsmit.storage.MailOutboxOperation
import io.github.lightsmit.storage.MailStateRepository
import io.github.lightsmit.telegram.MailViewAction
import io.github.lightsmit.telegram.MailViewCallbackCodec
import io.github.lightsmit.telegram.TelegramApiException
import io.github.lightsmit.telegram.TelegramClient
import io.github.lightsmit.telegram.TelegramInlineButton
import jakarta.mail.MessagingException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.isActive
import org.eclipse.angus.mail.imap.IMAPFolder
import org.slf4j.LoggerFactory
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.concurrent.ConcurrentHashMap

private data class ActiveView(
    val messageIds: List<Long>,
    val openedAt: Instant = Instant.now()
)

/** У писем ящика-пересылки одна «папка»: номер записи в базе служит UID. */
const val FORWARD_UID_VALIDITY = 1L

class MailForwardingService(
    private val registry: MailAccountRegistry,
    private val imapClient: ImapMailClient,
    private val telegramControlClient: TelegramClient,
    private val telegramMediaClient: TelegramClient,
    private val stateRepository: MailStateRepository,
    private val outboxRepository: MailNotificationOutboxRepository,
    private val contentLoader: EmailContentLoader,
    // Кнопка "Ответить": нужен открытый исходящий SMTP (порты 465/587) на сервере
    private val replyEnabled: Boolean = false,
    // Тихие часы и сводка: настройки владельца ящика
    private val notificationSettings: suspend (Long) -> NotificationSettings = { NotificationSettings() },
    // Язык владельца ящика: на нем пишутся карточки писем и кнопки
    private val language: suspend (Long) -> Lang = { Lang.RU },
    // Тариф владельца: от него зависят фильтры по отправителям, коды подтверждения и пересылка в группу
    private val plan: suspend (Long) -> Plan = { Plan.BUSINESS },
    // Группа стала супергруппой: запомнить ее новый ID
    private val onGroupMigrated: suspend (oldChatId: Long, newChatId: Long) -> Unit = { _, _ -> },
    // Ящик сверх лимита тарифа: письма из него не присылаются
    private val isOverLimit: suspend (MailAccountConfig) -> Boolean = { false },
    // Кнопка «Открыть»: письмо целиком в приложении (null - без кнопки)
    private val miniAppUrl: String? = null,
    // Имя бота: в группах приложение открывается ссылкой t.me/бот?startapp=...
    private val botUsername: suspend () -> String? = { null },
    // Отписка в один клик от рассылок
    private val unsubscribeService: UnsubscribeService = UnsubscribeService(),
    private val clock: () -> Instant = Instant::now,
) : AutoCloseable {

    private val logger =
        LoggerFactory.getLogger(MailForwardingService::class.java)

    private val scope = CoroutineScope(
        SupervisorJob() + Dispatchers.IO,
    )

    private val navigationMutex = Mutex()
    private val accountProcessingLocks =
        ConcurrentHashMap<String, Mutex>()

    private val textViewMessageIds = ConcurrentHashMap<String, ActiveView>()

    // Когда пользователю последний раз пришла карточка письма: в режиме сводки
    // звук только у первой карточки пачки
    private val lastCardSentAt = ConcurrentHashMap<Long, Instant>()

    private val dateFormatter = DateTimeFormatter
        .ofPattern("dd.MM.yyyy, HH:mm")
        .withZone(ZoneId.systemDefault())

    init {
        // Фоновая очистка "забытых" сообщений (старше 24 часов)
        scope.launch {
            while (isActive) {
                delay(Duration.ofHours(1).toMillis())
                val now = Instant.now()
                textViewMessageIds.entries.removeIf { (_, view) ->
                    Duration.between(view.openedAt, now).toHours() >= 24
                }
            }
        }
    }

    suspend fun deliverOutboxNotification(
        item: MailOutboxItem,
    ): Long {
        val account = registry.findByKey(item.accountKey)
            ?: throw PermanentMailDeliveryException(
                "Mail account no longer exists: " +
                        item.accountKey,
            )

        val actualAccountCode =
            MailViewCallbackCodec.accountCode(account)

        if (actualAccountCode != item.accountCode) {
            throw PermanentMailDeliveryException(
                "Mail account code does not match the current configuration",
            )
        }

        val telegramMessageId = when (item.operation) {
            MailOutboxOperation.SEND_NOTIFICATION -> {
                deliverInitialNotification(
                    account = account,
                    item = item,
                )
            }

            MailOutboxOperation.ENRICH_NOTIFICATION -> {
                enrichSummaryCard(
                    account = account,
                    item = item,
                )
            }
        }

        logger.info(
            "Delivered outbox operation {} for email UID {} from mailbox {}",
            item.operation,
            item.uid,
            account.username,
        )

        return telegramMessageId
    }

    private suspend fun deliverInitialNotification(
        account: MailAccountConfig,
        item: MailOutboxItem,
    ): Long {
        // Записи без данных письма остались только от самых первых версий бота
        val metadata = item.emailMetadata
            ?: throw PermanentMailDeliveryException("Outbox item ${item.id} has no email metadata")

        val t = texts(account)
        val privacy = outboxRepository.protectCard(item, privacyFor(account))
        // Код из темы письма показываем сразу, не дожидаясь загрузки текста
        val code = if (privacy == CardPrivacy.FULL) verificationCode(account, metadata.subject, body = null) else null
        val chatId = cardChatId(account)
        val vip = isVipSender(account, metadata.from)
        val card = formatPendingNotification(
            privacy = privacy,
            account = account,
            metadata = metadata,
            t = t,
            code = code,
            vip = vip,
        )
        val buttons = if (privacy != CardPrivacy.FULL) {
            listOfNotNull(openButton(account, item.uidValidity, item.uid, chatId))
        } else forChat(
            pendingSummaryButtons(
                account = account,
                uidValidity = item.uidValidity,
                uid = item.uid,
                t = t,
                code = code,
            ),
            chatId = chatId,
            account = account,
            uidValidity = item.uidValidity,
            uid = item.uid,
        )
        // Тихий ящик - всегда без звука; shouldSendSilently вызываем всегда: он запоминает время карточки.
        // Важный отправитель - со звуком даже в тихие часы и в тихом ящике
        val quiet = shouldSendSilently(account.ownerChatId)
        val silent = !vip && (quiet || currentFilters(account).silent)

        return try {
            telegramControlClient.sendMessageWithButtons(chatId = chatId, text = card.text, entities = card.telegramEntities, buttons = buttons, silent = silent)
        } catch (exception: TelegramApiException) {
            // Группа стала супергруппой: запоминаем новый ID и отправляем туда
            val newChatId = exception.migrateToChatId ?: throw exception
            onGroupMigrated(chatId, newChatId)
            telegramControlClient.sendMessageWithButtons(chatId = newChatId, text = card.text, entities = card.telegramEntities, buttons = buttons, silent = silent)
        }
    }

    // Фильтры из реестра: там последние настройки, сохраненные в приложении
    private suspend fun privacyFor(account: MailAccountConfig) = notificationSettings(account.ownerChatId).cardPrivacy

    internal suspend fun allowChatActions(account: MailAccountConfig, validity: Long, uid: Long): Boolean {
        if (privacyFor(account) != CardPrivacy.FULL) return false
        val initial = outboxRepository.find(buildAccountKey(account), validity, uid)
        return initial == null || initial.cardPrivacy == CardPrivacy.FULL
    }

    private fun currentFilters(account: MailAccountConfig) =
        (registry.findByKey(buildAccountKey(account)) ?: account).filters

    // Важный отправитель (только на платном тарифе): «Имя <адрес>» или сам адрес
    private suspend fun isVipSender(account: MailAccountConfig, from: String?): Boolean {
        val address = MailFilterEngine.addressOf(from) ?: return false
        if (!MailFilterEngine.isVip(currentFilters(account), address)) return false
        return runCatching { plan(account.ownerChatId) }.getOrDefault(Plan.FREE).hasProFeatures
    }

    /**
     * Проверка доставки из приложения: короткое сообщение туда же, куда приходят письма ящика.
     * false - Telegram не принял сообщение (например, бота удалили из группы).
     */
    suspend fun sendTestMessage(account: MailAccountConfig): Boolean {
        val t = texts(account)
        val chatId = cardChatId(account)
        return try {
            val text = if (privacyFor(account) == CardPrivacy.FULL) t.deliveryTest(account.username, chatId != account.ownerChatId)
                else if (t === Lang.RU.texts) "Проверка доставки. Уведомления работают." else "Delivery test. Notifications are working."
            telegramControlClient.sendMessage(chatId, text)
            true
        } catch (exception: CancellationException) {
            throw exception
        } catch (exception: Exception) {
            logger.warn("Test message for mailbox {} failed: {}", account.username, exception.javaClass.simpleName)
            false
        }
    }

    /**
     * Куда присылать карточки писем ящика: в привязанную группу (только на Business),
     * иначе владельцу в личный чат.
     */
    private suspend fun cardChatId(account: MailAccountConfig): Long {
        val current = registry.findByKey(buildAccountKey(account)) ?: account
        val group = current.groupChatId ?: return account.ownerChatId
        val ownerPlan = runCatching { plan(account.ownerChatId) }.getOrDefault(Plan.FREE)
        return if (ownerPlan == Plan.BUSINESS) group else account.ownerChatId
    }

    // В группе нет кнопки "Ответить": ответ пишется в личном чате с ботом
    private suspend fun forChat(
        buttons: List<TelegramInlineButton>,
        chatId: Long,
        account: MailAccountConfig,
        uidValidity: Long,
        uid: Long,
    ): List<TelegramInlineButton> {
        val open = openButton(account, uidValidity, uid, chatId)
        if (chatId == account.ownerChatId) return listOfNotNull(open) + buttons
        // В группе нет ответа и отписки: это действия владельца ящика
        return listOfNotNull(open) + buttons.filterNot { button ->
            button.callbackData?.let(MailViewCallbackCodec::decode)?.action in setOf(MailViewAction.REPLY, MailViewAction.UNSUBSCRIBE)
        }
    }

    /**
     * «Открыть»: письмо целиком в приложении. В личном чате - кнопка Mini App,
     * в группе такие кнопки запрещены: там ссылка t.me/бот?startapp=... (нужно основное
     * мини-приложение бота в BotFather). Параметр: m<ящик>_<uidValidity>_<uid>.
     */
    private suspend fun openButton(account: MailAccountConfig, uidValidity: Long, uid: Long, chatId: Long): TelegramInlineButton? {
        val base = miniAppUrl?.trimEnd('/') ?: return null
        val param = "m${account.id}_${uidValidity}_$uid"
        val text = texts(account).buttonOpen
        if (chatId > 0) return TelegramInlineButton(text = text, webAppUrl = "$base/?open=$param", primary = true)
        val username = cachedBotUsername
            ?: runCatching { botUsername() }.getOrNull()?.also { name -> cachedBotUsername = name }
            ?: return null
        return TelegramInlineButton(text = text, url = "https://t.me/$username?startapp=$param", primary = true)
    }

    @Volatile
    private var cachedBotUsername: String? = null

    // Без звука: в тихие часы, а в режиме сводки - все карточки пачки, кроме первой
    private suspend fun shouldSendSilently(ownerChatId: Long): Boolean {
        val now = clock()
        val settings = runCatching { notificationSettings(ownerChatId) }.getOrDefault(NotificationSettings())
        val previous = lastCardSentAt.put(ownerChatId, now)

        if (NotificationSchedule.isQuiet(settings, now)) return true
        return settings.digestHours > 0 &&
            previous != null &&
            Duration.between(previous, now) < DIGEST_BATCH_WINDOW
    }

    private suspend fun enrichSummaryCard(
        account: MailAccountConfig,
        item: MailOutboxItem,
    ): Long {
        val t = texts(account)
        val message = contentLoader.get(
            account = account,
            uidValidity = item.uidValidity,
            uid = item.uid,
        ) ?: throw PermanentMailDeliveryException(
            "Email UID ${item.uid} is no longer available " +
                    "in mailbox ${account.username}",
        )

        return navigationMutex.withLock {
            val notification = outboxRepository.find(
                accountKey = item.accountKey,
                uidValidity = item.uidValidity,
                uid = item.uid,
                operation =
                    MailOutboxOperation.SEND_NOTIFICATION,
            ) ?: throw PermanentMailDeliveryException(
                "Notification state for email UID ${item.uid} no longer exists",
            )

            val telegramMessageId =
                notification.telegramMessageId
                    ?: throw PermanentMailDeliveryException(
                        "Telegram message ID for email UID ${item.uid} is missing",
                    )

            if (!notification.summaryActive) {
                logger.info(
                    "Skipped Telegram card enrichment for email UID {} " +
                            "because summary view is inactive",
                    item.uid,
                )

                return@withLock telegramMessageId
            }

            val privacy = outboxRepository.protectCard(notification, privacyFor(account))
            val code = if (privacy == CardPrivacy.FULL) verificationCode(account, message.subject, message.body) else null
            val chatId = cardChatId(account)
            try {
                val card = formatNotification(
                    privacy = privacy,
                    account = account,
                    message = message,
                    t = t,
                    code = code,
                    vip = isVipSender(account, message.senderAddress ?: message.from),
                )
                telegramControlClient.editMessageWithButtons(
                    chatId = chatId,
                    messageId = telegramMessageId,
                    text = card.text,
                    entities = card.telegramEntities,
                    buttons = if (privacy != CardPrivacy.FULL) {
                        listOfNotNull(openButton(account, item.uidValidity, item.uid, chatId))
                    } else forChat(
                        summaryButtons(
                            account = account,
                            message = message,
                            uidValidity = item.uidValidity,
                            uid = item.uid,
                            t = t,
                            code = code,
                        ),
                        chatId = chatId,
                        account = account,
                        uidValidity = item.uidValidity,
                        uid = item.uid,
                    ),
                )
            } catch (exception: TelegramApiException) {
                val notModified =
                    exception.description.contains(
                        other = "message is not modified",
                        ignoreCase = true,
                    )

                if (!notModified) {
                    throw exception
                }
            }

            logger.info(
                "Enriched Telegram card for email UID {} from mailbox {}",
                item.uid,
                account.username,
            )

            telegramMessageId
        }
    }

    suspend fun processAccount(
        account: MailAccountConfig,
    ) {
        withAccountProcessingLock(account) {
            processAccountWithRetry(account)
        }
    }

    /** Сохранение MIME, состояния ящика и задачи доставки в одной транзакции. */
    suspend fun receiveForwarded(
        account: MailAccountConfig,
        messageKey: String,
        raw: ByteArray,
        message: EmailSummary,
        receivedAt: Instant,
        store: InboundMessageRepository,
    ): InboundResult = withAccountProcessingLock(account) {
        val accountKey = buildAccountKey(account)
        val currentAccount = registry.findByKey(accountKey)
            ?: return@withAccountProcessingLock InboundResult.UNKNOWN_ADDRESS
        if (!currentAccount.isForward || currentAccount.id != account.id || currentAccount.password != account.password) {
            return@withAccountProcessingLock InboundResult.UNKNOWN_ADDRESS
        }
        val ownerPlan = runCatching { plan(account.ownerChatId) }.getOrDefault(Plan.BUSINESS)
        val filters = if (ownerPlan.hasProFeatures) {
            currentAccount.filters
        } else {
            currentAccount.filters.copy(
                blockedSenders = emptyList(),
                blockedSubjectWords = emptyList(),
                allowedSenders = emptyList(),
                vipSenders = emptyList(),
            )
        }
        val overLimit = runCatching { isOverLimit(currentAccount) }.getOrDefault(false)

        val skipReason = if (overLimit) {
            MailFilterReason.OVER_LIMIT
        } else {
            MailFilterEngine.check(
                filters = filters,
                senderAddress = message.senderAddress,
                subject = message.subject,
                isBulk = message.isBulk,
            )
        }

        // Важный отправитель - сразу, без ожидания сводки
        val deliverAt = if (skipReason != null || MailFilterEngine.isVip(filters, message.senderAddress)) {
            null
        } else {
            runCatching { notificationSettings(account.ownerChatId) }
                .getOrNull()
                ?.let { settings -> NotificationSchedule.nextDigestAt(settings, clock()) }
        }

        val uid = store.insertAtomically(accountKey, messageKey, raw, receivedAt) { connection, uid ->
            stateRepository.save(connection, accountKey, FORWARD_UID_VALIDITY, uid)
            if (skipReason == null) {
                check(outboxRepository.enqueue(
                    connection = connection,
                    deliverAt = deliverAt ?: receivedAt,
                    accountKey = accountKey,
                    accountCode = MailViewCallbackCodec.accountCode(currentAccount),
                    uidValidity = FORWARD_UID_VALIDITY,
                    uid = uid,
                    emailMetadata = MailOutboxEmailMetadata(
                        from = message.from,
                        subject = message.subject,
                        sentAt = message.sentAt,
                        receivedAt = message.receivedAt,
                    ),
                    now = receivedAt,
                )) { "Notification already exists for a new forwarded email" }
            }
        } ?: return@withAccountProcessingLock InboundResult.DUPLICATE

        if (skipReason != null) {
            logger.info("Skipped forwarded email {} for mailbox {}: filter {}", uid, account.username, skipReason)
            return@withAccountProcessingLock InboundResult.FILTERED
        }
        contentLoader.prefetch(account = currentAccount, uidValidity = FORWARD_UID_VALIDITY, uid = uid)
        logger.info("Enqueued notification for forwarded email {} for mailbox {}", uid, account.username)
        InboundResult.ACCEPTED
    }

    suspend fun processIdleAccount(
        account: MailAccountConfig,
        inbox: IMAPFolder,
    ) {
        withAccountProcessingLock(account) {
            processAccountInternal(
                account = account,
                idleInbox = inbox,
            )
        }
    }

    suspend fun openTextView(
        account: MailAccountConfig,
        expectedUidValidity: Long,
        uid: Long,
        sourceMessageId: Long,
        // Чат, где нажали кнопку: личный или группа ящика
        chatId: Long = account.ownerChatId,
    ) {
        if (!allowChatActions(account, expectedUidValidity, uid)) return
        val emailKey = interactiveEmailKey(
            account = account,
            uidValidity = expectedUidValidity,
            uid = uid,
        )

        val message = loadEmailOrNotify(
            account = account,
            expectedUidValidity = expectedUidValidity,
            uid = uid,
            chatId = chatId,
        ) ?: return

        val t = texts(account)
        val fullCard = formatFullMessage(
            account = account,
            message = message,
            t = t,
        )

        val buttons = forChat(
            textViewButtons(
                account = account,
                message = message,
                uidValidity = expectedUidValidity,
                uid = uid,
                t = t,
            ),
            chatId = chatId,
            account = account,
            uidValidity = expectedUidValidity,
            uid = uid,
        )

        val accountKey = buildAccountKey(account)

        navigationMutex.withLock {
            val stateUpdated =
                outboxRepository.markSummaryInactive(
                    accountKey = accountKey,
                    uidValidity = expectedUidValidity,
                    uid = uid,
                )

            if (!stateUpdated) {
                logger.warn(
                    "Failed to mark summary inactive for email UID {}",
                    uid,
                )
            }

            try {
                val rich = if (chatId == account.ownerChatId && chatId > 0) {
                    io.github.lightsmit.mail.RichEmailFormatter.format(message.html)
                } else null
                val richId = if (rich != null) {
                    try {
                        telegramControlClient.sendRichEmail(chatId, rich, buttons)
                    } catch (exception: TelegramApiException) {
                        if (exception.errorCode !in setOf(400, 404)) throw exception
                        null
                    }
                } else null
                if (richId != null) {
                    textViewMessageIds[emailKey] = ActiveView(listOf(richId))
                    deleteMessageSafely(chatId, sourceMessageId)
                } else if (telegramControlClient.fitsSingleTextMessage(fullCard.text)) {
                    telegramControlClient.editMessageWithButtons(
                        chatId = chatId,
                        messageId = sourceMessageId,
                        text = fullCard.text,
                        entities = fullCard.telegramEntities,
                        buttons = buttons,
                    )

                    textViewMessageIds.remove(emailKey)
                } else {
                    val newMessageIds =
                        telegramControlClient.sendLongMessageWithButtons(
                            chatId = chatId,
                            text = fullCard.text,
                            entities = fullCard.telegramEntities,
                            buttons = buttons,
                        )

                    textViewMessageIds[emailKey] = ActiveView(newMessageIds)
                    deleteMessageSafely(chatId, sourceMessageId)
                }
            } catch (exception: Exception) {
                outboxRepository.markSummaryReady(
                    accountKey = accountKey,
                    uidValidity = expectedUidValidity,
                    uid = uid,
                    telegramMessageId = sourceMessageId,
                )

                throw exception
            }
        }

        logger.info(
            "Displayed text view for email UID {} from mailbox {}",
            uid,
            account.username,
        )
    }

    suspend fun returnToSummary(
        account: MailAccountConfig,
        expectedUidValidity: Long,
        uid: Long,
        sourceMessageId: Long,
        // Чат, где нажали кнопку: личный или группа ящика
        chatId: Long = account.ownerChatId,
    ) {
        if (!allowChatActions(account, expectedUidValidity, uid)) return
        val message = loadEmailOrNotify(
            account = account,
            expectedUidValidity = expectedUidValidity,
            uid = uid,
            chatId = chatId,
        ) ?: return

        val t = texts(account)
        val code = verificationCode(account, message.subject, message.body)
        val summaryCard = formatNotification(
            account = account,
            message = message,
            t = t,
            code = code,
            vip = isVipSender(account, message.senderAddress ?: message.from),
        )

        val buttons = forChat(
            summaryButtons(
                account = account,
                message = message,
                uidValidity = expectedUidValidity,
                uid = uid,
                t = t,
                code = code,
            ),
            chatId = chatId,
            account = account,
            uidValidity = expectedUidValidity,
            uid = uid,
        )

        val emailKey = interactiveEmailKey(
            account = account,
            uidValidity = expectedUidValidity,
            uid = uid,
        )
        val accountKey = buildAccountKey(account)

        navigationMutex.withLock {
            val longViewMessageIds = textViewMessageIds.remove(emailKey)?.messageIds

            if (longViewMessageIds == null) {
                telegramControlClient.editMessageWithButtons(
                    chatId = chatId,
                    messageId = sourceMessageId,
                    text = summaryCard.text,
                    entities = summaryCard.telegramEntities,
                    buttons = buttons,
                )

                val stateUpdated =
                    outboxRepository.markSummaryReady(
                        accountKey = accountKey,
                        uidValidity = expectedUidValidity,
                        uid = uid,
                        telegramMessageId = sourceMessageId,
                    )

                if (!stateUpdated) {
                    logger.warn(
                        "Failed to persist summary view for email UID {}",
                        uid,
                    )
                }
            } else {
                val summaryMessageId =
                    telegramControlClient.sendMessageWithButtons(
                        chatId = chatId,
                        text = summaryCard.text,
                        entities = summaryCard.telegramEntities,
                        buttons = buttons,
                    )

                buildSet {
                    add(sourceMessageId)
                    addAll(longViewMessageIds)
                }.forEach { messageId ->
                    deleteMessageSafely(chatId, messageId)
                }

                val stateUpdated =
                    outboxRepository.markSummaryReady(
                        accountKey = accountKey,
                        uidValidity = expectedUidValidity,
                        uid = uid,
                        telegramMessageId = summaryMessageId,
                    )

                if (!stateUpdated) {
                    logger.warn(
                        "Failed to persist summary view for email UID {}",
                        uid,
                    )
                }
            }
        }

        logger.info(
            "Returned email UID {} from mailbox {} to summary view",
            uid,
            account.username,
        )
    }

    /** Отмечает письмо прочитанным в ящике. false - письмо не найдено. */
    suspend fun markAsRead(
        account: MailAccountConfig,
        expectedUidValidity: Long,
        uid: Long,
    ): Boolean {
        if (account.isForward) return false
        val marked = imapClient.markSeen(
            account = account,
            expectedUidValidity = expectedUidValidity,
            uid = uid,
        )

        logger.info(
            "Mark as read for email UID {} from mailbox {}: {}",
            uid,
            account.username,
            if (marked) "done" else "not found",
        )
        return marked
    }

    suspend fun sendAttachments(
        account: MailAccountConfig,
        expectedUidValidity: Long,
        uid: Long,
        // Чат, где нажали кнопку: личный или группа ящика
        chatId: Long = account.ownerChatId,
    ) {
        if (!allowChatActions(account, expectedUidValidity, uid)) return
        val message = loadEmailOrNotify(
            account = account,
            expectedUidValidity = expectedUidValidity,
            uid = uid,
            chatId = chatId,
        ) ?: return

        val t = texts(account)
        if (
            message.attachments.isEmpty() &&
            message.skippedAttachments.isEmpty()
        ) {
            telegramControlClient.sendMessage(
                chatId = chatId,
                text = t.noAttachments,
            )
            return
        }

        val attachmentTotal = message.attachments.size

        val statusMessageId = if (attachmentTotal > 0) {
            try {
                telegramControlClient.sendMessage(
                    chatId = chatId,
                    text = t.sendingAttachments(0, attachmentTotal),
                )
            } catch (exception: CancellationException) {
                throw exception
            } catch (exception: Exception) {
                logger.debug(
                    "Failed to display attachment progress for email UID {}",
                    uid,
                )
                null
            }
        } else {
            null
        }

        try {
            message.attachments.forEachIndexed { index, attachment ->
                val startedAt = System.currentTimeMillis()

                telegramMediaClient.sendAttachment(
                    chatId = chatId,
                    attachment = attachment,
                )

                statusMessageId?.let { messageId ->
                    editMessageSafely(
                        chatId = chatId,
                        messageId = messageId,
                        text = t.sendingAttachments(index + 1, attachmentTotal),
                    )
                }

                logger.info(
                    "Sent attachment {} of email UID {} in {} ms",
                    attachment.fileName,
                    uid,
                    System.currentTimeMillis() - startedAt,
                )
            }

            if (message.skippedAttachments.isNotEmpty()) {
                telegramControlClient.sendLongMessage(
                    chatId = chatId,
                    text = formatSkippedAttachments(
                        account = account,
                        message = message,
                        t = t,
                    ),
                )
            }

            statusMessageId?.let { messageId ->
                editMessageSafely(
                    chatId = chatId,
                    messageId = messageId,
                    text = t.attachmentsSent(attachmentTotal),
                )

                delay(1_500)
                deleteMessageSafely(chatId, messageId)
            }

            logger.info(
                "Displayed attachments for email UID {} from mailbox {}: {} file(s)",
                uid,
                account.username,
                message.attachments.size,
            )
        } catch (exception: CancellationException) {
            throw exception
        } catch (exception: Exception) {
            statusMessageId?.let { messageId ->
                editMessageSafely(
                    chatId = chatId,
                    messageId = messageId,
                    text = t.attachmentsFailed,
                )
            }

            throw exception
        }
    }

    private suspend fun loadEmailOrNotify(
        account: MailAccountConfig,
        expectedUidValidity: Long,
        uid: Long,
        // Чат, где нажали кнопку: личный или группа ящика
        chatId: Long = account.ownerChatId,
    ): EmailSummary? {
        val message = contentLoader.get(
            account = account,
            uidValidity = expectedUidValidity,
            uid = uid,
        )

        if (message != null) {
            return message
        }

        telegramControlClient.sendMessage(
            chatId = chatId,
            text = texts(account).cannotOpenEmail,
        )

        return null
    }

    private suspend fun processAccountWithRetry(
        account: MailAccountConfig,
    ) {
        val maximumAttempts = 3

        for (attempt in 1..maximumAttempts) {
            try {
                processAccountInternal(
                    account = account,
                    idleInbox = null,
                )
                return
            } catch (exception: CancellationException) {
                throw exception
            } catch (exception: MessagingException) {
                if (attempt == maximumAttempts) {
                    throw exception
                }
                delay(attempt * 2_000L)
            }
        }
    }

    private suspend fun processAccountInternal(
        account: MailAccountConfig,
        idleInbox: IMAPFolder?,
    ) {
        val accountKey = buildAccountKey(account)
        val state = stateRepository.find(accountKey)

        if (state == null) {
            initializeAccount(
                account = account,
                accountKey = accountKey,
                idleInbox = idleInbox,
            )
            return
        }

        val batch = if (idleInbox != null) {
            imapClient.fetchAfterUid(
                account = account,
                inbox = idleInbox,
                afterUid = state.lastUid,
                limit = 100,
            )
        } else {
            imapClient.fetchAfterUid(
                account = account,
                afterUid = state.lastUid,
                limit = 100,
            )
        }

        if (batch.uidValidity != state.uidValidity) {
            stateRepository.save(
                accountKey = accountKey,
                uidValidity = batch.uidValidity,
                lastUid = batch.latestUid,
            )

            scope.launch {
                runCatching {
                    telegramControlClient.sendMessage(
                        chatId = account.ownerChatId,
                        text = texts(account).uidValidityChanged(account.name, account.username),
                    )
                }
            }
            return
        }

        val accountCode =
            MailViewCallbackCodec.accountCode(account)

        var lastScheduledUid = state.lastUid

        // Фильтры берем из реестра: их могли изменить в приложении после запуска слежения.
        // Фильтры по отправителям и словам работают только на платном тарифе (на Free они сохранены, но не действуют)
        val currentAccount = registry.findByKey(accountKey) ?: account
        val ownerPlan = runCatching { plan(account.ownerChatId) }.getOrDefault(Plan.BUSINESS)
        val filters = if (ownerPlan.hasProFeatures) {
            currentAccount.filters
        } else {
            currentAccount.filters.copy(
                blockedSenders = emptyList(),
                blockedSubjectWords = emptyList(),
                allowedSenders = emptyList(),
                vipSenders = emptyList(),
            )
        }
        val overLimit = runCatching { isOverLimit(currentAccount) }.getOrDefault(false)

        for (message in batch.messages.sortedBy { item -> item.uid }) {
            if (message.uid <= lastScheduledUid) {
                continue
            }

            logDeliveryTiming(
                account = account,
                message = message,
            )

            val skipReason = if (overLimit) {
                MailFilterReason.OVER_LIMIT
            } else {
                MailFilterEngine.check(
                    filters = filters,
                    senderAddress = message.senderAddress,
                    subject = message.subject,
                    isBulk = message.isBulk,
                )
            }

            if (skipReason != null) {
                // Письмо отфильтровано: сдвигаем позицию, чтобы не вернуться к нему позже
                lastScheduledUid = message.uid
                stateRepository.save(
                    accountKey = accountKey,
                    uidValidity = batch.uidValidity,
                    lastUid = lastScheduledUid,
                )
                logger.info(
                    "Skipped email UID {} from mailbox {}: filter {}",
                    message.uid,
                    account.username,
                    skipReason,
                )
                continue
            }

            // Важный отправитель - сразу, без ожидания сводки
            val deliverAt = if (MailFilterEngine.isVip(filters, message.senderAddress)) {
                null
            } else {
                runCatching { notificationSettings(account.ownerChatId) }
                    .getOrNull()
                    ?.let { settings -> NotificationSchedule.nextDigestAt(settings, clock()) }
            }

            val inserted = outboxRepository.enqueue(
                deliverAt = deliverAt ?: clock(),
                accountKey = accountKey,
                accountCode = accountCode,
                uidValidity = batch.uidValidity,
                uid = message.uid,
                emailMetadata = MailOutboxEmailMetadata(
                    from = message.from,
                    subject = message.subject,
                    sentAt = message.sentAt,
                    receivedAt = message.receivedAt,
                ),
            )

            lastScheduledUid = message.uid

            stateRepository.save(
                accountKey = accountKey,
                uidValidity = batch.uidValidity,
                lastUid = lastScheduledUid,
            )

            contentLoader.prefetch(
                account = account,
                uidValidity = batch.uidValidity,
                uid = message.uid,
            )

            if (inserted) {
                logger.info(
                    "Enqueued notification for email UID {} from mailbox {}",
                    message.uid,
                    account.username,
                )
            } else {
                logger.debug(
                    "Notification for email UID {} from mailbox {} " + "already exists in outbox",
                    message.uid,
                    account.username,
                )
            }
        }
    }

    private suspend fun <T> withAccountProcessingLock(
        account: MailAccountConfig,
        block: suspend () -> T,
    ): T {
        val accountKey = buildAccountKey(account)
        val mutex = accountProcessingLocks.computeIfAbsent(accountKey) {
            Mutex()
        }

        return mutex.withLock {
            block()
        }
    }

    private suspend fun initializeAccount(
        account: MailAccountConfig,
        accountKey: String,
        idleInbox: IMAPFolder?,
    ) {
        val cursor = if (idleInbox != null) {
            imapClient.fetchCursor(idleInbox)
        } else {
            imapClient.fetchCursor(account)
        }

        stateRepository.save(
            accountKey = accountKey,
            uidValidity = cursor.uidValidity,
            lastUid = cursor.latestUid,
        )

        scope.launch {
            runCatching {
                telegramControlClient.sendMessage(
                    chatId = account.ownerChatId,
                    text = texts(account).mailboxConnected(account.name, account.username),
                )
            }
        }

        logger.info(
            "Initialized mailbox {} at UID {}",
            account.username,
            cursor.latestUid,
        )
    }

    private suspend fun texts(account: MailAccountConfig): Texts =
        runCatching { language(account.ownerChatId) }.getOrDefault(Lang.RU).texts

    // Код подтверждения из письма: только на платном тарифе
    private suspend fun verificationCode(account: MailAccountConfig, subject: String?, body: String?): String? {
        val ownerPlan = runCatching { plan(account.ownerChatId) }.getOrDefault(Plan.FREE)
        if (!ownerPlan.hasProFeatures) return null
        return OtpExtractor.find(subject, body)
    }

    private fun copyCodeButton(code: String?, t: Texts): TelegramInlineButton? =
        code?.let { value -> TelegramInlineButton(text = t.billing.buttonCopyCode, copyText = value) }

    private fun button(
        text: String,
        action: MailViewAction,
        account: MailAccountConfig,
        uidValidity: Long,
        uid: Long,
    ) = TelegramInlineButton(
        text = if (action == MailViewAction.TEXT) "📄 $text" else text,
        callbackData = MailViewCallbackCodec.encode(
            action = action,
            account = account,
            uidValidity = uidValidity,
            uid = uid,
        ),
    )

    // Пока письмо не загружено целиком, число вложений неизвестно
    private fun pendingSummaryButtons(
        account: MailAccountConfig,
        uidValidity: Long,
        uid: Long,
        t: Texts,
        code: String? = null,
    ): List<TelegramInlineButton> = listOfNotNull(
        copyCodeButton(code, t),
        button(t.buttonText, MailViewAction.TEXT, account, uidValidity, uid),
        button(t.buttonAttachments, MailViewAction.ATTACHMENTS, account, uidValidity, uid),
        replyButton(account, uidValidity, uid, t),
        readButton(account, uidValidity, uid, t),
    )

    // Ответить на письмо: следующий текст пользователя уйдет ответом с его ящика
    private fun replyButton(
        account: MailAccountConfig,
        uidValidity: Long,
        uid: Long,
        t: Texts,
    ): TelegramInlineButton? =
        if (replyEnabled && !account.isForward) button(t.buttonReply, MailViewAction.REPLY, account, uidValidity, uid) else null

    // Пометить прочитанным: у ящика-пересылки нет доступа к почте, кнопки нет
    private fun readButton(
        account: MailAccountConfig,
        uidValidity: Long,
        uid: Long,
        t: Texts,
    ): TelegramInlineButton? =
        if (account.isForward) null else button(t.buttonRead, MailViewAction.READ, account, uidValidity, uid)

    private fun summaryButtons(
        account: MailAccountConfig,
        message: EmailSummary,
        uidValidity: Long,
        uid: Long,
        t: Texts,
        code: String? = null,
    ): List<TelegramInlineButton> {
        val attachmentCount = attachmentCount(message)
        return listOfNotNull(
            copyCodeButton(code, t),
            button(t.buttonText, MailViewAction.TEXT, account, uidValidity, uid),
            if (attachmentCount > 0) {
                button(t.buttonAttachmentsCount(attachmentCount), MailViewAction.ATTACHMENTS, account, uidValidity, uid)
            } else {
                null
            },
            replyButton(account, uidValidity, uid, t),
            readButton(account, uidValidity, uid, t),
            message.unsubscribe?.let { button(t.buttonUnsubscribe, MailViewAction.UNSUBSCRIBE, account, uidValidity, uid) },
        )
    }

    enum class UnsubscribeOutcome { DONE, PAGE_SENT, FAILED, NOT_AVAILABLE, PRO_REQUIRED, GONE }

    /**
     * Отписка от рассылки: в один клик (POST по RFC 8058), если рассылка это умеет;
     * иначе бот присылает кнопку со страницей отписки. Только на платном тарифе.
     */
    suspend fun unsubscribe(
        account: MailAccountConfig,
        expectedUidValidity: Long,
        uid: Long,
        chatId: Long = account.ownerChatId,
    ): UnsubscribeOutcome {
        if (!runCatching { plan(account.ownerChatId) }.getOrDefault(Plan.FREE).hasProFeatures) {
            return UnsubscribeOutcome.PRO_REQUIRED
        }
        val message = contentLoader.get(account, expectedUidValidity, uid) ?: return UnsubscribeOutcome.GONE
        val link = message.unsubscribe ?: return UnsubscribeOutcome.NOT_AVAILABLE
        val t = texts(account)
        if (link.oneClick && unsubscribeService.oneClick(link.url)) {
            logger.info("Unsubscribed from {} for mailbox {}", message.senderAddress, account.username)
            return UnsubscribeOutcome.DONE
        }
        // Рассылка отписывает только на своей странице (или не приняла запрос): даем ссылку
        return try {
            telegramControlClient.sendMessageWithButtons(
                chatId = chatId,
                text = t.unsubscribePage(message.from),
                buttons = listOf(TelegramInlineButton(text = t.buttonUnsubscribePage, url = link.url)),
            )
            UnsubscribeOutcome.PAGE_SENT
        } catch (exception: CancellationException) {
            throw exception
        } catch (exception: Exception) {
            UnsubscribeOutcome.FAILED
        }
    }

    private fun textViewButtons(
        account: MailAccountConfig,
        message: EmailSummary,
        uidValidity: Long,
        uid: Long,
        t: Texts,
    ): List<TelegramInlineButton> {
        val attachmentCount = attachmentCount(message)
        return listOfNotNull(
            button(t.buttonBack, MailViewAction.BACK, account, uidValidity, uid),
            if (attachmentCount > 0) {
                button(t.buttonAttachmentsCount(attachmentCount), MailViewAction.ATTACHMENTS, account, uidValidity, uid)
            } else {
                null
            },
            replyButton(account, uidValidity, uid, t),
            readButton(account, uidValidity, uid, t),
        )
    }

    private fun formatPendingNotification(
        account: MailAccountConfig,
        metadata: MailOutboxEmailMetadata,
        privacy: CardPrivacy,
        t: Texts,
        code: String? = null,
        vip: Boolean = false,
    ): MailCard = mailCard(
        t = t,
        mailbox = account.name,
        recipient = account.username,
        privacy = privacy,
        risks = MailChecks.sender(metadata.from),
        sender = displaySender(metadata.from, t),
        subject = displaySubject(metadata.subject, t),
        date = formatMessageDate(metadata.sentAt, metadata.receivedAt, t),
        files = null,
        code = code,
        vip = vip,
    )

    private fun formatNotification(
        account: MailAccountConfig,
        message: EmailSummary,
        t: Texts,
        code: String? = null,
        vip: Boolean = false,
        privacy: CardPrivacy = CardPrivacy.FULL,
    ): MailCard = mailCard(
        t = t,
        mailbox = account.name,
        recipient = account.username,
        privacy = privacy,
        risks = message.risks + MailChecks.sender(message.from),
        sender = displaySender(message.from, t),
        subject = displaySubject(message.subject, t),
        date = formatMessageDate(message.sentAt, message.receivedAt, t),
        files = attachmentCount(message),
        code = code,
        vip = vip,
    )

    private fun formatFullMessage(
        account: MailAccountConfig,
        message: EmailSummary,
        t: Texts,
    ): MailCard {
        val header = formatNotification(account, message, t)
        val text = buildString {
            appendLine(header.text)
            appendLine()
            append(message.body?.takeIf { it.isNotBlank() } ?: t.noBody)
            if (attachmentCount(message) > 0) {
                appendLine()
                appendLine()
                appendAttachmentOverview(message, t)
            }
        }.trimEnd()
        return header.copy(text = text)
    }

    private fun StringBuilder.appendAttachmentOverview(
        message: EmailSummary,
        t: Texts,
    ) {
        val attachmentNames = message.attachments.map { attachment -> attachment.fileName } +
            message.skippedAttachments.map { attachment -> attachment.fileName }

        if (attachmentNames.isEmpty()) {
            append("${t.labelAttachments}: ${t.attachmentsNone}")
            return
        }

        appendLine("${t.labelAttachments}: ${t.attachmentCount(attachmentNames.size)}")

        attachmentNames.forEachIndexed { index, fileName ->
            append("${index + 1}. $fileName (${fileExtensionLabel(fileName, t)})")
            if (index < attachmentNames.lastIndex) {
                appendLine()
            }
        }
    }

    private fun attachmentCount(
        message: EmailSummary,
    ): Int {
        return message.attachments.size +
                message.skippedAttachments.size
    }

    private fun formatMessageDate(
        sentAt: Instant?,
        receivedAt: Instant?,
        t: Texts,
    ): String {
        return (sentAt ?: receivedAt)
            ?.let(dateFormatter::format)
            ?: t.dateUnknown
    }

    // IMAP-клиент подставляет служебные заглушки вместо пустых темы и отправителя
    private fun displaySubject(subject: String, t: Texts): String =
        if (subject == ImapMailClient.NO_SUBJECT) t.noSubject else subject

    private fun displaySender(from: String, t: Texts): String =
        if (from == ImapMailClient.UNKNOWN_SENDER) t.unknownSender else from

    private fun fileExtensionLabel(
        fileName: String,
        t: Texts,
    ): String {
        val extension = fileName
            .substringAfterLast('.', missingDelimiterValue = "")
            .trim()
            .takeIf { value ->
                value.isNotBlank() &&
                        value.length <= 15 && value.none(Char::isWhitespace)
            }

        return extension
            ?.let { value -> ".${value.lowercase()}" }
            ?: t.noExtension
    }

    private fun formatSkippedAttachments(
        account: MailAccountConfig,
        message: EmailSummary,
        t: Texts,
    ): String {
        return buildString {
            appendLine(t.skippedTitle)
            appendLine()
            appendLine("${t.labelMailbox}: ${account.name}")
            appendLine("${t.labelSubject}: ${displaySubject(message.subject, t)}")
            appendLine()

            message.skippedAttachments.forEachIndexed { index, attachment ->
                append("${index + 1}. ${attachment.fileName}: ${t.skipReason(attachment.reason)}")
                if (index < message.skippedAttachments.lastIndex) {
                    appendLine()
                }
            }
        }
    }

    private suspend fun editMessageSafely(
        chatId: Long,
        messageId: Long,
        text: String,
    ) {
        try {
            telegramControlClient.editMessage(
                chatId = chatId,
                messageId = messageId,
                text = text,
            )
        } catch (exception: CancellationException) {
            throw exception
        } catch (exception: Exception) {
            logger.debug(
                "Failed to edit Telegram status message {}: {}",
                messageId,
                exception.javaClass.simpleName,
            )
        }
    }

    private suspend fun deleteMessageSafely(
        chatId: Long,
        messageId: Long,
    ) {
        try {
            telegramControlClient.deleteMessage(
                chatId = chatId,
                messageId = messageId,
            )
        } catch (exception: TelegramApiException) {
            val harmless = exception.description.contains(
                other = "message to delete not found",
                ignoreCase = true,
            )

            if (!harmless) {
                logger.warn(
                    "Failed to delete Telegram message {}: TelegramApiException",
                    messageId,
                )
            }
        } catch (exception: Exception) {
            logger.warn(
                "Failed to delete Telegram message {}: {}",
                messageId,
                exception.javaClass.simpleName,
            )
        }
    }

    private fun logDeliveryTiming(
        account: MailAccountConfig,
        message: EmailSummary,
    ) {
        val detectedAt = Instant.now()
        val transportSeconds = if (
            message.sentAt != null &&
            message.receivedAt != null
        ) {
            Duration.between(
                message.sentAt,
                message.receivedAt,
            )
                .seconds
                .coerceAtLeast(0)
        } else {
            null
        }

        val detectionSeconds = message.receivedAt
            ?.let { receivedAt ->
                Duration.between(receivedAt, detectedAt)
                    .seconds
                    .coerceAtLeast(0)
            }

        logger.info(
            "Email UID {} from mailbox {}: mail transport delay={} s, " + "bot detection delay={} s",
            message.uid,
            account.username,
            transportSeconds?.toString() ?: "unknown",
            detectionSeconds?.toString() ?: "unknown",
        )
    }

    private fun interactiveEmailKey(
        account: MailAccountConfig,
        uidValidity: Long,
        uid: Long,
    ): String {
        return "${MailViewCallbackCodec.accountCode(account)}:$uidValidity:$uid"
    }

    private fun buildAccountKey(
        account: MailAccountConfig,
    ): String {
        return MailAccountKeys.accountKey(account)
    }

    override fun close() {
        scope.cancel()
    }

    private companion object {
        // Карточки сводки уходят подряд: звук только у первой
        val DIGEST_BATCH_WINDOW: Duration = Duration.ofMinutes(2)
    }
}

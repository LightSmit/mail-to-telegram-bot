package io.github.lightsmit.service

import io.github.lightsmit.billing.GrantTerm
import io.github.lightsmit.billing.Plan
import io.github.lightsmit.billing.Subscription
import io.github.lightsmit.billing.SubscriptionService
import io.github.lightsmit.billing.SubscriptionSource
import io.github.lightsmit.billing.TrialAccess
import io.github.lightsmit.i18n.Lang
import io.github.lightsmit.storage.AnalyticsRepository
import io.github.lightsmit.storage.AnalyticsReport
import io.github.lightsmit.storage.BroadcastRepository
import io.github.lightsmit.storage.BroadcastCampaignRow
import io.github.lightsmit.storage.BroadcastTemplateRow
import io.github.lightsmit.storage.StoredBroadcast
import io.github.lightsmit.storage.PendingBroadcast
import io.github.lightsmit.storage.BotUserInfo
import io.github.lightsmit.storage.BotUserRepository
import io.github.lightsmit.storage.FunnelEvent
import io.github.lightsmit.storage.MailAccountRepository
import io.github.lightsmit.storage.MailNotificationOutboxRepository
import io.github.lightsmit.storage.MailOutboxOperation
import io.github.lightsmit.storage.MailOutboxStatus
import io.github.lightsmit.telegram.TelegramClient
import io.github.lightsmit.telegram.TelegramApiException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable
import java.util.concurrent.atomic.AtomicBoolean
import org.slf4j.LoggerFactory
import java.time.Duration
import java.time.Instant

// --- Данные админ-панели (уходят в приложение как JSON). Время - миллисекунды UTC ---

@Serializable
data class AdminEventDto(
    val userId: Long,
    val name: String,
    val step: String,
    val title: String,
    val detail: String? = null,
    val at: Long,
)

@Serializable
data class AdminOverviewDto(
    val days: Int,
    val usersTotal: Long,
    val usersNew: Long,
    val usersActiveWeek: Long,
    val usersBlocked: Long,
    // Воронка новых за период: сколько пришло и сколько подключили ящик
    val cohort: Int,
    val cohortConnected: Int,
    val paid: Int,
    val trials: Int,
    val revenue30: Long,
    val revenueTotal: Long,
    val billingEnabled: Boolean,
    val mailboxes: Int,
    val mailboxesOk: Int,
    val mailboxesError: Int,
    val mailboxesConnecting: Int,
    val sentDay: Long,
    val sentWeek: Long,
    val deadWeek: Long,
    val queued: Long,
    val stuck: Int,
    val stuckWithError: Int,
    val uptimeMillis: Long,
    val lastBackupAt: Long? = null,
    val events: List<AdminEventDto>,
)

@Serializable
data class AdminUserItemDto(
    val id: Long,
    val name: String,
    val username: String? = null,
    val plan: String,
    val trial: Boolean,
    val mailboxes: Int,
    val mailboxErrors: Int,
    val lastSeenAt: Long,
    val firstSeenAt: Long? = null,
    val blocked: Boolean,
    val admin: Boolean,
)

@Serializable
data class AdminUsersDto(
    val total: Int,
    val counts: Map<String, Int>,
    val items: List<AdminUserItemDto>,
)

@Serializable
data class AdminMailboxDto(
    val id: Long,
    val email: String,
    val host: String,
    val forward: Boolean,
    val status: String,
    val problem: String? = null,
    val paused: Boolean,
)

@Serializable
data class AdminPaymentDto(
    val amount: Int,
    val offer: String,
    val at: Long,
)

@Serializable
data class AdminUserCardDto(
    val id: Long,
    val name: String,
    val username: String? = null,
    val firstSeenAt: Long? = null,
    val lastSeenAt: Long? = null,
    val blocked: Boolean,
    val admin: Boolean,
    val language: String,
    val plan: String,
    val source: String? = null,
    val expiresAt: Long? = null,
    val lifetime: Boolean,
    val recurring: Boolean,
    val renewalCancelled: Boolean,
    // Для старых версий панели флаг означает, что действие разрешено.
    val trialRecord: Boolean,
    val trialAccess: String,
    val trialDays: Int,
    val lastPayment: AdminPaymentDto? = null,
    val startSource: String? = null,
    val mailboxes: List<AdminMailboxDto>,
    val funnel: List<AdminEventDto>,
)

@Serializable
data class AdminCountDto(val key: String, val title: String, val count: Int)

@Serializable
data class AdminStuckDto(
    val userId: Long,
    val name: String,
    val startedAt: Long,
    val source: String? = null,
    val lastStep: String,
    val error: String? = null,
)

@Serializable
data class AdminFunnelDto(
    val days: Int,
    val source: String? = null,
    val users: Int,
    val steps: List<AdminCountDto>,
    val sources: Map<String, Int>,
    val providers: Map<String, Int>,
    val errors: Map<String, Int>,
    val stuck: List<AdminStuckDto>,
)

@Serializable
data class AdminBrokenMailboxDto(
    val accountId: Long,
    val ownerId: Long,
    val ownerName: String,
    val email: String,
    val host: String,
    val problem: String? = null,
)

@Serializable
data class AdminSystemDto(
    val mailboxes: Int,
    val mailboxesOk: Int,
    val mailboxesError: Int,
    val mailboxesConnecting: Int,
    val forwardMailboxes: Int,
    val broken: List<AdminBrokenMailboxDto>,
    // Почтовые серверы: сколько ящиков на каждом
    val hosts: Map<String, Int>,
    val sentDay: Long,
    val sentWeek: Long,
    val deadWeek: Long,
    val queued: Long,
    val uptimeMillis: Long,
    val lastBackupAt: Long? = null,
    val lastBackupBytes: Long? = null,
    val usersBlocked: Long,
)

@Serializable
data class AdminSubscriptionDto(
    val userId: Long,
    val name: String,
    val plan: String,
    val source: String,
    val expiresAt: Long? = null,
    val recurring: Boolean,
)

@Serializable
data class AdminPaymentItemDto(
    val userId: Long,
    val name: String,
    val amount: Int,
    val offer: String,
    val at: Long,
    val refunded: Boolean,
)

@Serializable
data class AdminMoneyDto(
    val billingEnabled: Boolean,
    val revenue30: Long,
    val revenueTotal: Long,
    val pro: Int,
    val business: Int,
    val trials: Int,
    val lifetime: Int,
    val subscriptions: List<AdminSubscriptionDto>,
    val payments: List<AdminPaymentItemDto>,
)

@Serializable
data class AdminInviteDto(
    val message: String,
    val link: String? = null,
)

@Serializable
data class AdminAudienceDto(
    // Получателей в каждой аудитории (без заблокировавших бота)
    val counts: Map<String, Int>,
    val running: Boolean,
    val draftId: String?,
    val draftText: String?,
    val channelUrl: String,
    val preview: BroadcastPreviewDto? = null,
    val templates: List<BroadcastTemplateRow> = emptyList(),
    val history: List<BroadcastCampaignRow> = emptyList(),
)

@Serializable
data class BroadcastPreviewDto(
    val token: String,
    val audience: String,
    val button: String?,
    val draftId: String?,
    val plainText: String?,
    val scheduledAt: Long? = null,
)

@Serializable
data class BroadcastResultDto(
    val message: String,
    val success: Boolean,
    val previewToken: String? = null,
    val templateButton: String? = null,
    val savedTemplateId: String? = null,
)

/** Результат действия администратора: текст для уведомления и обновленная карточка. */
@Serializable
data class AdminActionDto(
    val message: String,
    val card: AdminUserCardDto? = null,
)

/**
 * Данные и действия админ-панели в приложении. Только чтение из существующих хранилищ
 * и те же операции, что у команд /grant, /revoke, /refund.
 */
class AdminPanelService(
    private val adminIds: Set<Long>,
    private val botUsers: BotUserRepository,
    private val accounts: MailAccountRepository,
    private val outbox: MailNotificationOutboxRepository,
    private val healthMonitor: MailboxHealthMonitor,
    private val backupService: BackupService,
    private val telegramClient: TelegramClient,
    private val subscriptions: SubscriptionService?,
    private val funnel: FunnelService?,
    private val deleteUserData: suspend (Long) -> Int,
    // Имя бота для ссылок-приглашений
    private val botUsername: suspend () -> String? = { null },
    // Где идет рассылка: она долгая, приложение получает ответ сразу
    private val scope: CoroutineScope? = null,
    private val startedAt: Instant = Instant.now(),
) {
    private val logger = LoggerFactory.getLogger(AdminPanelService::class.java)
    private val broadcastRunning = AtomicBoolean(false)
    private val campaigns by lazy { BroadcastRepository() }

    init {
        scope?.launch {
            var recovered = false
            while (true) {
                try {
                    if (!recovered) {
                        campaigns.interrupted()
                        recovered = true
                    }
                    val pending = campaigns.claim(System.currentTimeMillis())
                    if (pending != null) {
                        broadcastRunning.set(true)
                        try {
                            deliverCampaign(pending)
                        } catch (exception: CancellationException) {
                            throw exception
                        } catch (exception: Exception) {
                            campaigns.fail(pending.id)
                            logger.warn("Broadcast interrupted: {}", exception.javaClass.simpleName)
                        } finally {
                            broadcastRunning.set(false)
                        }
                    } else delay(2000)
                } catch (exception: CancellationException) {
                    throw exception
                } catch (exception: Exception) {
                    logger.warn("Broadcast queue unavailable: {}", exception.javaClass.simpleName)
                    delay(5000)
                }
            }
        }
    }

    fun isAdmin(userId: Long): Boolean = userId in adminIds

    suspend fun analytics(days: Int): AnalyticsReport = AnalyticsRepository().report(days, adminIds)

    suspend fun overview(days: Int = OVERVIEW_DAYS): AdminOverviewDto {
        val now = Instant.now()
        val since = now.minus(Duration.ofDays(days.toLong()))
        val day = now.minus(Duration.ofDays(1))
        val week = now.minus(Duration.ofDays(7))

        val allAccounts = accounts.findAll()
        val statuses = allAccounts.groupingBy { account -> healthMonitor.health(account.id).status }.eachCount()
        val report = funnel?.report(days)
        val stuck = funnel?.stuck(days).orEmpty()
        val billing = subscriptions?.stats()
        val events = funnel?.recentEvents(EVENTS_LIMIT).orEmpty()

        return AdminOverviewDto(
            days = days,
            usersTotal = botUsers.count(),
            usersNew = botUsers.countFirstSeenSince(since),
            usersActiveWeek = botUsers.countSeenSince(week),
            usersBlocked = botUsers.countBlocked(),
            cohort = report?.users ?: 0,
            cohortConnected = report?.steps?.get(FunnelStep.CONNECTED) ?: 0,
            paid = (billing?.pro ?: 0) + (billing?.business ?: 0),
            trials = billing?.trials ?: 0,
            revenue30 = billing?.revenue30Days ?: 0,
            revenueTotal = billing?.revenueTotal ?: 0,
            billingEnabled = subscriptions?.enabled == true,
            mailboxes = allAccounts.size,
            mailboxesOk = statuses[MailboxStatus.OK] ?: 0,
            mailboxesError = statuses[MailboxStatus.ERROR] ?: 0,
            mailboxesConnecting = statuses[MailboxStatus.CONNECTING] ?: 0,
            sentDay = outbox.countSince(MailOutboxOperation.SEND_NOTIFICATION, MailOutboxStatus.SENT, day),
            sentWeek = outbox.countSince(MailOutboxOperation.SEND_NOTIFICATION, MailOutboxStatus.SENT, week),
            deadWeek = outbox.countSince(MailOutboxOperation.SEND_NOTIFICATION, MailOutboxStatus.DEAD, week),
            queued = outbox.countByStatus(MailOutboxStatus.PENDING) + outbox.countByStatus(MailOutboxStatus.RETRY),
            stuck = stuck.size,
            stuckWithError = stuck.count { user -> user.error != null },
            uptimeMillis = Duration.between(startedAt, now).toMillis(),
            lastBackupAt = backupService.lastBackup?.createdAt?.toEpochMilli(),
            events = eventsDto(events),
        )
    }

    /**
     * Пользователи для списка: поиск по ID, @username и имени, фильтр.
     * filter: all, paid, free, nobox, errors.
     */
    suspend fun users(query: String?, filter: String?, limit: Int): AdminUsersDto {
        val now = Instant.now()
        val subs = subscriptions?.allSubscriptions().orEmpty()
        val byOwner = accounts.findAll().groupBy { account -> account.ownerChatId }

        val all = botUsers.all().map { user ->
            val owned = byOwner[user.userId].orEmpty()
            val subscription = subs[user.userId]?.takeIf { value -> value.isActive(now) }
            AdminUserItemDto(
                id = user.userId,
                name = displayName(user),
                username = user.username,
                plan = planOf(user.userId, subscription).name,
                trial = subscription?.source == SubscriptionSource.TRIAL,
                mailboxes = owned.size,
                mailboxErrors = owned.count { account -> healthMonitor.health(account.id).status == MailboxStatus.ERROR },
                lastSeenAt = user.lastSeenAt.toEpochMilli(),
                firstSeenAt = user.firstSeenAt?.toEpochMilli(),
                blocked = user.blocked,
                admin = isAdmin(user.userId),
            )
        }

        val tests: Map<String, (AdminUserItemDto) -> Boolean> = mapOf(
            "all" to { _ -> true },
            "paid" to { item -> item.plan != Plan.FREE.name && !item.trial && !item.admin },
            "free" to { item -> item.plan == Plan.FREE.name },
            "nobox" to { item -> item.mailboxes == 0 },
            "errors" to { item -> item.mailboxErrors > 0 },
        )
        val needle = query?.trim()?.removePrefix("@")?.lowercase()?.takeIf(String::isNotEmpty)
        val matching = if (needle == null) {
            all
        } else {
            all.filter { item ->
                item.id.toString().contains(needle) ||
                    item.username?.lowercase()?.contains(needle) == true ||
                    item.name.lowercase().contains(needle)
            }
        }
        val test = tests[filter] ?: tests.getValue("all")
        val filtered = matching.filter(test)
        return AdminUsersDto(
            total = filtered.size,
            counts = tests.mapValues { (_, predicate) -> matching.count(predicate) },
            items = filtered.take(limit.coerceIn(1, MAX_USERS)),
        )
    }

    suspend fun card(userId: Long): AdminUserCardDto? {
        val user = botUsers.find(userId)
        val owned = accounts.findAllByOwnerId(userId)
        if (user == null && owned.isEmpty()) return null

        val now = Instant.now()
        val access = subscriptions?.trialAccess(userId) ?: TrialAccess.DISABLED
        val stored = subscriptions?.subscription(userId)
        val active = stored?.takeIf { value -> value.isActive(now) }
        val events = funnel?.events(userId).orEmpty()
        val lang = botUsers.language(userId)
        val payment = subscriptions?.lastPayment(userId)

        return AdminUserCardDto(
            id = userId,
            name = user?.let(::displayName) ?: userId.toString(),
            username = user?.username,
            firstSeenAt = user?.firstSeenAt?.toEpochMilli(),
            lastSeenAt = user?.lastSeenAt?.toEpochMilli(),
            blocked = user?.blocked == true,
            admin = isAdmin(userId),
            language = lang.name.lowercase(),
            plan = planOf(userId, active).name,
            source = active?.source?.name,
            expiresAt = active?.expiresAt?.toEpochMilli(),
            lifetime = active?.lifetime == true || isAdmin(userId),
            recurring = active?.recurring == true,
            renewalCancelled = active?.renewalCancelled == true,
            trialRecord = access == TrialAccess.USED,
            trialAccess = access.name,
            trialDays = subscriptions?.config?.trialDays ?: 0,
            lastPayment = payment?.let { value ->
                AdminPaymentDto(amount = value.amount, offer = value.offer.name, at = value.createdAt.toEpochMilli())
            },
            startSource = events.firstOrNull { event -> event.step == FunnelStep.START.key }?.detail,
            mailboxes = owned.map { account ->
                val health = healthMonitor.health(account.id)
                AdminMailboxDto(
                    id = account.id,
                    email = account.username,
                    host = account.host,
                    forward = account.isForward,
                    status = health.status.name,
                    problem = health.problem?.text(lang.texts),
                    paused = account.filters.isPausedAt(),
                )
            },
            funnel = eventsDto(events),
        )
    }

    /** Выдать или продлить подписку; человек получает сообщение от бота. */
    suspend fun grant(userId: Long, planName: String, termSpec: String): AdminActionDto {
        val service = subscriptions ?: return AdminActionDto(BILLING_OFF)
        val plan = Plan.parse(planName)?.takeIf { value -> value != Plan.FREE }
            ?: return AdminActionDto("Неизвестный тариф: $planName")
        val term = GrantTerm.parse(termSpec) ?: return AdminActionDto("Не понял срок: $termSpec")
        if (isAdmin(userId)) return AdminActionDto("У админа всегда Business навсегда")

        val subscription = service.grant(userId, plan, term, SubscriptionSource.GRANT)
        notifyGranted(subscription)
        logger.info("Admin panel: {} granted to {} ({})", plan, userId, term.spec)
        return AdminActionDto("Выдано. Пользователь получил сообщение от бота.", card(userId))
    }

    /** Отозвать подписку; refund - еще и вернуть звезды за последнюю оплату. */
    suspend fun revoke(userId: Long, refund: Boolean): AdminActionDto {
        val service = subscriptions ?: return AdminActionDto(BILLING_OFF)
        val message = if (refund) {
            when (val result = service.refundLast(userId)) {
                SubscriptionService.RefundResult.NoPayment -> {
                    service.revoke(userId)
                    "Оплат для возврата нет. Подписка отозвана."
                }
                is SubscriptionService.RefundResult.Refunded -> "Подписка отозвана, ${result.payment.amount}⭐ возвращены."
                is SubscriptionService.RefundResult.Failed -> "Telegram не принял возврат ${result.payment.amount}⭐: ${result.reason}"
            }
        } else {
            val result = service.revoke(userId)
            when {
                !result.hadSubscription -> "Действующей подписки не было."
                result.renewalCancelled -> "Подписка отозвана, автопродление отменено."
                else -> "Подписка отозвана."
            }
        }
        logger.info("Admin panel: subscription of {} revoked (refund={})", userId, refund)
        return AdminActionDto(message, card(userId))
    }

    suspend fun resetTrial(userId: Long): AdminActionDto {
        val service = subscriptions ?: return AdminActionDto(BILLING_OFF)
        val message = if (service.resetTrial(userId)) {
            "Право на пробный Pro восстановлено. Пользователь сам выберет момент активации."
        } else {
            "Восстановление сейчас недоступно. Проверьте статус пробного Pro."
        }
        return AdminActionDto(message, card(userId))
    }

    suspend fun deleteData(userId: Long): AdminActionDto {
        if (isAdmin(userId)) return AdminActionDto("Данные админа отсюда не удаляются")
        val mailboxes = deleteUserData(userId)
        logger.info("Admin panel: data of user {} deleted ({} mailboxes)", userId, mailboxes)
        return AdminActionDto("Данные удалены, ящиков отключено: $mailboxes.")
    }

    suspend fun funnel(days: Int, source: String?): AdminFunnelDto {
        val service = funnel ?: return AdminFunnelDto(days, source, 0, emptyList(), emptyMap(), emptyMap(), emptyMap(), emptyList())
        val period = days.coerceIn(1, 365)
        val report = service.report(period, source?.takeIf(String::isNotBlank))
        val stuck = service.stuck(period)
            .filter { user -> source.isNullOrBlank() || user.source == source }
            .take(STUCK_LIMIT)
        val names = botUsers.displayNames(stuck.map(StuckUser::userId))
        return AdminFunnelDto(
            days = period,
            source = report.source,
            users = report.users,
            steps = FunnelStep.entries.map { step -> AdminCountDto(step.key, step.title, report.steps[step] ?: 0) },
            sources = report.sources,
            providers = report.providers,
            errors = report.errors,
            stuck = stuck.map { user ->
                AdminStuckDto(
                    userId = user.userId,
                    name = names[user.userId] ?: user.userId.toString(),
                    startedAt = user.startedAt.toEpochMilli(),
                    source = user.source,
                    lastStep = user.lastStep.title,
                    error = user.error,
                )
            },
        )
    }

    suspend fun system(): AdminSystemDto {
        val now = Instant.now()
        val day = now.minus(Duration.ofDays(1))
        val week = now.minus(Duration.ofDays(7))
        val all = accounts.findAll()
        val health = all.associate { account -> account.id to healthMonitor.health(account.id) }
        val brokenAccounts = all.filter { account -> health[account.id]?.status == MailboxStatus.ERROR }
        val names = botUsers.displayNames(brokenAccounts.map { account -> account.ownerChatId }.toSet())
        val backup = backupService.lastBackup
        return AdminSystemDto(
            mailboxes = all.size,
            mailboxesOk = health.values.count { value -> value.status == MailboxStatus.OK },
            mailboxesError = brokenAccounts.size,
            mailboxesConnecting = health.values.count { value -> value.status == MailboxStatus.CONNECTING },
            forwardMailboxes = all.count { account -> account.isForward },
            broken = brokenAccounts.map { account ->
                AdminBrokenMailboxDto(
                    accountId = account.id,
                    ownerId = account.ownerChatId,
                    ownerName = names[account.ownerChatId] ?: account.ownerChatId.toString(),
                    email = account.username,
                    host = account.host,
                    problem = health[account.id]?.problem?.text(Lang.RU.texts),
                )
            },
            hosts = all.groupingBy { account -> if (account.isForward) "пересылка" else account.host }
                .eachCount().entries.sortedByDescending { entry -> entry.value }.associate { entry -> entry.key to entry.value },
            sentDay = outbox.countSince(MailOutboxOperation.SEND_NOTIFICATION, MailOutboxStatus.SENT, day),
            sentWeek = outbox.countSince(MailOutboxOperation.SEND_NOTIFICATION, MailOutboxStatus.SENT, week),
            deadWeek = outbox.countSince(MailOutboxOperation.SEND_NOTIFICATION, MailOutboxStatus.DEAD, week),
            queued = outbox.countByStatus(MailOutboxStatus.PENDING) + outbox.countByStatus(MailOutboxStatus.RETRY),
            uptimeMillis = Duration.between(startedAt, now).toMillis(),
            lastBackupAt = backup?.createdAt?.toEpochMilli(),
            lastBackupBytes = backup?.sizeBytes,
            usersBlocked = botUsers.countBlocked(),
        )
    }

    /** Бэкап базы сейчас: файл уходит админам в чат с ботом. */
    suspend fun backup(): AdminActionDto = try {
        val result = backupService.backupNow(notifyAdmins = true)
        AdminActionDto("Бэкап готов (${result.sizeBytes / 1024} КБ), файл отправлен в чат с ботом.")
    } catch (exception: CancellationException) {
        throw exception
    } catch (exception: Exception) {
        logger.warn("Admin panel backup failed: {}", exception.message)
        AdminActionDto("Бэкап не удался: ${exception.message ?: exception.javaClass.simpleName}")
    }

    suspend fun money(): AdminMoneyDto {
        val service = subscriptions
            ?: return AdminMoneyDto(false, 0, 0, 0, 0, 0, 0, emptyList(), emptyList())
        val stats = service.stats()
        val active = service.activeSubscriptions()
            .filter { subscription -> !isAdmin(subscription.userId) }
            .sortedWith(compareBy<Subscription> { value -> value.source == SubscriptionSource.TRIAL }.thenBy { value -> value.expiresAt ?: Instant.MAX })
        val payments = service.recentPayments(PAYMENTS_LIMIT)
        val names = botUsers.displayNames((active.map(Subscription::userId) + payments.map { payment -> payment.userId }).toSet())
        return AdminMoneyDto(
            billingEnabled = service.enabled,
            revenue30 = stats.revenue30Days,
            revenueTotal = stats.revenueTotal,
            pro = stats.pro,
            business = stats.business,
            trials = stats.trials,
            lifetime = stats.lifetime,
            subscriptions = active.map { subscription ->
                AdminSubscriptionDto(
                    userId = subscription.userId,
                    name = names[subscription.userId] ?: subscription.userId.toString(),
                    plan = subscription.plan.name,
                    source = subscription.source.name,
                    expiresAt = subscription.expiresAt?.toEpochMilli(),
                    recurring = subscription.recurring,
                )
            },
            payments = payments.map { payment ->
                AdminPaymentItemDto(
                    userId = payment.userId,
                    name = names[payment.userId] ?: payment.userId.toString(),
                    amount = payment.amount,
                    offer = payment.offer.name,
                    at = payment.createdAt.toEpochMilli(),
                    refunded = payment.refunded,
                )
            },
        )
    }

    /** Одноразовая ссылка с подпиской: кто первым откроет, тот получит. */
    suspend fun invite(adminId: Long, planName: String, termSpec: String): AdminInviteDto {
        val service = subscriptions ?: return AdminInviteDto(BILLING_OFF)
        val plan = Plan.parse(planName)?.takeIf { value -> value != Plan.FREE }
            ?: return AdminInviteDto("Неизвестный тариф: $planName")
        val term = GrantTerm.parse(termSpec) ?: return AdminInviteDto("Не понял срок: $termSpec")
        val username = runCatching { botUsername() }.getOrNull()
            ?: return AdminInviteDto("Не удалось узнать имя бота у Telegram. Попробуйте еще раз.")
        val invite = service.createInvite(plan, term, adminId)
        return AdminInviteDto(
            message = "Ссылка создана. Кто откроет ее первым и нажмет «Начать», получит подписку.",
            link = "https://t.me/$username?start=${invite.code}",
        )
    }

    /** Сколько человек в каждой аудитории рассылки. */
    suspend fun audiences(adminId: Long): AdminAudienceDto {
        require(isAdmin(adminId))
        val draft = broadcastDrafts.current(adminId)
        return AdminAudienceDto(
            counts = audienceGroups().mapValues { it.value.size },
            running = broadcastRunning.get(),
            draftId = draft?.id,
            draftText = draft?.content?.text,
            channelUrl = NEWS_CHANNEL_URL,
            preview = broadcastDrafts.lastPreview(adminId)?.let {
                val post = it.post
                BroadcastPreviewDto(
                    it.token, post.audience, post.button, post.draftId,
                    if (post.draftId == null) post.content.text else null, post.scheduledAt,
                )
            },
            templates = campaigns.templates(adminId),
            history = campaigns.history(adminId),
        )
    }

    suspend fun broadcast(
        adminId: Long, text: String, audience: String, test: Boolean,
        draftId: String? = null, channelButton: String? = null, previewToken: String? = null,
        scheduledAt: Long? = null, action: String? = null, templateId: String? = null, templateName: String? = null,
    ): BroadcastResultDto {
        fun fail(reason: String) = BroadcastResultDto(reason, false)
        if (!isAdmin(adminId)) return fail("Недостаточно прав")
        if (action == "loadTemplate") {
            val template = campaigns.template(adminId, templateId.orEmpty()) ?: return fail("Шаблон не найден")
            broadcastDrafts.save(adminId, BroadcastContent(template.text, template.entities))
            return BroadcastResultDto("Шаблон загружен", true, templateButton = template.button)
        }
        if (action == "deleteTemplate") return if (campaigns.deleteTemplate(adminId, templateId.orEmpty()))
            BroadcastResultDto("Шаблон удалён", true) else fail("Шаблон не найден")
        if (action == "cancel") return if (campaigns.cancel(adminId, templateId.orEmpty()))
            BroadcastResultDto("Рассылка отменена", true) else fail("Рассылка уже началась или не найдена")
        if (action != null && action != "saveTemplate") return fail("Неизвестное действие")
        if (audience !in BROADCAST_AUDIENCES) return fail("Неизвестная аудитория")
        val content = if (draftId == null) BroadcastContent(text.trim()) else {
            val draft = broadcastDrafts.current(adminId)
            if (draft == null || draft.id != draftId || draft.content.text != text) {
                return fail("Черновик изменился или истёк. Загрузите его заново.")
            }
            draft.content
        }
        if (content.text.isBlank()) return fail("Напишите текст рассылки")
        if (content.text.length > MAX_BROADCAST_LENGTH) return fail("Текст длиннее $MAX_BROADCAST_LENGTH символов")
        val label = channelButton?.trim()
        if (label != null && (label.length !in 1..64 || label.any { it.isISOControl() })) {
            return fail("Введите подпись кнопки от 1 до 64 символов в одну строку")
        }
        val stored = StoredBroadcast(content.text, content.entities, label)
        if (action == "saveTemplate") {
            val name = templateName?.trim().orEmpty()
            if (name.length !in 1..80 || name.any { it.isISOControl() }) return fail("Введите название шаблона (1–80 символов)")
            val saved = campaigns.saveTemplate(adminId, name, stored, templateId)
                ?: return fail("Шаблон не найден или достигнут лимит (50)")
            return BroadcastResultDto("Шаблон сохранён", true, savedTemplateId = saved)
        }
        val now = System.currentTimeMillis()
        if (scheduledAt != null && (scheduledAt <= now || scheduledAt > now + 30L * 86400 * 1000)) {
            return fail("Выберите время в будущем, не более чем на 30 дней")
        }
        val post = BroadcastPost(content, audience, label, draftId, scheduledAt)
        if (test) {
            return try {
                post.deliver(telegramClient, adminId)
                BroadcastResultDto("Проверьте сообщение в чате с ботом.", true, broadcastDrafts.tested(adminId, post))
            } catch (exception: CancellationException) {
                throw exception
            } catch (exception: Exception) {
                fail("Не удалось подтвердить отправку. Проверьте чат с ботом.")
            }
        }

        if (scope == null) return fail("Рассылка недоступна")
        val ids = audienceGroups()[audience].orEmpty()
        if (ids.isEmpty() && scheduledAt == null) return fail("В этой аудитории нет получателей")
        if (previewToken == null || !broadcastDrafts.consume(adminId, post, previewToken)) {
            return fail("Проверьте актуальную версию сообщения на себе.")
        }
        if (!campaigns.enqueue(previewToken, adminId, audience, stored, scheduledAt ?: now, now)) {
            return fail("Эта версия уже поставлена в очередь")
        }
        return BroadcastResultDto(
            if (scheduledAt == null) "Рассылка поставлена в очередь. Итог придёт в чат с ботом."
            else "Рассылка запланирована. Аудитория будет определена в момент отправки.", true,
        )
    }

    private suspend fun deliverCampaign(campaign: PendingBroadcast) {
        if (!isAdmin(campaign.admin)) {
            campaigns.fail(campaign.id)
            return
        }
        val post = BroadcastPost(BroadcastContent(campaign.content.text, campaign.content.entities), campaign.audience, campaign.content.button, null)
        val ids = audienceGroups()[campaign.audience].orEmpty()
        var delivered = 0
        var blocked = 0
        var failed = 0
        campaigns.progress(campaign.id, ids.size, delivered, blocked, failed)
        for (userId in ids) {
            // The account may have been deleted or blocked since the audience was resolved.
            val user = botUsers.find(userId)
            if (user == null || user.blocked) {
                blocked++
            } else {
                try {
                    post.deliver(telegramClient, userId)
                    delivered++
                } catch (exception: CancellationException) {
                    throw exception
                } catch (exception: TelegramApiException) {
                    if (exception.errorCode == 403) {
                        botUsers.markBlocked(userId)
                        blocked++
                    } else failed++
                } catch (exception: Exception) {
                    failed++
                }
            }
            campaigns.progress(campaign.id, ids.size, delivered, blocked, failed)
            delay(BROADCAST_PAUSE_MILLIS)
        }
        campaigns.progress(campaign.id, ids.size, delivered, blocked, failed, finished = true)
        val report = "доставлено $delivered, недоступны $blocked, ошибок $failed"
        logger.info("Broadcast {}: {}", campaign.id, report)
        try {
            telegramClient.sendMessage(chatId = campaign.admin, text = "📣 Рассылка завершена: $report.")
        } catch (exception: CancellationException) {
            throw exception
        } catch (_: Exception) {
            // History stays available even if the administrator cannot receive a notification.
        }
    }

    private suspend fun audienceGroups(): Map<String, List<Long>> {
        val now = Instant.now()
        val users = botUsers.all().filter { !it.blocked }
        val owners = accounts.findAll().map { it.ownerChatId }.toSet()
        val active = subscriptions?.allSubscriptions().orEmpty().filterValues { it.isActive(now) }
        val result = BROADCAST_AUDIENCES.associateWith { mutableListOf<Long>() }
        for (user in users) {
            val id = user.userId
            val sub = active[id]
            val admin = isAdmin(id)
            val lang = botUsers.language(id).name
            val groups = buildList {
                add("all")
                add(if (id in owners) "mailbox" else "nobox")
                if (!admin) {
                    if (sub?.source == SubscriptionSource.TRIAL) add("trial")
                    else if (sub != null) {
                        add("paid")
                        if (sub.plan == Plan.PRO) add("pro")
                        if (sub.plan == Plan.BUSINESS) add("business")
                    } else if (planOf(id, null) == Plan.FREE) {
                        add("free")
                        if (id in owners) add("freeMailbox")
                    }
                    add(if (!user.lastSeenAt.isBefore(now.minus(Duration.ofDays(7)))) "active7" else "inactive7")
                    if (user.firstSeenAt?.let { !it.isBefore(now.minus(Duration.ofDays(7))) } == true) add("new7")
                }
            }
            for (group in groups) {
                result[group]?.add(id)
                result["$group:$lang"]?.add(id)
            }
        }
        return result
    }

    private fun planOf(userId: Long, active: Subscription?): Plan = when {
        isAdmin(userId) -> Plan.BUSINESS
        subscriptions == null -> Plan.BUSINESS
        active != null -> active.plan
        subscriptions.enabled -> Plan.FREE
        else -> Plan.PRO
    }

    private suspend fun eventsDto(events: List<FunnelEvent>): List<AdminEventDto> {
        val names = botUsers.displayNames(events.map(FunnelEvent::userId).toSet())
        return events.map { event ->
            AdminEventDto(
                userId = event.userId,
                name = names[event.userId] ?: event.userId.toString(),
                step = event.step,
                title = FunnelStep.fromKey(event.step)?.title ?: event.step,
                detail = event.detail,
                at = event.at.toEpochMilli(),
            )
        }
    }

    private fun displayName(user: BotUserInfo): String =
        user.firstName?.takeIf(String::isNotBlank) ?: user.username?.let { name -> "@$name" } ?: user.userId.toString()

    private suspend fun notifyGranted(subscription: Subscription) {
        runCatching {
            val texts = botUsers.language(subscription.userId).texts
            telegramClient.sendMessage(
                chatId = subscription.userId,
                text = texts.billing.inviteActivated(subscription.plan, subscription.expiresAt),
            )
        }
    }

    private companion object {
        const val OVERVIEW_DAYS = 30
        const val EVENTS_LIMIT = 12
        const val MAX_USERS = 500
        const val BILLING_OFF = "Подписки не настроены"
        const val STUCK_LIMIT = 50
        const val PAYMENTS_LIMIT = 30
        const val MAX_BROADCAST_LENGTH = 4000
        const val BROADCAST_PAUSE_MILLIS = 50L
        val BROADCAST_AUDIENCES = listOf("all", "mailbox", "nobox", "paid", "trial", "free", "pro", "business",
            "freeMailbox", "active7", "inactive7", "new7").flatMap { listOf(it, "$it:RU", "$it:EN") }
    }
}

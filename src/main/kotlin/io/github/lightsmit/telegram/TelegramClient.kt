package io.github.lightsmit.telegram

import io.github.lightsmit.mail.EmailAttachment
import io.ktor.client.HttpClient
import io.ktor.client.engine.ProxyBuilder
import io.ktor.client.engine.okhttp.*
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.timeout
import io.ktor.client.request.forms.InputProvider
import io.ktor.client.request.forms.MultiPartFormDataContent
import io.ktor.client.request.forms.formData
import io.ktor.client.request.forms.submitForm
import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.Headers
import io.ktor.http.HttpHeaders
import io.ktor.http.Parameters
import io.ktor.http.Url
import io.ktor.utils.io.streams.asInput
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.io.buffered
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

class TelegramApiException(
    val description: String,
    val retryAfterSeconds: Int? = null,
    val errorCode: Int? = null,
    // Группа стала супергруппой: писать нужно в чат с этим ID
    val migrateToChatId: Long? = null,
) : RuntimeException(
    buildString {
        append("Telegram API")

        errorCode?.let { code ->
            append(" error ")
            append(code)
        }

        append(": ")
        append(description)
    },
)

class TelegramTransportException(
    operation: String,
    causeType: String,
    /**
     * true - запрос мог дойти до Telegram (ответ не пришел или оборвался), и сообщение,
     * возможно, уже доставлено. Повторять такую отправку - значит рисковать дублем.
     */
    val maybeDelivered: Boolean = false,
) : RuntimeException("Telegram $operation failed: $causeType" + if (maybeDelivered) " (delivery unknown)" else "")

/** Файл, загруженный в Telegram: file_id и сообщение, в котором он пришел. */
data class UploadedDocument(
    val fileId: String,
    val messageId: Long,
)

/** Кнопка под сообщением: ровно одно действие - callback, ссылка, копирование текста или Mini App. */
data class TelegramInlineButton(
    val text: String,
    val callbackData: String? = null,
    val url: String? = null,
    // Нажатие копирует этот текст в буфер обмена (например, код подтверждения)
    val copyText: String? = null,
    val webAppUrl: String? = null,
    val primary: Boolean = false,
)

class TelegramClient(
    token: String,
    proxyUrl: String? = null,
) : AutoCloseable {

    private val baseUrl = "https://api.telegram.org/bot$token"

    private val httpClient = HttpClient(OkHttp) {
        expectSuccess = false

        install(HttpTimeout) {
            connectTimeoutMillis = DEFAULT_CONNECT_TIMEOUT_MILLIS
            socketTimeoutMillis = DEFAULT_SOCKET_TIMEOUT_MILLIS
            requestTimeoutMillis = DEFAULT_REQUEST_TIMEOUT_MILLIS
        }

        engine {
            proxyUrl?.takeIf { it.isNotBlank() }?.let { value ->
                val url = io.ktor.http.Url(value)
                proxy = if (url.protocol.name == "socks") {
                    io.ktor.client.engine.ProxyBuilder.socks(host = url.host, port = url.port)
                } else {
                    io.ktor.client.engine.ProxyBuilder.http(url)
                }
            }
        }
    }

    private val json = Json {
        ignoreUnknownKeys = true
    }

    private suspend fun submitText(
        chatId: Long,
        text: String,
        messageId: Long? = null,
        buttons: List<TelegramInlineButton> = emptyList(),
        perRow: Int = 2,
        silent: Boolean = false,
        entities: JsonArray? = null,
        menu: Boolean = false,
        forceReply: JsonObject? = null,
    ): JsonObject {
        val action = if (messageId == null) "sendMessage" else "editMessageText"
        val rich = BotEmoji.decorate(text, entities, menu)
        val plain = BotEmoji.plain(rich)
        val custom = rich.size != plain.size || buttons.any { BotEmoji.button(it.text, true).second != null }
        return BotEmoji.withFallback(custom) { useIcons ->
            val spans = if (useIcons) rich else plain
            val markup = if (buttons.isEmpty()) forceReply else createReplyMarkup(buttons, perRow, useIcons)
            executeWithRetry(action, idempotent = messageId != null) {
                httpClient.submitForm(
                    url = "$baseUrl/$action",
                    formParameters = Parameters.build {
                        append("chat_id", chatId.toString())
                        messageId?.let { append("message_id", it.toString()) }
                        append("text", text)
                        if (spans.isNotEmpty()) append("entities", spans.toString())
                        append("link_preview_options", NO_LINK_PREVIEW)
                        markup?.let { append("reply_markup", it.toString()) }
                        if (silent) append("disable_notification", "true")
                    },
                )
            }
        }
    }

    internal suspend fun sendRichEmail(
        chatId: Long,
        email: io.github.lightsmit.mail.RichEmail,
        buttons: List<TelegramInlineButton>,
    ): Long {
        val payload = buildJsonObject {
            put("html", email.html)
            put("skip_entity_detection", true)
            put("media", buildJsonArray {
                email.images.forEach { image ->
                    add(buildJsonObject {
                        put("id", image.id)
                        put("media", buildJsonObject {
                            put("type", "photo")
                            put("media", "attach://${image.id}")
                        })
                    })
                }
            })
        }
        val root = executeWithRetry("sendRichMessage", idempotent = false) {
            httpClient.post("$baseUrl/sendRichMessage") {
                timeout {
                    socketTimeoutMillis = MEDIA_TIMEOUT_MILLIS
                    requestTimeoutMillis = MEDIA_TIMEOUT_MILLIS
                }
                setBody(MultiPartFormDataContent(formData {
                    append("chat_id", chatId.toString())
                    append("rich_message", payload.toString())
                    append("disable_notification", "true")
                    if (buttons.isNotEmpty()) append("reply_markup", createReplyMarkup(buttons, 2, false).toString())
                    email.images.forEach { image ->
                        val extension = if (image.type == "image/png") "png" else "jpg"
                        append(image.id, image.bytes, Headers.build {
                            append(HttpHeaders.ContentType, image.type)
                            append(HttpHeaders.ContentDisposition, "filename=\"${image.id}.$extension\"")
                        })
                    }
                }))
            }
        }
        return extractMessageId(root)
    }

    suspend fun sendMessage(chatId: Long, text: String): Long =
        extractMessageId(submitText(chatId, text))

    suspend fun sendMenu(chatId: Long, text: String): Long =
        extractMessageId(submitText(chatId, text, menu = true))

    suspend fun sendUnstyled(chatId: Long, text: String): Long =
        extractMessageId(submitText(chatId, text, entities = JsonArray(emptyList())))

    internal suspend fun sendBroadcast(
        chatId: Long,
        text: String,
        entities: JsonArray,
        buttons: List<TelegramInlineButton>,
    ): Long = extractMessageId(submitText(chatId, text, buttons = buttons, entities = entities))

    suspend fun sendMessageWithButtons(
        chatId: Long,
        text: String,
        buttons: List<TelegramInlineButton>,
        silent: Boolean = false,
        perRow: Int = 2,
        entities: JsonArray? = null,
        menu: Boolean = false,
    ): Long {
        // У конфиденциальной карточки без Mini App нет кнопок.
        return extractMessageId(submitText(
            chatId, text, buttons = buttons, perRow = perRow, silent = silent, entities = entities, menu = menu,
        ))
    }

    suspend fun sendMessageForceReply(
        chatId: Long,
        text: String,
        placeholder: String,
    ): Long {
        val markup = buildJsonObject {
            put("force_reply", true)
            put("input_field_placeholder", placeholder.take(64))
        }
        return extractMessageId(submitText(chatId, text, forceReply = markup))
    }

    /** Регистрирует команды бота: Telegram показывает их подсказками при вводе "/". */
    suspend fun setMyCommands(
        commands: List<Pair<String, String>>,
        // null - команды по умолчанию, "en" - для пользователей с английским Telegram и т.д.
        languageCode: String? = null,
        // Команды только для одного чата (язык, выбранный пользователем вручную)
        chatId: Long? = null,
    ) {
        val payload = buildJsonArray {
            commands.forEach { (command, description) ->
                add(
                    buildJsonObject {
                        put("command", command)
                        put("description", description)
                    },
                )
            }
        }

        executeOnce("setMyCommands") {
            httpClient.submitForm(
                url = "$baseUrl/setMyCommands",
                formParameters = Parameters.build {
                    append("commands", payload.toString())
                    languageCode?.let { code -> append("language_code", code) }
                    chatId?.let { id -> append("scope", """{"type":"chat","chat_id":$id}""") }
                },
            )
        }
    }

    /** Описание в пустом чате с ботом ("Что умеет этот бот?"), до 512 символов. */
    suspend fun setMyDescription(
        description: String,
        languageCode: String? = null,
    ) {
        executeOnce("setMyDescription") {
            httpClient.submitForm(
                url = "$baseUrl/setMyDescription",
                formParameters = Parameters.build {
                    append("description", description.take(512))
                    languageCode?.let { code -> append("language_code", code) }
                },
            )
        }
    }

    /** Короткое описание в профиле бота и при пересылке ссылки, до 120 символов. */
    suspend fun setMyShortDescription(
        shortDescription: String,
        languageCode: String? = null,
    ) {
        executeOnce("setMyShortDescription") {
            httpClient.submitForm(
                url = "$baseUrl/setMyShortDescription",
                formParameters = Parameters.build {
                    append("short_description", shortDescription.take(120))
                    languageCode?.let { code -> append("language_code", code) }
                },
            )
        }
    }

    /** Сообщение с кнопкой, которая открывает Mini App прямо в Telegram (с подписанными данными). */
    suspend fun sendMessageWithWebAppButton(
        chatId: Long,
        text: String,
        buttonText: String,
        webAppUrl: String,
        menu: Boolean = false,
    ): Long = sendMessageWithButtons(
        chatId, text, listOf(TelegramInlineButton(text = buttonText, webAppUrl = webAppUrl)), menu = menu,
    )

    fun fitsSingleTextMessage(
        text: String,
    ): Boolean {
        return text.length <= TELEGRAM_MESSAGE_TEXT_LIMIT
    }

    suspend fun editMessage(
        chatId: Long,
        messageId: Long,
        text: String,
    ) {
        require(fitsSingleTextMessage(text)) {
            "Telegram message text exceeds the edit limit"
        }

        submitText(chatId, text, messageId = messageId)
    }

    suspend fun editMessageWithButtons(
        chatId: Long,
        messageId: Long,
        text: String,
        buttons: List<TelegramInlineButton>,
        entities: JsonArray? = null,
    ) {
        // У конфиденциальной карточки без Mini App нет кнопок.

        require(fitsSingleTextMessage(text)) {
            "Telegram message text exceeds the edit limit"
        }

        submitText(chatId, text, messageId = messageId, buttons = buttons, entities = entities)
    }

    suspend fun sendLongMessage(
        chatId: Long,
        text: String,
    ): List<Long> = splitText(text).mapIndexed { index, part ->
        if (index == 0) sendMessage(chatId, part) else sendUnstyled(chatId, part)
    }

    suspend fun sendLongMessageWithButtons(
        chatId: Long,
        text: String,
        buttons: List<TelegramInlineButton>,
        entities: JsonArray = JsonArray(emptyList()),
    ): List<Long> {
        require(buttons.isNotEmpty()) { "At least one Telegram button is required" }
        val parts = splitText(text).ifEmpty { listOf("—") }
        return parts.mapIndexed { index, part ->
            // Только заголовок первой части содержит разметку. Продолжение письма произвольно.
            val spans = if (index == 0 && text.startsWith(part)) JsonArray(entities.filter {
                val span = it.jsonObject
                val start = span.getValue("offset").jsonPrimitive.intOrNull ?: return@filter false
                val length = span.getValue("length").jsonPrimitive.intOrNull ?: return@filter false
                start >= 0 && length in 1..(part.length - start)
            }) else JsonArray(emptyList())
            extractMessageId(submitText(
                chatId, part, buttons = if (index == parts.lastIndex) buttons else emptyList(), entities = spans,
            ))
        }
    }

    /**
     * Ссылка на оплату звездами (валюта XTR). С subscriptionPeriodSeconds - ежемесячная подписка:
     * Telegram сам списывает звезды каждые 30 дней. Ссылку можно отправлять кнопкой или открыть в Mini App.
     */
    suspend fun createStarsInvoiceLink(
        title: String,
        description: String,
        payload: String,
        label: String,
        amount: Int,
        subscriptionPeriodSeconds: Int? = null,
    ): String {
        val prices = buildJsonArray {
            add(
                buildJsonObject {
                    put("label", label)
                    put("amount", amount)
                },
            )
        }
        val root = executeWithRetry("createInvoiceLink") {
            httpClient.submitForm(
                url = "$baseUrl/createInvoiceLink",
                formParameters = Parameters.build {
                    append("title", title.take(32))
                    append("description", description.take(255))
                    append("payload", payload)
                    append("currency", "XTR")
                    append("prices", prices.toString())
                    subscriptionPeriodSeconds?.let { period -> append("subscription_period", period.toString()) }
                },
            )
        }
        return root["result"]?.jsonPrimitive?.contentOrNull
            ?: throw TelegramTransportException(operation = "read invoice link", causeType = "MissingResult")
    }

    /** Ответ на pre_checkout_query: ok=false отменяет оплату и показывает пользователю errorMessage. */
    suspend fun answerPreCheckoutQuery(
        queryId: String,
        ok: Boolean,
        errorMessage: String? = null,
    ) {
        executeOnce("answerPreCheckoutQuery") {
            httpClient.submitForm(
                url = "$baseUrl/answerPreCheckoutQuery",
                formParameters = Parameters.build {
                    append("pre_checkout_query_id", queryId)
                    append("ok", ok.toString())
                    if (!ok && errorMessage != null) append("error_message", errorMessage)
                },
            )
        }
    }

    /** Отменить (или вернуть) автопродление ежемесячной подписки Stars пользователя. */
    suspend fun editUserStarSubscription(
        userId: Long,
        chargeId: String,
        canceled: Boolean,
    ) {
        executeOnce("editUserStarSubscription") {
            httpClient.submitForm(
                url = "$baseUrl/editUserStarSubscription",
                formParameters = Parameters.build {
                    append("user_id", userId.toString())
                    append("telegram_payment_charge_id", chargeId)
                    append("is_canceled", canceled.toString())
                },
            )
        }
    }

    /** Вернуть пользователю звезды за оплату. */
    suspend fun refundStarPayment(
        userId: Long,
        chargeId: String,
    ) {
        executeOnce("refundStarPayment") {
            httpClient.submitForm(
                url = "$baseUrl/refundStarPayment",
                formParameters = Parameters.build {
                    append("user_id", userId.toString())
                    append("telegram_payment_charge_id", chargeId)
                },
            )
        }
    }

    /** Имя бота, которому принадлежит токен (getMe). Нужно для диагностики. */
    suspend fun getBotUsername(): String? {
        val root = executeOnce("getMe") {
            httpClient.get("$baseUrl/getMe")
        }
        return root["result"]
            ?.jsonObject
            ?.get("username")
            ?.jsonPrimitive
            ?.contentOrNull
    }

    suspend fun deleteMessage(
        chatId: Long,
        messageId: Long,
    ) {
        executeOnce("deleteMessage") {
            httpClient.submitForm(
                url = "$baseUrl/deleteMessage",
                formParameters = Parameters.build {
                    append("chat_id", chatId.toString())
                    append("message_id", messageId.toString())
                },
            )
        }
    }

    suspend fun getCallbackQueryUpdates(
        offset: Long?,
        timeoutSeconds: Int = 0,
    ): TelegramUpdateBatch {
        require(timeoutSeconds in 0..50) {
            "Telegram polling timeout must be between 0 and 50"
        }

        val pollingRequestTimeoutMillis = if (timeoutSeconds == 0) {
            SHORT_POLL_REQUEST_TIMEOUT_MILLIS
        } else {
            (timeoutSeconds + 15L) * 1_000L
        }

        val root = executeOnce("getUpdates") {
            httpClient.get("$baseUrl/getUpdates") {
                timeout {
                    connectTimeoutMillis = 10_000
                    socketTimeoutMillis = pollingRequestTimeoutMillis
                    requestTimeoutMillis = pollingRequestTimeoutMillis
                }

                url {
                    offset?.let { currentOffset ->
                        parameters.append("offset", currentOffset.toString())
                    }
                    parameters.append("limit", "100")
                    if (timeoutSeconds > 0) {
                        parameters.append("timeout", timeoutSeconds.toString())
                    }
                    parameters.append(
                        "allowed_updates",
                        """["callback_query","message","pre_checkout_query","my_chat_member"]""",
                    )
                }
            }
        }

        val updates = root["result"]
            ?.jsonArray
            ?: return TelegramUpdateBatch(
                nextOffset = null,
                callbackQueries = emptyList(),
            )

        var highestUpdateId: Long? = null
        val callbackQueries = mutableListOf<TelegramCallbackQueryUpdate>()
        val messages = mutableListOf<TelegramMessageUpdate>()
        val preCheckoutQueries = mutableListOf<TelegramPreCheckoutQuery>()
        val chatMemberUpdates = mutableListOf<TelegramChatMemberUpdate>()

        for (updateElement in updates) {
            val update = updateElement.jsonObject
            val updateId = update["update_id"]
                ?.jsonPrimitive
                ?.longOrNull
                ?: continue

            highestUpdateId = maxOf(
                highestUpdateId ?: updateId,
                updateId,
            )

            val message = update["message"]?.jsonObject
            if (message != null) {
                val chat = message["chat"]?.jsonObject
                val chatId = chat?.get("id")?.jsonPrimitive?.longOrNull
                val from = message["from"]?.jsonObject
                val fromUserId = from?.get("id")?.jsonPrimitive?.longOrNull

                if (chatId != null && fromUserId != null) {
                    val reply = message["reply_to_message"] as? JsonObject
                    val original = reply?.get("text")?.jsonPrimitive?.contentOrNull.orEmpty()
                    val body = message["text"]?.jsonPrimitive?.contentOrNull
                    messages += TelegramMessageUpdate(
                        updateId = updateId,
                        chatId = chatId,
                        chatType = chat["type"]?.jsonPrimitive?.contentOrNull,
                        fromUserId = fromUserId,
                        text = body,
                        replyToId = reply?.get("message_id")?.jsonPrimitive?.longOrNull,
                        draftReply = reply?.takeIf {
                            chatId == fromUserId && body?.trimStart()?.startsWith("/draft", ignoreCase = true) == true
                        },
                        supportHint = original.startsWith("💬 Поддержка") || original.startsWith("💬 Support"),
                        forwarded = message.containsKey("forward_origin"),
                        emojiIds = if (body != null && body.trimStart().startsWith("/emoji", ignoreCase = true)) {
                            customEmojiIds(body, message["entities"] as? JsonArray)
                        } else emptyMap(),
                        languageCode = from["language_code"]?.jsonPrimitive?.contentOrNull,
                        username = from["username"]?.jsonPrimitive?.contentOrNull,
                        firstName = from["first_name"]?.jsonPrimitive?.contentOrNull,
                        payment = message["successful_payment"]?.jsonObject?.let(::parseSuccessfulPayment),
                        chatTitle = chat["title"]?.jsonPrimitive?.contentOrNull,
                        migrateToChatId = message["migrate_to_chat_id"]?.jsonPrimitive?.longOrNull,
                        senderChatId = message["sender_chat"]?.jsonObject?.get("id")?.jsonPrimitive?.longOrNull,
                    )
                }
                continue
            }

            val chatMember = update["my_chat_member"]?.jsonObject
            if (chatMember != null) {
                val chat = chatMember["chat"]?.jsonObject
                val chatId = chat?.get("id")?.jsonPrimitive?.longOrNull
                val fromUserId = chatMember["from"]?.jsonObject?.get("id")?.jsonPrimitive?.longOrNull
                val status = chatMember["new_chat_member"]?.jsonObject?.get("status")?.jsonPrimitive?.contentOrNull
                if (chatId != null && fromUserId != null && status != null) {
                    chatMemberUpdates += TelegramChatMemberUpdate(
                        updateId = updateId,
                        chatId = chatId,
                        chatType = chat["type"]?.jsonPrimitive?.contentOrNull,
                        chatTitle = chat["title"]?.jsonPrimitive?.contentOrNull,
                        fromUserId = fromUserId,
                        newStatus = status,
                    )
                }
                continue
            }

            val preCheckout = update["pre_checkout_query"]?.jsonObject
            if (preCheckout != null) {
                val from = preCheckout["from"]?.jsonObject
                val queryId = preCheckout["id"]?.jsonPrimitive?.contentOrNull
                val fromUserId = from?.get("id")?.jsonPrimitive?.longOrNull
                if (queryId != null && fromUserId != null) {
                    preCheckoutQueries += TelegramPreCheckoutQuery(
                        updateId = updateId,
                        id = queryId,
                        fromUserId = fromUserId,
                        currency = preCheckout["currency"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                        totalAmount = preCheckout["total_amount"]?.jsonPrimitive?.intOrNull ?: 0,
                        payload = preCheckout["invoice_payload"]?.jsonPrimitive?.contentOrNull,
                        languageCode = from["language_code"]?.jsonPrimitive?.contentOrNull,
                    )
                }
                continue
            }

            val callbackQuery = update["callback_query"]
                ?.jsonObject
                ?: continue

            val callbackQueryId = callbackQuery["id"]
                ?.jsonPrimitive
                ?.contentOrNull
                ?: continue

            val from = callbackQuery["from"]?.jsonObject
            val fromUserId = from
                ?.get("id")
                ?.jsonPrimitive
                ?.longOrNull
                ?: continue

            val sourceMessage = callbackQuery["message"]
                ?.jsonObject

            val chatId = sourceMessage
                ?.get("chat")
                ?.jsonObject
                ?.get("id")
                ?.jsonPrimitive
                ?.longOrNull

            val messageId = sourceMessage
                ?.get("message_id")
                ?.jsonPrimitive
                ?.longOrNull

            val data = callbackQuery["data"]
                ?.jsonPrimitive
                ?.contentOrNull

            callbackQueries += TelegramCallbackQueryUpdate(
                updateId = updateId,
                callbackQueryId = callbackQueryId,
                fromUserId = fromUserId,
                chatId = chatId,
                messageId = messageId,
                data = data,
                languageCode = from["language_code"]?.jsonPrimitive?.contentOrNull,
            )
        }

        return TelegramUpdateBatch(
            nextOffset = highestUpdateId?.plus(1),
            callbackQueries = callbackQueries,
            messages = messages,
            preCheckoutQueries = preCheckoutQueries,
            chatMemberUpdates = chatMemberUpdates,
        )
    }

    private fun parseSuccessfulPayment(payment: JsonObject): TelegramSuccessfulPayment? {
        val chargeId = payment["telegram_payment_charge_id"]?.jsonPrimitive?.contentOrNull ?: return null
        return TelegramSuccessfulPayment(
            currency = payment["currency"]?.jsonPrimitive?.contentOrNull.orEmpty(),
            totalAmount = payment["total_amount"]?.jsonPrimitive?.intOrNull ?: 0,
            payload = payment["invoice_payload"]?.jsonPrimitive?.contentOrNull,
            chargeId = chargeId,
            subscriptionExpirationDate = payment["subscription_expiration_date"]?.jsonPrimitive?.longOrNull,
            recurring = payment["is_recurring"]?.jsonPrimitive?.booleanOrNull == true,
            firstRecurring = payment["is_first_recurring"]?.jsonPrimitive?.booleanOrNull == true,
        )
    }

    suspend fun answerCallbackQuery(
        callbackQueryId: String,
        text: String? = null,
        showAlert: Boolean = false,
    ) {
        executeOnce("answerCallbackQuery") {
            httpClient.submitForm(
                url = "$baseUrl/answerCallbackQuery",
                formParameters = Parameters.build {
                    append("callback_query_id", callbackQueryId)
                    text?.let { value -> append("text", value) }
                    append("show_alert", showAlert.toString())
                },
            )
        }
    }

    suspend fun sendAttachment(
        chatId: Long,
        attachment: EmailAttachment,
    ) {
        sendMultipartAttachment(
            operation = "sendDocument",
            endpoint = "sendDocument",
            fieldName = "document",
            chatId = chatId,
            attachment = attachment,
        )
    }

    /**
     * Загрузить файл в Telegram без звука, чтобы получить его file_id
     * (для «Поделиться» из приложения). Сообщение потом удаляют.
     */
    suspend fun uploadDocument(
        chatId: Long,
        attachment: EmailAttachment,
    ): UploadedDocument {
        val root = sendMultipartAttachment(
            operation = "sendDocument",
            endpoint = "sendDocument",
            fieldName = "document",
            chatId = chatId,
            attachment = attachment,
            silent = true,
        )
        val result = root["result"]?.jsonObject
            ?: throw TelegramTransportException(operation = "sendDocument", causeType = "NoResult")
        val messageId = result["message_id"]?.jsonPrimitive?.longOrNull
            ?: throw TelegramTransportException(operation = "sendDocument", causeType = "NoMessageId")
        // Обычно document; у видео и GIF Telegram может вернуть и другие поля
        val fileId = listOf("document", "animation", "video", "audio")
            .firstNotNullOfOrNull { key -> result[key]?.jsonObject?.get("file_id")?.jsonPrimitive?.contentOrNull }
            ?: throw TelegramTransportException(operation = "sendDocument", causeType = "NoFileId")
        return UploadedDocument(fileId = fileId, messageId = messageId)
    }

    /**
     * Подготовить сообщение с файлом для WebApp.shareMessage: Telegram сам покажет
     * выбор чата. Возвращает id подготовленного сообщения.
     */
    suspend fun savePreparedDocument(
        userId: Long,
        fileId: String,
        title: String,
    ): String {
        val result = buildJsonObject {
            put("type", "document")
            put("id", fileId.takeLast(60))
            put("title", title.take(200))
            put("document_file_id", fileId)
        }
        val root = executeOnce("savePreparedInlineMessage") {
            httpClient.submitForm(
                url = "$baseUrl/savePreparedInlineMessage",
                formParameters = Parameters.build {
                    append("user_id", userId.toString())
                    append("result", result.toString())
                    append("allow_user_chats", "true")
                    append("allow_bot_chats", "true")
                    append("allow_group_chats", "true")
                    append("allow_channel_chats", "true")
                },
            )
        }
        return root["result"]?.jsonObject?.get("id")?.jsonPrimitive?.contentOrNull
            ?: throw TelegramTransportException(operation = "savePreparedInlineMessage", causeType = "NoId")
    }

    private fun createReplyMarkup(
        buttons: List<TelegramInlineButton>,
        perRow: Int,
        custom: Boolean,
    ): JsonObject {
        require(perRow in 1..8) {
            "Telegram buttons per row must be between 1 and 8"
        }

        buttons.forEach { button ->
            val actions = listOfNotNull(button.callbackData, button.url, button.copyText, button.webAppUrl)
            require(actions.size == 1) {
                "Telegram button must have exactly one action"
            }

            button.callbackData?.let { data ->
                require(data.toByteArray(Charsets.UTF_8).size in 1..64) {
                    "Telegram callback data must contain 1-64 bytes"
                }
            }
            button.copyText?.let { text ->
                require(text.length in 1..256) {
                    "Telegram copy text must contain 1-256 characters"
                }
            }
        }

        return buildJsonObject {
            put(
                "inline_keyboard",
                buildJsonArray {
                    // По умолчанию не больше двух кнопок в строке: на телефоне длинные подписи обрезаются
                    val rows = if (buttons.firstOrNull()?.primary == true) {
                        listOf(buttons.take(1)) + buttons.drop(1).chunked(perRow)
                    } else buttons.chunked(perRow)
                    rows.forEach { row ->
                        add(
                            buildJsonArray {
                                row.forEach { button ->
                                    add(
                                        buildJsonObject {
                                            val (label, icon) = BotEmoji.button(button.text, custom)
                                            put("text", label)
                                            icon?.let { put("icon_custom_emoji_id", it) }
                                            if (button.primary) put("style", "primary")
                                            button.callbackData?.let { data -> put("callback_data", data) }
                                            button.url?.let { url -> put("url", url) }
                                            button.copyText?.let { text ->
                                                put("copy_text", buildJsonObject { put("text", text) })
                                            }
                                            button.webAppUrl?.let { url ->
                                                put("web_app", buildJsonObject { put("url", url) })
                                            }
                                        },
                                    )
                                }
                            },
                        )
                    }
                },
            )
        }
    }

    private suspend fun sendMultipartAttachment(
        operation: String,
        endpoint: String,
        fieldName: String,
        chatId: Long,
        attachment: EmailAttachment,
        silent: Boolean = false,
    ): JsonObject {
        val safeFileName = attachment.fileName
            .replace('\\', '_')
            .replace('"', '_')
            .replace('\r', '_')
            .replace('\n', '_')

        return executeWithRetry(operation, idempotent = false) {
            httpClient.post("$baseUrl/$endpoint") {
                timeout {
                    connectTimeoutMillis = 15_000
                    socketTimeoutMillis = MEDIA_TIMEOUT_MILLIS
                    requestTimeoutMillis = MEDIA_TIMEOUT_MILLIS
                }

                setBody(
                    MultiPartFormDataContent(
                        formData {
                            append("chat_id", chatId.toString())
                            if (silent) append("disable_notification", "true")
                            append(
                                key = fieldName,
                                value = InputProvider(
                                    size = attachment.sizeBytes,
                                ) {
                                    attachment.tempFile
                                        .toFile()
                                        .inputStream()
                                        .asInput()
                                        .buffered()
                                },
                                headers = Headers.build {
                                    append(
                                        HttpHeaders.ContentType,
                                        attachment.contentType,
                                    )
                                    append(
                                        HttpHeaders.ContentDisposition,
                                        "filename=\"$safeFileName\"",
                                    )
                                },
                            )
                        },
                    ),
                )
            }
        }
    }

    private suspend fun executeOnce(
        operation: String,
        request: suspend () -> HttpResponse,
    ): JsonObject {
        return try {
            parseResponse(request().bodyAsText())
        } catch (exception: CancellationException) {
            throw exception
        } catch (exception: TelegramApiException) {
            throw exception
        } catch (exception: Exception) {
            throw TelegramTransportException(
                operation = operation,
                causeType = exception.javaClass.simpleName,
            )
        }
    }

    /**
     * Запрос с повторами при сетевых ошибках.
     * idempotent = false (отправка сообщений и файлов): повторяем, только если запрос точно
     * не дошел до Telegram (не удалось подключиться). Если запрос ушел, а ответа нет,
     * сообщение могло быть доставлено - повтор дал бы дубль, поэтому сразу сообщаем об ошибке
     * с maybeDelivered = true, а решение принимает вызывающий код.
     */
    private suspend fun executeWithRetry(
        operation: String,
        maxAttempts: Int = 4,
        idempotent: Boolean = true,
        request: suspend () -> HttpResponse,
    ): JsonObject {
        var lastFailureType = "unknown"

        for (attempt in 1..maxAttempts) {
            try {
                return parseResponse(request().bodyAsText())
            } catch (exception: CancellationException) {
                throw exception
            } catch (exception: TelegramApiException) {
                val retryAfter = exception.retryAfterSeconds
                if (retryAfter == null || attempt == maxAttempts) {
                    throw exception
                }

                delay(retryAfter.coerceIn(1, 60) * 1_000L)
            } catch (exception: Exception) {
                lastFailureType = exception.javaClass.simpleName

                if (!idempotent && !TelegramNetworkErrors.definitelyNotSent(exception)) {
                    throw TelegramTransportException(
                        operation = operation,
                        causeType = lastFailureType,
                        maybeDelivered = true,
                    )
                }

                if (attempt == maxAttempts) {
                    break
                }

                delay(retryDelayMillis(attempt))
            }
        }

        throw TelegramTransportException(
            operation = operation,
            causeType = lastFailureType,
        )
    }

    private fun parseResponse(body: String): JsonObject {
        val root = json
            .parseToJsonElement(body)
            .jsonObject

        val successful = root["ok"]
            ?.jsonPrimitive
            ?.booleanOrNull == true

        if (!successful) {
            val errorCode = root["error_code"]
                ?.jsonPrimitive
                ?.intOrNull

            val description = root["description"]
                ?.jsonPrimitive
                ?.contentOrNull
                ?: "Unknown Telegram API error"

            val retryAfter = root["parameters"]
                ?.jsonObject
                ?.get("retry_after")
                ?.jsonPrimitive
                ?.intOrNull

            val migrateTo = root["parameters"]
                ?.jsonObject
                ?.get("migrate_to_chat_id")
                ?.jsonPrimitive
                ?.longOrNull

            throw TelegramApiException(
                description = description,
                retryAfterSeconds = retryAfter,
                errorCode = errorCode,
                migrateToChatId = migrateTo,
            )
        }

        return root
    }

    private fun extractMessageId(root: JsonObject): Long {
        return root["result"]
            ?.jsonObject
            ?.get("message_id")
            ?.jsonPrimitive
            ?.longOrNull
            ?: throw TelegramTransportException(
                operation = "read message ID",
                causeType = "MissingMessageId",
            )
    }

    private fun splitText(
        text: String,
        maxLength: Int = 3_500,
    ): List<String> {
        require(maxLength > 0) {
            "Maximum message length must be greater than zero"
        }

        val normalizedText = text.trim()
        if (normalizedText.isEmpty()) return emptyList()
        if (normalizedText.length <= maxLength) {
            return listOf(normalizedText)
        }

        val parts = mutableListOf<String>()
        var startIndex = 0

        while (startIndex < normalizedText.length) {
            var endIndex = minOf(
                startIndex + maxLength,
                normalizedText.length,
            )

            if (endIndex < normalizedText.length) {
                val newlineIndex = normalizedText.lastIndexOf(
                    char = '\n',
                    startIndex = endIndex - 1,
                )
                val spaceIndex = normalizedText.lastIndexOf(
                    char = ' ',
                    startIndex = endIndex - 1,
                )
                val preferredIndex = maxOf(
                    newlineIndex,
                    spaceIndex,
                )

                if (preferredIndex >= startIndex + maxLength / 2) {
                    endIndex = preferredIndex
                }

                if (
                    endIndex > startIndex &&
                    normalizedText[endIndex - 1].isHighSurrogate()
                ) {
                    endIndex--
                }
            }

            val part = normalizedText
                .substring(startIndex, endIndex)
                .trim()

            if (part.isNotEmpty()) {
                parts += part
            }

            startIndex = endIndex
            while (
                startIndex < normalizedText.length &&
                normalizedText[startIndex].isWhitespace()
            ) {
                startIndex++
            }
        }

        return parts
    }

    override fun close() {
        httpClient.close()
    }

    private companion object {
        // Без превью ссылок: Telegram не ходит по трекинговым ссылкам из писем, текст не засоряется карточками
        private const val NO_LINK_PREVIEW = """{"is_disabled":true}"""
        const val DEFAULT_CONNECT_TIMEOUT_MILLIS = 15_000L
        const val DEFAULT_SOCKET_TIMEOUT_MILLIS = 90_000L
        const val DEFAULT_REQUEST_TIMEOUT_MILLIS = 90_000L
        const val SHORT_POLL_REQUEST_TIMEOUT_MILLIS = 10_000L
        const val MEDIA_TIMEOUT_MILLIS = 300_000L
        const val TELEGRAM_MESSAGE_TEXT_LIMIT = 4_096

        fun retryDelayMillis(attempt: Int): Long {
            return when (attempt) {
                1 -> 1_000L
                2 -> 2_500L
                else -> 5_000L
            }
        }
    }
}

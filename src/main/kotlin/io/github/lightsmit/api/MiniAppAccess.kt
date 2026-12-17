package io.github.lightsmit.api

import io.ktor.http.HttpStatusCode
import io.ktor.server.application.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import java.time.Clock

internal const val INIT_DATA_HEADER = "X-Telegram-Init-Data"

// Отдельная ветка без дополнительного сегмента URL. У файлов и входящей почты свои проверки.
private object MiniAppBranch : RouteSelector() {
    override suspend fun evaluate(context: RoutingResolveContext, segmentIndex: Int): RouteSelectorEvaluation =
        RouteSelectorEvaluation.Transparent
}

internal fun Route.miniAppApi(
    botToken: String,
    prepare: suspend (ApplicationCall, TelegramAuthValidator.User) -> Unit,
    clock: Clock = Clock.systemUTC(),
    routes: Route.() -> Unit,
) {
    val access = createRouteScopedPlugin("MiniAppAccess") {
        onCall { call ->
            val values = call.request.headers.getAll(INIT_DATA_HEADER)
            val auth = TelegramAuthValidator.inspect(
                values?.singleOrNull().orEmpty(), botToken, nowSeconds = clock.instant().epochSecond,
            )
            val user = auth.user
            if (user == null) {
                call.application.environment.log.warn("Mini App authorization rejected: {}", auth.failure)
                if (auth.failure == TelegramAuthValidator.Failure.INVALID_USER) {
                    call.respond(HttpStatusCode.BadRequest, mapOf("error" to "Invalid user data"))
                } else {
                    call.respond(HttpStatusCode.Unauthorized, mapOf("error" to "Unauthorized"))
                }
                return@onCall
            }
            prepare(call, user)
        }
    }
    route("/api") {
        val branch = createChild(MiniAppBranch)
        branch.install(access)
        branch.routes()
    }
}

// Не включаем в журнал поисковые запросы, идентификаторы и подписанные ссылки.
internal fun logEndpoint(path: String): String {
    val clean = path.substringBefore('?')
    if (clean == "/health") return clean
    if (!clean.startsWith("/api/")) return "other"
    return when (val section = clean.removePrefix("/api/").substringBefore('/')) {
        "accounts", "admin", "files", "forwarding", "funnel", "inbound", "language",
        "me", "plan", "referral", "settings" -> "/api/$section"
        else -> "/api"
    }
}

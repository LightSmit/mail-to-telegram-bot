package io.github.lightsmit.storage

import kotlinx.serialization.Serializable
import java.sql.Connection
import java.time.Instant

/** Fixed client placements. Kept out of the onboarding funnel steps. */
enum class PromotionPlacement(val key: String, val target: String, val card: Boolean = false) {
    HOME_PRO("home_pro", "PRO", true),
    HOME_TRIAL("home_trial", "PRO", true),
    HOME_BUSINESS("home_business", "BUSINESS", true),
    LIMIT_PRO("limit_pro", "PRO"),
    LIMIT_BUSINESS("limit_business", "BUSINESS"),
    SEARCH("search", "PRO"),
    FILTERS("filters", "PRO"),
    MAIL("mail", "PRO"),
    GROUP("group", "BUSINESS");

    val viewStep: String get() = "promo_${key}_view"
    val clickStep: String get() = "promo_${key}_click"

    fun eligible(plan: String, targetAvailable: Boolean, trialAvailable: Boolean): Boolean {
        if (!targetAvailable || (target == "PRO" && plan != "FREE") || plan == "BUSINESS") return false
        return when (this) {
            HOME_PRO -> !trialAvailable
            HOME_TRIAL -> trialAvailable
            HOME_BUSINESS -> plan == "PRO"
            else -> true
        }
    }

    companion object {
        fun fromKey(key: String) = entries.firstOrNull { it.key == key }
    }
}

@Serializable
data class PromotionMetric(
    val placement: String, val target: String, val shown: Int?, val clicks: Int, val trials: Int, val purchases: Int,
)

internal object PromotionMetrics {
    /**
     * First observed impression (cards) or first click (context links) in the selected UTC interval.
     * Outcomes after the click, not a causal or exclusive attribution.
     */
    fun read(connection: Connection, days: Int, excludedIds: Set<Long>, now: Instant): List<PromotionMetric> {
        val today = ActivityHistory.day(now)
        val since = (today - days.coerceIn(1, 90) + 1) * 86_400_000L
        val through = now.toEpochMilli()
        val excluded = if (excludedIds.isEmpty()) "" else "AND a.user_id NOT IN (${excludedIds.joinToString(",")})"
        return PromotionPlacement.entries.map { placement ->
            val anchor = if (placement.card) placement.viewStep else placement.clickStep
            connection.prepareStatement("""
                SELECT count(*), coalesce(sum(CASE WHEN c.at IS NOT NULL THEN 1 ELSE 0 END), 0),
                    coalesce(sum(CASE WHEN c.at IS NOT NULL AND ?='PRO' AND EXISTS (
                        SELECT 1 FROM funnel_events t WHERE t.user_id=a.user_id AND t.step='trial'
                            AND t.at>=c.at AND t.at<=?
                    ) THEN 1 ELSE 0 END), 0),
                    coalesce(sum(CASE WHEN c.at IS NOT NULL AND EXISTS (
                        SELECT 1 FROM payments p WHERE p.user_id=a.user_id AND p.refunded=0
                            AND p.offer IN (?,?) AND p.created_at>=c.at AND p.created_at<=?
                    ) THEN 1 ELSE 0 END), 0)
                FROM funnel_events a JOIN bot_users u ON u.user_id=a.user_id
                LEFT JOIN funnel_events c ON c.user_id=a.user_id AND c.step=? AND c.at>=a.at AND c.at<=?
                WHERE a.step=? AND a.at>=? AND a.at<=? $excluded
            """.trimIndent()).use { statement ->
                statement.setString(1, placement.target)
                statement.setLong(2, through)
                statement.setString(3, "${placement.target}_MONTH")
                statement.setString(4, "${placement.target}_YEAR")
                statement.setLong(5, through)
                statement.setString(6, placement.clickStep)
                statement.setLong(7, through)
                statement.setString(8, anchor)
                statement.setLong(9, since)
                statement.setLong(10, through)
                statement.executeQuery().use { r ->
                    check(r.next())
                    PromotionMetric(placement.key, placement.target, if (placement.card) r.getInt(1) else null,
                        r.getInt(2), r.getInt(3), r.getInt(4))
                }
            }
        }
    }
}

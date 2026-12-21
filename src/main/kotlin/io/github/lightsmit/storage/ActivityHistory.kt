package io.github.lightsmit.storage

import java.sql.Connection
import java.time.Instant
import java.time.ZoneOffset

/** One row per active Telegram user per UTC calendar day. No mail or device data. */
object ActivityHistory {
    const val KEEP_DAYS = 365L

    fun day(at: Instant): Long = at.atOffset(ZoneOffset.UTC).toLocalDate().toEpochDay()

    fun initialize(connection: Connection, now: Instant = Instant.now()) {
        connection.createStatement().use { sql ->
            sql.executeUpdate(
                """
                CREATE TABLE IF NOT EXISTS user_activity_days (
                    user_id INTEGER NOT NULL REFERENCES bot_users(user_id) ON DELETE CASCADE,
                    day INTEGER NOT NULL,
                    PRIMARY KEY (user_id, day)
                )
                """.trimIndent(),
            )
            sql.executeUpdate("CREATE INDEX IF NOT EXISTS user_activity_day_idx ON user_activity_days(day, user_id)")
            sql.executeUpdate(
                """
                CREATE TABLE IF NOT EXISTS activity_history_meta (
                    id INTEGER PRIMARY KEY CHECK(id = 1),
                    start_day INTEGER NOT NULL
                )
                """.trimIndent(),
            )
        }
        connection.prepareStatement("INSERT OR IGNORE INTO activity_history_meta(id, start_day) VALUES (1, ?)").use { sql ->
            sql.setLong(1, day(now))
            sql.executeUpdate()
        }
        prune(connection, day(now))
    }

    fun record(connection: Connection, userId: Long, day: Long) {
        connection.prepareStatement(
            "INSERT OR IGNORE INTO user_activity_days(user_id, day) VALUES (?, ?)",
        ).use { sql ->
            sql.setLong(1, userId)
            sql.setLong(2, day)
            sql.executeUpdate()
        }
    }

    fun prune(connection: Connection, today: Long) {
        connection.prepareStatement("DELETE FROM user_activity_days WHERE day < ?").use { sql ->
            sql.setLong(1, today - KEEP_DAYS + 1)
            sql.executeUpdate()
        }
    }
}

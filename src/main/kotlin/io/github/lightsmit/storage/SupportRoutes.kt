package io.github.lightsmit.storage

import kotlinx.coroutines.withContext
import java.time.Duration

/** Только адреса для ответа. Номер сообщения уникален в пределах конкретного чата. */
internal class SupportRoutes(private val clock: () -> Long = System::currentTimeMillis) {
    data class Route(val user: Long, val payment: Boolean, val english: Boolean)

    private val ttl = Duration.ofDays(7).toMillis()

    init {
        DatabaseManager.dataSource.connection.use { db ->
            db.createStatement().use { sql ->
                sql.executeUpdate(
                    """CREATE TABLE IF NOT EXISTS support_routes (
                        chat_id INTEGER NOT NULL, message_id INTEGER NOT NULL, operator_id INTEGER NOT NULL,
                        user_id INTEGER NOT NULL REFERENCES bot_users(user_id) ON DELETE CASCADE,
                        payment INTEGER NOT NULL, english INTEGER NOT NULL, expires_at INTEGER NOT NULL,
                        PRIMARY KEY(chat_id, message_id)
                    )""",
                )
                sql.executeUpdate("CREATE INDEX IF NOT EXISTS support_expiry ON support_routes(expires_at)")
            }
        }
    }

    suspend fun remember(operator: Long, chat: Long, message: Long, route: Route) =
        withContext(DatabaseManager.dispatcher) {
            require(chat == operator || chat == route.user)
            require(operator != route.user && message > 0)
            val now = clock()
            DatabaseManager.dataSource.connection.use { db ->
                db.prepareStatement("DELETE FROM support_routes WHERE expires_at <= ?").use { sql ->
                    sql.setLong(1, now)
                    sql.executeUpdate()
                }
                db.prepareStatement(
                    """INSERT INTO support_routes(chat_id,message_id,operator_id,user_id,payment,english,expires_at)
                       VALUES (?,?,?,?,?,?,?)""",
                ).use { sql ->
                    sql.setLong(1, chat)
                    sql.setLong(2, message)
                    sql.setLong(3, operator)
                    sql.setLong(4, route.user)
                    sql.setBoolean(5, route.payment)
                    sql.setBoolean(6, route.english)
                    sql.setLong(7, now + ttl)
                    sql.executeUpdate()
                }
            }
        }

    suspend fun find(operator: Long, chat: Long, message: Long): Route? = withContext(DatabaseManager.dispatcher) {
        DatabaseManager.dataSource.connection.use { db ->
            db.prepareStatement(
                """SELECT user_id,payment,english FROM support_routes
                   WHERE chat_id=? AND message_id=? AND operator_id=? AND expires_at>?
                     AND (chat_id=operator_id OR chat_id=user_id)""",
            ).use { sql ->
                sql.setLong(1, chat)
                sql.setLong(2, message)
                sql.setLong(3, operator)
                sql.setLong(4, clock())
                sql.executeQuery().use { rows ->
                    if (rows.next()) Route(rows.getLong(1), rows.getBoolean(2), rows.getBoolean(3)) else null
                }
            }
        }
    }
}

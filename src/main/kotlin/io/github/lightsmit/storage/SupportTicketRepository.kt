package io.github.lightsmit.storage

import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import java.sql.Connection
import java.sql.ResultSet

@Serializable
data class SupportTicket(
    val id: Long, val userId: Long, val payment: Boolean, val english: Boolean,
    val status: String, val createdAt: Long, val updatedAt: Long, val preview: String,
)

@Serializable
data class SupportMessage(val id: Long, val admin: Boolean, val text: String, val at: Long, val delivery: String)

@Serializable
data class SupportThread(val ticket: SupportTicket, val messages: List<SupportMessage>)

internal class SupportTicketRepository(private val clock: () -> Long = System::currentTimeMillis) {
    init {
        DatabaseManager.dataSource.connection.use { db ->
            db.createStatement().use { sql ->
                sql.executeUpdate("""CREATE TABLE IF NOT EXISTS support_tickets (
                    id INTEGER PRIMARY KEY AUTOINCREMENT, user_id INTEGER NOT NULL REFERENCES bot_users(user_id) ON DELETE CASCADE,
                    payment INTEGER NOT NULL, english INTEGER NOT NULL, status TEXT NOT NULL,
                    created_at INTEGER NOT NULL, updated_at INTEGER NOT NULL
                )""")
                sql.executeUpdate("""CREATE TABLE IF NOT EXISTS support_messages (
                    id INTEGER PRIMARY KEY AUTOINCREMENT, ticket_id INTEGER NOT NULL REFERENCES support_tickets(id) ON DELETE CASCADE,
                    admin INTEGER NOT NULL, body TEXT NOT NULL, at INTEGER NOT NULL, delivery TEXT NOT NULL
                )""")
                sql.executeUpdate("CREATE INDEX IF NOT EXISTS support_tickets_owner ON support_tickets(user_id, updated_at)")
                sql.executeUpdate("CREATE INDEX IF NOT EXISTS support_messages_thread ON support_messages(ticket_id, id)")
            }
        }
    }

    private suspend fun <T> tx(block: (Connection) -> T): T = withContext(DatabaseManager.dispatcher) {
        DatabaseManager.dataSource.connection.use { db ->
            db.autoCommit = false
            try {
                block(db).also { db.commit() }
            } catch (e: Throwable) {
                db.rollback()
                throw e
            } finally {
                db.autoCommit = true
            }
        }
    }

    private val select = """SELECT t.*, COALESCE((SELECT substr(body,1,160) FROM support_messages
        WHERE ticket_id=t.id ORDER BY id DESC LIMIT 1),'') AS preview FROM support_tickets t"""

    private fun ResultSet.ticket() = SupportTicket(
        getLong("id"), getLong("user_id"), getBoolean("payment"), getBoolean("english"),
        getString("status"), getLong("created_at"), getLong("updated_at"), getString("preview"),
    )

    private fun find(db: Connection, id: Long, actor: Long, admin: Boolean): SupportTicket? =
        db.prepareStatement("$select WHERE t.id=? AND (? OR t.user_id=?)").use { sql ->
            sql.setLong(1, id)
            sql.setBoolean(2, admin)
            sql.setLong(3, actor)
            sql.executeQuery().use { if (it.next()) it.ticket() else null }
        }

    suspend fun list(actor: Long, admin: Boolean, filter: String, query: String, offset: Int): List<SupportTicket> = tx { db ->
        db.prepareStatement("""$select WHERE (? OR t.user_id=?)
            AND (?='all' OR (?='open' AND t.status<>'closed') OR t.status=?)
            AND (?='' OR CAST(t.id AS TEXT)=? OR CAST(t.user_id AS TEXT)=?)
            ORDER BY t.updated_at DESC, t.id DESC LIMIT 51 OFFSET ?""").use { sql ->
            sql.setBoolean(1, admin)
            sql.setLong(2, actor)
            for (i in 3..5) sql.setString(i, filter)
            for (i in 6..8) sql.setString(i, query)
            sql.setInt(9, offset)
            sql.executeQuery().use { rows -> buildList { while (rows.next()) add(rows.ticket()) } }
        }
    }

    suspend fun thread(id: Long, actor: Long, admin: Boolean): SupportThread? = tx { db ->
        val ticket = find(db, id, actor, admin) ?: return@tx null
        val messages = db.prepareStatement("SELECT id,admin,body,at,delivery FROM support_messages WHERE ticket_id=? ORDER BY id").use { sql ->
            sql.setLong(1, id)
            sql.executeQuery().use { rows -> buildList {
                while (rows.next()) add(SupportMessage(rows.getLong(1), rows.getBoolean(2), rows.getString(3), rows.getLong(4), rows.getString(5)))
            } }
        }
        SupportThread(ticket, messages)
    }

    private fun lastId(db: Connection): Long = db.createStatement().use { sql ->
        sql.executeQuery("SELECT last_insert_rowid()").use { it.next(); it.getLong(1) }
    }

    private fun add(db: Connection, id: Long, admin: Boolean, body: String, now: Long): Long {
        db.prepareStatement("INSERT INTO support_messages(ticket_id,admin,body,at,delivery) VALUES (?,?,?,?,'pending')").use { sql ->
            sql.setLong(1, id)
            sql.setBoolean(2, admin)
            sql.setString(3, body)
            sql.setLong(4, now)
            sql.executeUpdate()
        }
        return lastId(db)
    }

    suspend fun create(user: Long, payment: Boolean, english: Boolean, body: String): Pair<Long, Long> = tx { db ->
        val now = clock()
        db.prepareStatement("INSERT INTO support_tickets(user_id,payment,english,status,created_at,updated_at) VALUES (?,?,?,'waiting_admin',?,?)").use { sql ->
            sql.setLong(1, user)
            sql.setBoolean(2, payment)
            sql.setBoolean(3, english)
            sql.setLong(4, now)
            sql.setLong(5, now)
            sql.executeUpdate()
        }
        val id = lastId(db)
        id to add(db, id, false, body, now)
    }

    suspend fun append(id: Long, actor: Long, admin: Boolean, body: String): Pair<SupportTicket, Long>? = tx { db ->
        val ticket = find(db, id, actor, admin)?.takeIf { it.status != "closed" } ?: return@tx null
        val now = clock()
        db.prepareStatement("UPDATE support_tickets SET status=?,updated_at=? WHERE id=?").use { sql ->
            sql.setString(1, if (admin) "waiting_user" else "waiting_admin")
            sql.setLong(2, now)
            sql.setLong(3, id)
            sql.executeUpdate()
        }
        ticket to add(db, id, admin, body, now)
    }

    // Return the previous ticket and whether its state actually changed, atomically.
    suspend fun status(id: Long, actor: Long, admin: Boolean, reopen: Boolean): Pair<SupportTicket, Boolean>? = tx { db ->
        val ticket = find(db, id, actor, admin) ?: return@tx null
        if (reopen && (!admin || ticket.status != "closed")) return@tx null
        if (!reopen && ticket.status == "closed") return@tx ticket to false
        db.prepareStatement("UPDATE support_tickets SET status=?,updated_at=? WHERE id=?").use { sql ->
            sql.setString(1, if (reopen) "waiting_admin" else "closed")
            sql.setLong(2, clock())
            sql.setLong(3, id)
            sql.executeUpdate()
        }
        ticket to true
    }

    suspend fun delivered(message: Long, state: String) = tx { db ->
        db.prepareStatement("UPDATE support_messages SET delivery=? WHERE id=?").use { sql ->
            sql.setString(1, state)
            sql.setLong(2, message)
            sql.executeUpdate()
        }
    }
}

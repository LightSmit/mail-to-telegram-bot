package io.github.lightsmit.storage

import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import java.sql.Connection
import java.sql.ResultSet
import java.util.UUID

@Serializable
data class BroadcastTemplateRow(val id: String, val name: String, val text: String, val button: String? = null)

@Serializable
data class BroadcastCampaignRow(
    val id: String, val text: String, val audience: String, val dueAt: Long, val createdAt: Long,
    val status: String, val total: Int, val delivered: Int, val blocked: Int, val failed: Int,
)

internal data class StoredBroadcast(val text: String, val entities: JsonArray, val button: String?)
internal data class PendingBroadcast(val id: String, val admin: Long, val audience: String, val content: StoredBroadcast)

internal class BroadcastRepository {
    init {
        DatabaseManager.dataSource.connection.use { c ->
            c.createStatement().use { s ->
                s.executeUpdate("""
                    CREATE TABLE IF NOT EXISTS broadcast_templates (
                        id TEXT PRIMARY KEY, admin INTEGER NOT NULL, name TEXT NOT NULL,
                        text TEXT NOT NULL, entities TEXT NOT NULL, button TEXT
                    )
                """.trimIndent())
                s.executeUpdate("""
                    CREATE TABLE IF NOT EXISTS broadcast_campaigns (
                        id TEXT PRIMARY KEY, admin INTEGER NOT NULL, audience TEXT NOT NULL,
                        text TEXT NOT NULL, entities TEXT NOT NULL, button TEXT,
                        due_at INTEGER NOT NULL, created_at INTEGER NOT NULL,
                        status TEXT NOT NULL DEFAULT 'queued', total INTEGER NOT NULL DEFAULT 0,
                        delivered INTEGER NOT NULL DEFAULT 0, blocked INTEGER NOT NULL DEFAULT 0,
                        failed INTEGER NOT NULL DEFAULT 0
                    )
                """.trimIndent())
                s.executeUpdate("CREATE INDEX IF NOT EXISTS broadcast_due ON broadcast_campaigns(status, due_at)")
            }
        }
    }

    private suspend fun <T> db(block: (Connection) -> T): T = withContext(DatabaseManager.dispatcher) {
        DatabaseManager.dataSource.connection.use(block)
    }

    private fun ResultSet.content() = StoredBroadcast(
        getString("text"), Json.parseToJsonElement(getString("entities")) as JsonArray, getString("button"),
    )

    suspend fun templates(admin: Long): List<BroadcastTemplateRow> = db { c ->
        c.prepareStatement("SELECT id,name,text,button FROM broadcast_templates WHERE admin=? ORDER BY name,id").use { s ->
            s.setLong(1, admin)
            s.executeQuery().use { r ->
                buildList { while (r.next()) add(BroadcastTemplateRow(r.getString(1), r.getString(2), r.getString(3), r.getString(4))) }
            }
        }
    }

    suspend fun saveTemplate(admin: Long, name: String, content: StoredBroadcast, id: String?): String? = db { c ->
        if (id == null) {
            c.prepareStatement("SELECT COUNT(*) FROM broadcast_templates WHERE admin=?").use { s ->
                s.setLong(1, admin)
                if (s.executeQuery().use { it.next(); it.getInt(1) } >= 50) return@db null
            }
        }
        val key = id ?: UUID.randomUUID().toString()
        val sql = if (id == null) "INSERT INTO broadcast_templates(name,text,entities,button,id,admin) VALUES(?,?,?,?,?,?)"
        else "UPDATE broadcast_templates SET name=?,text=?,entities=?,button=? WHERE id=? AND admin=?"
        c.prepareStatement(sql).use { s ->
            s.setString(1, name); s.setString(2, content.text); s.setString(3, content.entities.toString())
            s.setString(4, content.button); s.setString(5, key); s.setLong(6, admin)
            key.takeIf { s.executeUpdate() == 1 }
        }
    }

    suspend fun template(admin: Long, id: String): StoredBroadcast? = db { c ->
        c.prepareStatement("SELECT * FROM broadcast_templates WHERE id=? AND admin=?").use { s ->
            s.setString(1, id); s.setLong(2, admin)
            s.executeQuery().use { if (it.next()) it.content() else null }
        }
    }

    suspend fun deleteTemplate(admin: Long, id: String): Boolean = db { c ->
        c.prepareStatement("DELETE FROM broadcast_templates WHERE id=? AND admin=?").use { s ->
            s.setString(1, id); s.setLong(2, admin); s.executeUpdate() == 1
        }
    }

    // The preview token is also the persistent idempotency key.
    suspend fun enqueue(id: String, admin: Long, audience: String, content: StoredBroadcast, due: Long, now: Long): Boolean = db { c ->
        c.prepareStatement("""
            INSERT OR IGNORE INTO broadcast_campaigns(id,admin,audience,text,entities,button,due_at,created_at)
            VALUES(?,?,?,?,?,?,?,?)
        """.trimIndent()).use { s ->
            s.setString(1, id); s.setLong(2, admin); s.setString(3, audience)
            s.setString(4, content.text); s.setString(5, content.entities.toString()); s.setString(6, content.button)
            s.setLong(7, due); s.setLong(8, now); s.executeUpdate() == 1
        }
    }

    suspend fun history(admin: Long): List<BroadcastCampaignRow> = db { c ->
        c.prepareStatement("""
            SELECT * FROM broadcast_campaigns WHERE admin=?
            ORDER BY CASE status WHEN 'running' THEN 0 WHEN 'queued' THEN 1 ELSE 2 END, created_at DESC LIMIT 100
        """.trimIndent()).use { s ->
            s.setLong(1, admin)
            s.executeQuery().use { r ->
                buildList {
                    while (r.next()) add(BroadcastCampaignRow(
                        r.getString("id"), r.getString("text"), r.getString("audience"),
                        r.getLong("due_at"), r.getLong("created_at"), r.getString("status"),
                        r.getInt("total"), r.getInt("delivered"), r.getInt("blocked"), r.getInt("failed"),
                    ))
                }
            }
        }
    }

    suspend fun cancel(admin: Long, id: String): Boolean = db { c ->
        c.prepareStatement("UPDATE broadcast_campaigns SET status='cancelled' WHERE id=? AND admin=? AND status='queued'").use { s ->
            s.setString(1, id); s.setLong(2, admin); s.executeUpdate() == 1
        }
    }

    suspend fun interrupted() = db { c ->
        c.createStatement().use { it.executeUpdate("UPDATE broadcast_campaigns SET status='interrupted' WHERE status='running'") }
    }

    // Old campaigns are not sent unexpectedly after a prolonged outage.
    suspend fun claim(now: Long): PendingBroadcast? = db { c ->
        c.prepareStatement("UPDATE broadcast_campaigns SET status='missed' WHERE status='queued' AND due_at < ?").use { s ->
            s.setLong(1, now - 3_600_000); s.executeUpdate()
        }
        val pending = c.prepareStatement("SELECT * FROM broadcast_campaigns WHERE status='queued' AND due_at<=? ORDER BY due_at,created_at LIMIT 1").use { s ->
            s.setLong(1, now)
            s.executeQuery().use { r ->
                if (r.next()) PendingBroadcast(r.getString("id"), r.getLong("admin"), r.getString("audience"), r.content()) else null
            }
        } ?: return@db null
        c.prepareStatement("UPDATE broadcast_campaigns SET status='running' WHERE id=? AND status='queued'").use { s ->
            s.setString(1, pending.id)
            if (s.executeUpdate() == 1) pending else null
        }
    }

    suspend fun progress(id: String, total: Int, delivered: Int, blocked: Int, failed: Int, finished: Boolean = false) = db { c ->
        c.prepareStatement("UPDATE broadcast_campaigns SET total=?,delivered=?,blocked=?,failed=?,status=? WHERE id=? AND status='running'").use { s ->
            s.setInt(1, total); s.setInt(2, delivered); s.setInt(3, blocked); s.setInt(4, failed)
            s.setString(5, if (finished) "completed" else "running"); s.setString(6, id); s.executeUpdate()
        }
    }

    suspend fun fail(id: String) = db { c ->
        c.prepareStatement("UPDATE broadcast_campaigns SET status='interrupted' WHERE id=? AND status='running'").use { s ->
            s.setString(1, id); s.executeUpdate()
        }
    }
}

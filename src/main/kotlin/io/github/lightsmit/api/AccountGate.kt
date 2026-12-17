package io.github.lightsmit.api

import io.github.lightsmit.storage.DatabaseManager
import io.ktor.http.*
import io.ktor.server.application.*
import io.ktor.server.request.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import java.security.MessageDigest
import java.security.SecureRandom
import java.sql.Connection
import java.util.HexFormat

internal const val SESSION_HEADER = "X-Mail-Session"

@Serializable
internal data class GateInput(val op: String, val proof: String = "", val recovery: String = "", val salt: String = "")

@Serializable
internal data class GateReply(val status: String, val salt: String = "", val token: String = "", val seconds: Int = 0)

internal class AccountGate(private val now: () -> Long = System::currentTimeMillis) {
    private val random = SecureRandom()
    private val sessions = mutableMapOf<String, Pair<Long, Long>>()
    private val hashFormat = Regex("[a-f0-9]{64}")
    private fun digest(value: String) = MessageDigest.getInstance("SHA-256").digest(value.toByteArray())
    private fun key(value: String) = HexFormat.of().formatHex(digest(value))

    // Serialized on the database dispatcher. Sessions deliberately expire on restart.
    suspend fun run(id: Long, token: String, input: GateInput): GateReply =
        withContext(DatabaseManager.dispatcher) {
            DatabaseManager.dataSource.connection.use { db -> execute(db, id, token, input) }
        }

    private fun session(id: Long): GateReply {
        val token = HexFormat.of().formatHex(ByteArray(32).also { random.nextBytes(it) })
        sessions[key(token)] = id to (now() + 900000L)
        return GateReply("open", token = token, seconds = 900)
    }

    private fun execute(db: Connection, id: Long, token: String, input: GateInput): GateReply {
        val time = now()
        sessions.entries.removeIf { it.value.second <= time }
        db.createStatement().use { it.executeUpdate(
            """CREATE TABLE IF NOT EXISTS mini_account_lock(
                owner INTEGER PRIMARY KEY, salt TEXT NOT NULL, verifier BLOB NOT NULL,
                recovery BLOB NOT NULL, attempts INTEGER NOT NULL DEFAULT 0, until_ms INTEGER NOT NULL DEFAULT 0)"""
        ) }
        fun erase(): GateReply {
            db.prepareStatement("DELETE FROM mini_account_lock WHERE owner=?").use {
                it.setLong(1, id)
                it.executeUpdate()
            }
            sessions.entries.removeIf { it.value.first == id }
            return GateReply("off")
        }
        if (input.op == "forget") return erase()
        val sid = key(token)
        val active = sessions[sid]?.first == id
        if (input.op == "logout") {
            if (active) sessions.remove(sid)
            return GateReply("closed")
        }
        val salt: String
        val verifier: ByteArray
        val recovery: ByteArray
        val attempts: Int
        val until: Long
        db.prepareStatement("SELECT * FROM mini_account_lock WHERE owner=?").use { query ->
            query.setLong(1, id)
            query.executeQuery().use { row ->
                if (!row.next()) {
                    if (input.op != "enable") return GateReply("off")
                    if (!hashFormat.matches(input.proof) || !hashFormat.matches(input.recovery) ||
                        !hashFormat.matches(input.salt)) return GateReply("invalid")
                    db.prepareStatement("INSERT INTO mini_account_lock(owner,salt,verifier,recovery) VALUES(?,?,?,?)").use {
                        it.setLong(1, id)
                        it.setString(2, input.salt)
                        it.setBytes(3, digest(input.proof))
                        it.setBytes(4, digest(input.recovery))
                        it.executeUpdate()
                    }
                    return GateReply("enabled")
                }
                salt = row.getString("salt")
                verifier = row.getBytes("verifier")
                recovery = row.getBytes("recovery")
                attempts = row.getInt("attempts")
                until = row.getLong("until_ms")
            }
        }
        if (input.op == "status") return if (active) GateReply("open", salt) else GateReply("locked", salt)
        if (input.op !in setOf("unlock", "disable", "recover")) return GateReply("locked", salt)
        if (until > time) return GateReply("wait", seconds = ((until - time + 999) / 1000).toInt())
        val ok = if (input.op == "recover") MessageDigest.isEqual(recovery, digest(input.recovery))
            else MessageDigest.isEqual(verifier, digest(input.proof))
        if (ok && input.op != "unlock") return erase()
        val count = if (ok) 0 else if (until > 0) 1 else attempts + 1
        db.prepareStatement("UPDATE mini_account_lock SET attempts=?, until_ms=? WHERE owner=?").use {
            it.setInt(1, count)
            it.setLong(2, if (count >= 5) time + 900000 else 0L)
            it.setLong(3, id)
            it.executeUpdate()
        }
        return when {
            ok -> session(id)
            count >= 5 -> GateReply("wait", seconds = 900)
            else -> GateReply("invalid")
        }
    }
}

internal val accountGate = AccountGate()

internal fun Route.accountGateRoutes(owner: (ApplicationCall) -> Long) {
    post("/account-lock") {
        call.response.header(HttpHeaders.CacheControl, "no-store")
        val input = try { call.receive<GateInput>() }
        catch (e: kotlinx.coroutines.CancellationException) { throw e }
        catch (_: Exception) { return@post call.respond(HttpStatusCode.BadRequest) }
        if (input.op !in setOf("status", "enable", "disable", "unlock", "recover", "logout"))
            return@post call.respond(HttpStatusCode.BadRequest)
        call.respond(accountGate.run(owner(call), call.request.headers[SESSION_HEADER].orEmpty(), input))
    }
}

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
internal data class GateInput(val op: String, val proof: String = "", val recovery: String = "", val salt: String = "",
    val remember: Boolean = false, val label: String = "", val target: String = "")

@Serializable
internal data class GateReply(val status: String, val salt: String = "", val token: String = "", val seconds: Int = 0,
    val devices: List<DeviceInfo> = emptyList())

@Serializable
internal data class DeviceInfo(val id: String, val label: String, val seen: Long, val expires: Long, val current: Boolean, val trusted: Boolean)

internal class AccountGate(private val now: () -> Long = System::currentTimeMillis) {
    private val random = SecureRandom()
    private data class Session(val owner: Long, val device: String, val expires: Long)
    private val sessions = mutableMapOf<String, Session>()
    fun secret() = HexFormat.of().formatHex(ByteArray(32).also { random.nextBytes(it) })
    private val hashFormat = Regex("[a-f0-9]{64}")
    private fun digest(value: String) = MessageDigest.getInstance("SHA-256").digest(value.toByteArray())
    private fun key(value: String) = HexFormat.of().formatHex(digest(value))

    // Serialized on the database dispatcher. Sessions deliberately expire on restart.
    suspend fun run(id: Long, token: String, input: GateInput, cookie: String = ""): GateReply =
        withContext(DatabaseManager.dispatcher) {
            DatabaseManager.dataSource.connection.use { db -> execute(db, id, token, input, cookie) }
        }

    private fun session(id: Long, device: String, deadline: Long): GateReply {
        val token = secret()
        sessions[key(token)] = Session(id, device, minOf(now() + 900000L, deadline))
        return GateReply("open", token = token, seconds = 900)
    }

    private fun execute(db: Connection, id: Long, token: String, input: GateInput, cookie: String): GateReply {
        val time = now()
        sessions.entries.removeIf { it.value.expires <= time }
        db.createStatement().use { it.executeUpdate(
            """CREATE TABLE IF NOT EXISTS mini_account_lock(
                owner INTEGER PRIMARY KEY, salt TEXT NOT NULL, verifier BLOB NOT NULL,
                recovery BLOB NOT NULL, attempts INTEGER NOT NULL DEFAULT 0, until_ms INTEGER NOT NULL DEFAULT 0)"""
        ) }
        db.createStatement().use { it.executeUpdate(
            """CREATE TABLE IF NOT EXISTS mini_devices(
                device TEXT PRIMARY KEY, owner INTEGER NOT NULL REFERENCES mini_account_lock(owner) ON DELETE CASCADE,
                label TEXT NOT NULL, seen INTEGER NOT NULL, expires INTEGER NOT NULL, credential TEXT)"""
        ) }
        fun erase(): GateReply {
            db.prepareStatement("DELETE FROM mini_account_lock WHERE owner=?").use {
                it.setLong(1, id)
                it.executeUpdate()
            }
            sessions.entries.removeIf { it.value.owner == id }
            return GateReply("off")
        }
        if (input.op == "forget") return erase()
        val sid = key(token)
        val current = sessions[sid]?.takeIf { it.owner == id }?.device
        val active = current != null
        fun revoke(device: String, others: Boolean = false) {
            val condition = if (others) "device<>?" else "device=?"
            db.prepareStatement("DELETE FROM mini_devices WHERE owner=? AND $condition").use {
                it.setLong(1, id)
                it.setString(2, device)
                it.executeUpdate()
            }
            sessions.entries.removeIf { it.value.owner == id && ((it.value.device == device) != others) }
        }
        if (input.op == "logout" || input.op == "signout") {
            if (current != null) {
                if (input.op == "signout") revoke(current) else sessions.remove(sid)
            }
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
        if (input.op != "status" || current == null) {
            db.prepareStatement("DELETE FROM mini_devices WHERE expires<=?").use {
                it.setLong(1, time)
                it.executeUpdate()
            }
        }
        if (current != null) {
            db.prepareStatement("UPDATE mini_devices SET seen=? WHERE device=? AND seen<?").use {
                it.setLong(1, time)
                it.setString(2, current)
                it.setLong(3, time - 30000L)
                it.executeUpdate()
            }
        }
        if (input.op == "resume" && hashFormat.matches(cookie)) {
            db.prepareStatement("SELECT device,expires FROM mini_devices WHERE owner=? AND credential=? AND expires>?").use {
                it.setLong(1, id)
                it.setString(2, key(cookie))
                it.setLong(3, time)
                it.executeQuery().use { row ->
                    if (row.next()) return session(id, row.getString(1), row.getLong(2))
                }
            }
        }
        if (input.op == "devices" && current != null) {
            val list = mutableListOf<DeviceInfo>()
            db.prepareStatement("SELECT * FROM mini_devices WHERE owner=? ORDER BY seen DESC").use {
                it.setLong(1, id)
                it.executeQuery().use { row ->
                    while (row.next()) {
                        val device = row.getString("device")
                        val trusted = row.getString("credential") != null
                        if (trusted || sessions.values.any { s -> s.device == device }) {
                            list.add(DeviceInfo(device, row.getString("label"), row.getLong("seen"),
                                row.getLong("expires"), device == current, trusted))
                        }
                    }
                }
            }
            return GateReply("open", salt, devices = list)
        }
        if (input.op == "revoke" && current == null) return GateReply("locked", salt)
        if (input.op == "status") return if (active) GateReply("open", salt) else GateReply("locked", salt)
        if (input.op !in setOf("unlock", "disable", "recover", "revoke")) return GateReply("locked", salt)
        if (until > time) return GateReply("wait", seconds = ((until - time + 999) / 1000).toInt())
        val ok = if (input.op == "recover") MessageDigest.isEqual(recovery, digest(input.recovery))
            else MessageDigest.isEqual(verifier, digest(input.proof))
        if (ok && input.op == "revoke" && current != null) {
            if (input.target == "others") revoke(current, true)
            else if (input.target != current && hashFormat.matches(input.target)) revoke(input.target)
            else return GateReply("invalid")
            return GateReply("revoked")
        }
        if (ok && input.op != "unlock") return erase()
        val count = if (ok) 0 else if (until > 0) 1 else attempts + 1
        db.prepareStatement("UPDATE mini_account_lock SET attempts=?, until_ms=? WHERE owner=?").use {
            it.setInt(1, count)
            it.setLong(2, if (count >= 5) time + 900000 else 0L)
            it.setLong(3, id)
            it.executeUpdate()
        }
        return when {
            ok -> {
                val remember = input.remember && hashFormat.matches(cookie)
                val expires = time + if (remember) 2592000000L else 900000L
                val device = secret()
                db.prepareStatement("INSERT INTO mini_devices VALUES(?,?,?,?,?,?)").use {
                    it.setString(1, device)
                    it.setLong(2, id)
                    it.setString(3, input.label.filter { c -> c.isLetterOrDigit() || c in " .-()" }.take(48))
                    it.setLong(4, time)
                    it.setLong(5, expires)
                    it.setString(6, if (remember) key(cookie) else null)
                    it.executeUpdate()
                }
                session(id, device, expires)
            }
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
        if (input.op !in setOf("status", "enable", "disable", "unlock", "recover", "logout", "signout", "devices", "resume", "revoke"))
            return@post call.respond(HttpStatusCode.BadRequest)
        val id = owner(call)
        val name = "__Host-fmb-$id"
        val issue = input.op == "unlock" && input.remember
        val cookie = if (issue) accountGate.secret() else call.request.cookies[name].orEmpty()
        val result = accountGate.run(id, call.request.headers[SESSION_HEADER].orEmpty(), input, cookie)
        if (issue && result.status == "open") {
            call.response.header(HttpHeaders.SetCookie, "$name=$cookie; Max-Age=2592000; Path=/; Secure; HttpOnly; SameSite=Lax")
        } else if (result.status == "off" || input.op == "signout") {
            call.response.header(HttpHeaders.SetCookie, "$name=; Max-Age=0; Path=/; Secure; HttpOnly; SameSite=Lax")
        }
        call.respond(result)
    }
}

package io.github.lightsmit.api

import io.github.lightsmit.storage.DatabaseManager
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.HexFormat

@Serializable
internal data class MobileChallenge(val id: String, val secret: String, val code: String, val expiresIn: Int = 300)
@Serializable
internal data class MobileExchange(val status: String, val token: String? = null)

/** Single-owner beta. Pairings are short-lived in memory; only session digests are durable. */
class MobileAuth(private val owner: Long, private val now: () -> Long = System::currentTimeMillis) {
    private val random = SecureRandom()
    private data class Pairing(val proof: ByteArray, val code: String, val expires: Long,
                               var approvedAtRegistration: Long? = null, var nextPoll: Long = 0)
    private val pairings = mutableMapOf<String, Pairing>()
    private val startLimiter = RateLimiter(12, 60, now)
    private val pollLimiter = RateLimiter(120, 60, now)
    private val promptLimiter = RateLimiter(12, 60, now)
    private val sessionLimiter = RateLimiter(120, 60, now)
    private fun secret(bytes: Int) = Base64.getUrlEncoder().withoutPadding()
        .encodeToString(ByteArray(bytes).also(random::nextBytes))
    private fun digest(value: String) = MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8))
    private fun hash(value: String) = HexFormat.of().formatHex(digest(value))
    private fun clean() { pairings.entries.removeIf { it.value.expires <= now() } }
    private val idFormat = Regex("[A-Za-z0-9_-]{24}")
    private val tokenFormat = Regex("[A-Za-z0-9_-]{43}")
    init {
        require(owner > 0)
        DatabaseManager.dataSource.connection.use { db ->
            db.createStatement().use { s ->
                s.executeUpdate("""CREATE TABLE IF NOT EXISTS mobile_session_v1 (
                    digest TEXT PRIMARY KEY, owner INTEGER NOT NULL REFERENCES bot_users(user_id) ON DELETE CASCADE,
                    expires INTEGER NOT NULL)""")
            }
        }
    }

    @Synchronized
    internal fun start(): MobileChallenge? {
        clean()
        if (!startLimiter.tryAcquire(0) || pairings.size >= 128) return null
        val id = secret(18)
        val proof = secret(32)
        val code = "%06d".format(java.util.Locale.ROOT, random.nextInt(1_000_000))
        pairings[id] = Pairing(digest(proof), code, now() + 300_000)
        return MobileChallenge(id, proof, code)
    }

    @Synchronized
    internal fun prompt(id: String, user: Long): String? {
        clean()
        if (user != owner || !idFormat.matches(id) || !promptLimiter.tryAcquire(user)) return null
        return pairings[id]?.takeUnless { it.approvedAtRegistration != null }?.code
    }

    internal suspend fun confirm(id: String, user: Long): Boolean {
        if (user != owner || !idFormat.matches(id)) return false
        val registration = withContext(DatabaseManager.dispatcher) {
            DatabaseManager.dataSource.connection.use { db ->
                db.prepareStatement("SELECT first_seen_at FROM bot_users WHERE user_id=?").use {
                    it.setLong(1, owner)
                    it.executeQuery().use { row -> if (row.next()) row.getLong(1) else null }
                }
            }
        } ?: return false
        return synchronized(this) {
            clean()
            val entry = pairings[id] ?: return@synchronized false
            if (entry.approvedAtRegistration != null) return@synchronized false
            entry.approvedAtRegistration = registration
            true
        }
    }

    private data class Consumption(val status: String, val registration: Long? = null)

    @Synchronized
    private fun consume(id: String, proof: String): Consumption {
        clean()
        if (!pollLimiter.tryAcquire(0)) return Consumption("slow_down")
        if (!idFormat.matches(id) || !tokenFormat.matches(proof)) return Consumption("expired")
        val entry = pairings[id] ?: return Consumption("expired")
        if (!MessageDigest.isEqual(entry.proof, digest(proof))) return Consumption("expired")
        if (entry.nextPoll > now()) return Consumption("slow_down")
        entry.nextPoll = now() + 3_000
        val registration = entry.approvedAtRegistration ?: return Consumption("pending")
        pairings.remove(id)
        return Consumption("approved", registration)
    }

    internal suspend fun exchange(id: String, proof: String): MobileExchange {
        val consumed = consume(id, proof)
        val registration = consumed.registration ?: return MobileExchange(consumed.status)
        val token = secret(32)
        val created = withContext(DatabaseManager.dispatcher) {
            DatabaseManager.dataSource.connection.use { db ->
                db.prepareStatement("DELETE FROM mobile_session_v1 WHERE expires<=?").use {
                    it.setLong(1, now()); it.executeUpdate()
                }
                // Do not recreate a removed user. Replacing the sole beta session revokes the old one.
                db.autoCommit = false
                try {
                    val stillRegistered = db.prepareStatement("SELECT 1 FROM bot_users WHERE user_id=? AND first_seen_at=?").use {
                        it.setLong(1, owner); it.setLong(2, registration)
                        it.executeQuery().use { row -> row.next() }
                    }
                    if (!stillRegistered) {
                        db.rollback()
                        return@use false
                    }
                    db.prepareStatement("DELETE FROM mobile_session_v1 WHERE owner=?").use {
                        it.setLong(1, owner); it.executeUpdate()
                    }
                    val inserted = db.prepareStatement("""INSERT INTO mobile_session_v1(digest, owner, expires)
                        SELECT ?, user_id, ? FROM bot_users WHERE user_id=?""").use {
                        it.setString(1, hash(token)); it.setLong(2, now() + 30L * 24 * 3600 * 1000)
                        it.setLong(3, owner); it.executeUpdate() == 1
                    }
                    db.commit()
                    inserted
                } catch (e: Exception) { db.rollback(); throw e }
                finally { db.autoCommit = true }
            }
        }
        return if (created) MobileExchange("approved", token) else MobileExchange("expired")
    }

    internal fun takeSessionRequest() = sessionLimiter.tryAcquire(0)
    internal suspend fun authenticate(token: String): Long? {
        if (!tokenFormat.matches(token)) return null
        return withContext(DatabaseManager.dispatcher) {
            DatabaseManager.dataSource.connection.use { db ->
                db.prepareStatement("""SELECT s.owner FROM mobile_session_v1 s JOIN bot_users u ON u.user_id=s.owner
                    WHERE s.digest=? AND s.owner=? AND s.expires>?""").use {
                    it.setString(1, hash(token)); it.setLong(2, owner); it.setLong(3, now())
                    it.executeQuery().use { row -> if (row.next()) row.getLong(1) else null }
                }
            }
        }
    }
    internal suspend fun revoke(token: String) {
        if (!tokenFormat.matches(token)) return
        withContext(DatabaseManager.dispatcher) {
            DatabaseManager.dataSource.connection.use { db ->
                db.prepareStatement("DELETE FROM mobile_session_v1 WHERE digest=? AND owner=?").use {
                    it.setString(1, hash(token)); it.setLong(2, owner); it.executeUpdate()
                }
            }
        }
    }
}

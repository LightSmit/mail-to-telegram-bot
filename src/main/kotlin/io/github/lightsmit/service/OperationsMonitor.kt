package io.github.lightsmit.service

import io.github.lightsmit.security.BackupArchive
import io.github.lightsmit.storage.DatabaseManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.slf4j.LoggerFactory
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.sql.Connection
import java.time.Duration
import java.time.Instant

internal enum class Severity { OK, WARNING, CRITICAL }
internal data class OpsStatus(val level: Severity, val detail: String)

internal object DeliveryCheck {
    // Count only primary deliveries. Future digests and retry backoff are intentional.
    // The existing status index excludes the entire SENT history.
    private const val SQL = """
        SELECT MIN(CASE WHEN status = 'PROCESSING' THEN COALESCE(locked_at, updated_at)
                        WHEN status IN ('PENDING','RETRY') THEN next_attempt_at END) AS oldest,
               COUNT(CASE WHEN status = 'DEAD' THEN 1 END) AS failed
        FROM mail_notification_outbox
        WHERE operation = 'SEND_NOTIFICATION'
          AND status IN ('PENDING','RETRY','PROCESSING','DEAD')
          AND (status <> 'DEAD' OR updated_at > ?)
    """

    fun read(connection: Connection, now: Instant): OpsStatus =
        connection.prepareStatement(SQL).use { stmt ->
            stmt.setLong(1, now.minusSeconds(900).toEpochMilli())
            stmt.executeQuery().use { rows ->
                check(rows.next())
                val oldest = rows.getLong("oldest")
                val minutes = if (rows.wasNull()) 0L else
                    Duration.between(Instant.ofEpochMilli(oldest), now).toMinutes().coerceAtLeast(0L)
                val failed = rows.getLong("failed")
                when {
                    minutes >= 15 || failed >= 3 -> Severity.CRITICAL
                    minutes >= 5 || failed > 0 -> Severity.WARNING
                    else -> Severity.OK
                }.let { level ->
                    OpsStatus(level, if (level == Severity.OK)
                        "Задержек от 5 минут нет. За последние 15 минут новых окончательных ошибок нет."
                    else "Ожидание после срока отправки или начала обработки до $minutes мин. " +
                        "Окончательных ошибок за 15 мин. — $failed.")
                }
            }
        }
}

internal object BackupCheck {
    private val fileName = Regex("""mail-bot-\d{4}-\d{2}-\d{2}_\d{6}_\d{3}-[0-9a-fA-F-]{36}\.db\.gz\.enc""")
    private val magic = BackupArchive.MAGIC.toByteArray(Charsets.US_ASCII)

    // Read only the published archive header. The snapshot and the key stay untouched.
    fun read(folder: Path, now: Instant): OpsStatus {
        if (Files.notExists(folder, NOFOLLOW_LINKS))
            return OpsStatus(Severity.CRITICAL, "Каталог резервных копий отсутствует.")
        check(Files.isDirectory(folder, NOFOLLOW_LINKS))
        val latest = Files.list(folder).use { paths ->
            paths.iterator().asSequence()
                .filter { fileName.matches(it.fileName.toString()) && Files.isRegularFile(it, NOFOLLOW_LINKS) }
                .maxByOrNull { Files.getLastModifiedTime(it, NOFOLLOW_LINKS).toMillis() }
        } ?: return OpsStatus(Severity.CRITICAL, "Нет зашифрованных резервных копий.")
        if (Files.size(latest) <= magic.size + 12L + 16L ||
            !Files.newInputStream(latest, NOFOLLOW_LINKS).use { it.readNBytes(magic.size).contentEquals(magic) })
            return OpsStatus(Severity.CRITICAL, "Проверьте размер и заголовок последнего архива.")
        val age = Duration.between(Files.getLastModifiedTime(latest, NOFOLLOW_LINKS).toInstant(), now)
        if (age < Duration.ofMinutes(-5))
            return OpsStatus(Severity.WARNING, "Дата последней копии в будущем. Проверьте часы VPS.")
        val hours = age.toHours().coerceAtLeast(0L)
        val level = when {
            hours >= 48 -> Severity.CRITICAL
            hours >= 26 -> Severity.WARNING
            else -> Severity.OK
        }
        return OpsStatus(level, "Возраст последней локальной копии — $hours ч.")
    }
}

/** Single coroutine. Track only confirmed sends and keep each recipient independent. */
internal class OpsAlerts(private val send: suspend (Long, String) -> Unit) {
    private data class Last(val severity: Severity, val time: Instant)
    private val sent = mutableMapOf<Pair<Long, String>, Last>()

    suspend fun report(id: Long, topic: String, status: OpsStatus, now: Instant) {
        val key = id to topic
        val last = sent[key]
        val level = status.level
        if (level == Severity.OK && last == null) return
        if (last != null && level == last.severity) {
            val interval = Duration.ofHours(if (level == Severity.CRITICAL) 1L else 6L)
            if (now >= last.time && Duration.between(last.time, now) < interval) return
        }
        val title = when (level) {
            Severity.OK -> "✅ Показатели в норме"
            Severity.WARNING -> "⚠️ Предупреждение"
            Severity.CRITICAL -> "🔴 Критично"
        }
        send(id, "$title · $topic\n${status.detail}")
        if (level == Severity.OK) sent.remove(key) else sent[key] = Last(level, now)
    }
}

internal class OperationsMonitor(
    adminChatIds: Set<Long>,
    private val folder: Path,
    send: suspend (Long, String) -> Unit,
) {
    private val logger = LoggerFactory.getLogger(OperationsMonitor::class.java)
    private val recipients = adminChatIds.filter { it > 0 }
    private val alerts = OpsAlerts(send)

    suspend fun run() {
        if (recipients.isEmpty()) {
            logger.warn("Operations monitor has no private admin recipients, logging only")
        } else logger.info("Operations monitor started for {} private admin(s)", recipients.size)
        delay(60_000L)
        while (currentCoroutineContext().isActive) {
            inspect("Доставка писем") {
                withContext(DatabaseManager.dispatcher) {
                    DatabaseManager.dataSource.connection.use { DeliveryCheck.read(it, Instant.now()) }
                }
            }
            inspect("Резервные копии") {
                withContext(Dispatchers.IO) { BackupCheck.read(folder, Instant.now()) }
            }
            delay(60_000L)
        }
    }

    private suspend fun inspect(topic: String, read: suspend () -> OpsStatus) {
        val status = try {
            withTimeoutOrNull(20_000L) { read() } ?: error("timeout")
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            logger.warn("Operations check failed for {} ({})", topic, e.javaClass.simpleName)
            OpsStatus(Severity.CRITICAL, "Не удалось выполнить проверку. Проверьте журнал бота.")
        }
        if (recipients.isEmpty() && status.level != Severity.OK) logger.warn("{} — {}", topic, status.detail)
        for (id in recipients) {
            try {
                withTimeoutOrNull(15_000L) { alerts.report(id, topic, status, Instant.now()) }
                    ?: logger.warn("Operations alert timed out for {}", topic)
            } catch (e: Exception) {
                currentCoroutineContext().ensureActive()
                logger.warn("Operations alert failed for {} ({})", topic, e.javaClass.simpleName)
            }
        }
    }
}

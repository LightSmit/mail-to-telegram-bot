package io.github.lightsmit.service

import io.github.lightsmit.mail.EmailAttachment
import io.github.lightsmit.security.BackupArchive
import io.github.lightsmit.storage.DatabaseManager
import io.github.lightsmit.telegram.TelegramClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.slf4j.LoggerFactory
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.UUID

data class BackupResult(
    val file: Path,
    val sizeBytes: Long,
    val createdAt: Instant,
    val sentToAdmins: Int = 0,
    val targetAdmins: Int = 0,
)

/** A consistent SQLite snapshot, compressed and encrypted before publication or upload. */
class BackupService(
    private val backupDirectory: Path,
    private val telegramClient: TelegramClient,
    private val adminChatIds: Set<Long>,
    private val dailyHour: Int,
    private val keepCopies: Int,
    private val sendToAdmins: Boolean,
    private val backupKey: String? = null,
) {
    private val logger = LoggerFactory.getLogger(BackupService::class.java)
    private val mutex = Mutex()
    private val fileTime = DateTimeFormatter.ofPattern("yyyy-MM-dd_HHmmss_SSS").withZone(ZoneOffset.UTC)

    @Volatile
    var lastBackup: BackupResult? = null
        private set

    init {
        require(dailyHour in 0..23) { "BACKUP_HOUR must be between 0 and 23" }
        require(keepCopies in 1..365) { "BACKUP_KEEP must be between 1 and 365" }
        if (backupKey == null) logger.warn("BACKUP_ENCRYPTION_KEY is missing; backups will be refused until configured")
    }

    /** Бесконечный цикл: ждет BACKUP_HOUR по времени сервера и делает копию. */
    suspend fun runSchedule() {
        while (currentCoroutineContext().isActive) {
            delay(millisUntilNextRun())
            try {
                backupNow(notifyAdmins = sendToAdmins)
            } catch (exception: CancellationException) {
                throw exception
            } catch (exception: Exception) {
                logger.error("Scheduled backup failed", exception)
                notifyAdminsText("⚠️ Не удалось сделать зашифрованный бэкап базы: ${exception.javaClass.simpleName}. Подробности в логе сервера.")
            }
        }
    }

    suspend fun backupNow(notifyAdmins: Boolean): BackupResult = mutex.withLock {
        // Validate the key before creating any snapshot. No plaintext fallback.
        val archive = BackupArchive(backupKey)
        Files.createDirectories(backupDirectory)
        val createdAt = Instant.now()
        val stamp = fileTime.format(createdAt)
        val encrypted = backupDirectory.resolve("mail-bot-$stamp-${UUID.randomUUID()}.db.gz.enc")
        // On POSIX, createTempDirectory uses restrictive permissions. Keep the raw snapshot inside it.
        val work = Files.createTempDirectory(backupDirectory, ".backup-work-")
        val snapshot = work.resolve("snapshot.db")
        val staging = work.resolve("archive.enc")

        try {
            // VACUUM INTO includes committed WAL data in a consistent snapshot.
            withContext(DatabaseManager.dispatcher) {
                DatabaseManager.dataSource.connection.use { connection ->
                    connection.prepareStatement("VACUUM INTO ?").use { statement ->
                        statement.setString(1, snapshot.toAbsolutePath().toString())
                        statement.execute()
                    }
                }
            }
            withContext(Dispatchers.IO) {
                archive.write(snapshot, staging)
                Files.delete(snapshot)
                // Same filesystem: publish only a complete encrypted archive.
                Files.move(staging, encrypted, StandardCopyOption.ATOMIC_MOVE)
                removeOldCopies(encrypted)
            }
        } finally {
            // Cancellation or write failure must not leave the temporary plaintext snapshot behind.
            withContext(NonCancellable + Dispatchers.IO) {
                try {
                    Files.list(work).use { paths -> paths.forEach { Files.deleteIfExists(it) } }
                    Files.deleteIfExists(work)
                } catch (exception: Exception) {
                    logger.error("Backup temporary directory cleanup failed: {}", work.fileName, exception)
                }
            }
        }

        var result = BackupResult(encrypted, Files.size(encrypted), createdAt,
            targetAdmins = if (notifyAdmins) adminChatIds.size else 0)
        lastBackup = result
        logger.info("Encrypted database backup created: {} ({} bytes)", encrypted.fileName, result.sizeBytes)
        if (notifyAdmins) {
            result = result.copy(sentToAdmins = sendToAdmins(result))
            lastBackup = result
            if (result.sentToAdmins < result.targetAdmins) {
                notifyAdminsText(
                    "⚠️ Локальная копия базы создана. Telegram принял архив для " +
                        "${result.sentToAdmins} из ${result.targetAdmins} получателей. Проверьте доставку.",
                )
            }
        }
        result
    }

    private fun removeOldCopies(current: Path) {
        // Never delete legacy .db.gz backups here: first verify a new encrypted backup off-server.
        val copies = Files.list(backupDirectory).use { paths ->
            paths.filter { it != current && Files.isRegularFile(it) && it.fileName.toString().matches(Regex("mail-bot-.*\\.db\\.gz\\.enc")) }
                .sorted(Comparator.reverseOrder())
                .toList()
        }
        copies.drop(keepCopies - 1).forEach { old ->
            try {
                Files.deleteIfExists(old)
            } catch (exception: Exception) {
                logger.warn("Could not remove old encrypted backup: {}", old.fileName, exception)
            }
        }
    }

    private suspend fun sendToAdmins(result: BackupResult): Int {
        var sent = 0
        for (chatId in adminChatIds) {
            try {
                telegramClient.sendAttachment(
                    chatId = chatId,
                    attachment = EmailAttachment(
                        fileName = result.file.fileName.toString(),
                        contentType = "application/octet-stream",
                        sizeBytes = result.sizeBytes,
                        tempFile = result.file,
                    ),
                )
                sent++
                telegramClient.sendMessage(
                    chatId = chatId,
                    text = "🗄 Зашифрованный бэкап: ${result.file.fileName}, ${result.sizeBytes / 1024} КБ.\n" +
                        "Для расшифровки нужен BACKUP_ENCRYPTION_KEY, а для восстановления паролей ящиков — прежний ENCRYPTION_KEY. Храните ключи отдельно.",
                )
            } catch (exception: CancellationException) {
                throw exception
            } catch (exception: Exception) {
                logger.warn("Failed to send backup or confirmation to admin {}: {}", chatId, exception.javaClass.simpleName)
            }
        }
        return sent
    }

    private suspend fun notifyAdminsText(text: String) {
        for (chatId in adminChatIds) {
            try {
                telegramClient.sendMessage(chatId = chatId, text = text)
            } catch (exception: CancellationException) {
                throw exception
            } catch (exception: Exception) {
                logger.warn("Failed to send backup error to admin {}: {}", chatId, exception.javaClass.simpleName)
            }
        }
    }

    private fun millisUntilNextRun(): Long {
        val now = ZonedDateTime.now()
        var next = now.withHour(dailyHour).withMinute(0).withSecond(0).withNano(0)
        if (!next.isAfter(now)) next = next.plusDays(1)
        return Duration.between(now, next).toMillis()
    }
}

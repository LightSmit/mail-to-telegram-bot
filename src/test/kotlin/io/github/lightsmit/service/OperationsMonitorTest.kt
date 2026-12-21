package io.github.lightsmit.service

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.classic.spi.LoggingEvent
import ch.qos.logback.core.ConsoleAppender
import io.github.lightsmit.security.BackupArchive
import kotlinx.coroutines.runBlocking
import org.slf4j.LoggerFactory
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.FileTime
import java.sql.DriverManager
import java.time.Instant
import java.util.Base64
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class OperationsMonitorTest {
    private val now = Instant.parse("2026-12-20T14:00:00Z")

    private fun queue(vararg tasks: String): Severity =
        DriverManager.getConnection("jdbc:sqlite::memory:").use { db ->
            db.createStatement().use { stmt ->
                stmt.execute("CREATE TABLE mail_notification_outbox (" +
                    "operation TEXT, status TEXT, next_attempt_at INTEGER, locked_at INTEGER, updated_at INTEGER)")
                for (task in tasks) stmt.executeUpdate("INSERT INTO mail_notification_outbox VALUES ($task)")
            }
            DeliveryCheck.read(db, now).level
        }

    private fun task(status: String, minutes: Int, locked: Long? = null, op: String = "SEND_NOTIFICATION"): String {
        val time = now.minusSeconds(minutes * 60L).toEpochMilli()
        return "'$op','$status',$time,$locked,$time"
    }

    @Test fun scheduledDigestsRetriesAndEnrichmentDoNotAlert() {
        assertEquals(Severity.OK, queue())
        assertEquals(Severity.OK, queue(task("PENDING", -5), task("RETRY", -1),
            task("DEAD", 18), task("SENT", 500), task("DEAD", 1, op = "ENRICH_NOTIFICATION")))
    }

    @Test fun queueThresholdsUseDueAndLockTimes() {
        assertEquals(Severity.OK, queue(task("PENDING", 4)))
        assertEquals(Severity.WARNING, queue(task("PENDING", 5)))
        assertEquals(Severity.CRITICAL, queue(task("RETRY", 15)))
        assertEquals(Severity.OK, queue(task("PROCESSING", 90, now.toEpochMilli())))
        assertEquals(Severity.CRITICAL, queue(task("PROCESSING", 1, now.minusSeconds(900).toEpochMilli())))
        assertEquals(Severity.WARNING, queue(task("PROCESSING", 5)))
    }

    @Test fun recentFailuresExpireAndEscalate() {
        val failure = task("DEAD", 3)
        assertEquals(Severity.WARNING, queue(failure))
        assertEquals(Severity.CRITICAL, queue(failure, failure, failure))
        assertEquals(Severity.OK, queue(task("DEAD", 15)))
    }

    private fun withBackup(body: (Path, Path) -> Unit) {
        val folder = Files.createTempDirectory("ops-test")
        try {
            val file = folder.resolve("mail-bot-2026-12-20_140000_000-00000000-0000-0000-0000-000000000001.db.gz.enc")
            body(folder, file)
        } finally {
            folder.toFile().deleteRecursively()
        }
    }

    @Test fun readsPublishedBackupAfterRestart() = withBackup { folder, file ->
        val snapshot = Files.writeString(folder.resolve("snapshot.db"), "fixture")
        BackupArchive(Base64.getEncoder().encodeToString(ByteArray(32))).write(snapshot, file)
        for ((hours, state) in listOf(0 to Severity.OK, 25 to Severity.OK,
            26 to Severity.WARNING, 48 to Severity.CRITICAL)) {
            Files.setLastModifiedTime(file, FileTime.from(now.minusSeconds(hours * 3600L)))
            assertEquals(state, BackupCheck.read(folder, now).level)
        }
    }

    @Test fun invalidMissingAndUnpublishedBackupsAreNotHealthy() = withBackup { folder, file ->
        Files.writeString(folder.resolve("archive.enc"), "staging")
        assertEquals(Severity.CRITICAL, BackupCheck.read(folder, now).level)
        Files.write(file, ByteArray(100))
        assertEquals(Severity.CRITICAL, BackupCheck.read(folder, now).level)
        Files.writeString(file, BackupArchive.MAGIC)
        assertEquals(Severity.CRITICAL, BackupCheck.read(folder, now).level)
    }

    @Test fun alertCooldownEscalationAndRecovery() = runBlocking<Unit> {
        val messages = mutableListOf<String>()
        val alerts = OpsAlerts { _, msg -> messages.add(msg) }
        suspend fun event(level: Severity, seconds: Long) =
            alerts.report(7, "queue", OpsStatus(level, "status"), now.plusSeconds(seconds))
        event(Severity.OK, 0)
        event(Severity.WARNING, 1)
        event(Severity.WARNING, 61)
        event(Severity.CRITICAL, 100)
        event(Severity.CRITICAL, 3699)
        event(Severity.CRITICAL, 3700)
        event(Severity.OK, 4000)
        event(Severity.OK, 4060)
        assertEquals(4, messages.size)
        assertTrue(messages.last().contains("в норме"))
    }

    @Test fun failedSendDoesNotSuppressRetryOrOtherRecipients() = runBlocking<Unit> {
        val delivered = mutableListOf<Long>()
        var fail = true
        val alerts = OpsAlerts { id, _ ->
            if (fail) error("test")
            delivered.add(id)
        }
        val state = OpsStatus(Severity.WARNING, "warning")
        assertFailsWith<IllegalStateException> { alerts.report(11, "queue", state, now) }
        fail = false
        alerts.report(11, "queue", state, now)
        alerts.report(22, "queue", state, now)
        alerts.report(11, "backup", state, now)
        alerts.report(11, "queue", state, now.plusSeconds(21_600))
        assertEquals(listOf(11L, 22L, 11L, 11L), delivered)
    }

    @Test fun logbackMasksArgumentsAndStackTraces() {
        val logger = LoggerFactory.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME) as Logger
        @Suppress("UNCHECKED_CAST")
        val appender = logger.getAppender("STDOUT") as ConsoleAppender<ILoggingEvent>
        val event = LoggingEvent("test", logger, Level.ERROR, "mailbox {}",
            IllegalStateException("user+tag@example.net"), arrayOf<Any>("42:host:юзер@пример.рф"))
        event.threadName = "worker-key@example.com"
        val output = String(appender.encoder.encode(event), Charsets.UTF_8)
        assertTrue(output.contains("mailbox [email]"))
        assertTrue(output.contains("IllegalStateException"))
        for (value in listOf("user+tag", "юзер", "worker-key", "@")) assertFalse(value in output)
    }

    @Test fun masksQuotedAndEncodedAddressesButPreservesDiagnostics() {
        val sample = "UID 234 <\"a b\"@example.org>, test%40example.org"
        assertEquals("UID 234 <[email]>, [email]", MaskedLogLayout.mask(sample))
        assertEquals("outbox 42 retry", MaskedLogLayout.mask("outbox 42 retry"))
    }
}

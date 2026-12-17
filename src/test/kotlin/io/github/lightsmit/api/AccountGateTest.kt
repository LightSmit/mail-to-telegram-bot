package io.github.lightsmit.api

import io.github.lightsmit.storage.DatabaseManager
import kotlinx.coroutines.runBlocking
import java.nio.file.Files
import kotlin.test.*

class AccountGateTest {
    private var time = 100L
    private var gate = AccountGate { time }
    private val proof = "a".repeat(64)
    private val code = "b".repeat(64)
    private val enable = GateInput("enable", proof, code, "c".repeat(64))
    private val unlock = GateInput("unlock", proof)
    private val status = GateInput("status")

    private fun scenario(block: suspend () -> Unit) {
        val dir = Files.createTempDirectory("gate-test")
        try {
            DatabaseManager.init(dir.resolve("gate.db"))
            runBlocking { block() }
        } finally {
            DatabaseManager.close()
            dir.toFile().deleteRecursively()
        }
    }

    @Test fun requiresSession() = scenario {
        assertEquals("off", gate.run(1, "", status).status)
        gate.run(1, "", enable)
        assertEquals("locked", gate.run(1, "", status).status)
        assertEquals("locked", gate.run(1, "", enable).status)
        val token = gate.run(1, "", unlock).token
        assertEquals("open", gate.run(1, token, status).status)
        gate.run(2, "", enable)
        assertEquals("locked", gate.run(2, token, status).status)
        time += 900000
        assertEquals("locked", gate.run(1, token, status).status)
    }

    @Test fun persistentLimit() = scenario {
        gate.run(1, "", enable)
        repeat(5) { gate.run(1, "", GateInput("unlock")) }
        gate = AccountGate { time }
        assertEquals("wait", gate.run(1, "", unlock).status)
        time += 900000
        assertEquals("open", gate.run(1, "", unlock).status)
    }

    @Test fun recovery() = scenario {
        gate.run(1, "", enable)
        val token = gate.run(1, "", unlock).token
        assertEquals("invalid", gate.run(1, "", GateInput("recover")).status)
        assertEquals("off", gate.run(1, "", GateInput("recover", recovery = code)).status)
        gate.run(1, "", enable.copy(recovery = proof))
        assertEquals("locked", gate.run(1, token, status).status)
        assertEquals("invalid", gate.run(1, "", GateInput("recover", recovery = code)).status)
    }

    @Test fun logout() = scenario {
        gate.run(1, "", enable)
        val token = gate.run(1, "", unlock).token
        gate.run(1, token, GateInput("logout"))
        assertEquals("locked", gate.run(1, token, status).status)
        assertEquals("off", gate.run(1, "", GateInput("disable", proof)).status)
    }
}

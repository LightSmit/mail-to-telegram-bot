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

    @Test fun rememberedBrowser() = scenario {
        val cookie = gate.secret()
        gate.run(1, "", enable)
        gate.run(2, "", enable)
        gate.run(1, "", unlock.copy(remember = true), cookie)
        gate = AccountGate { time }
        val resume = GateInput("resume")
        assertEquals("locked", gate.run(2, "", resume, cookie).status)
        assertEquals("open", gate.run(1, "", resume, cookie).status)
        time += 2592000000L
        assertEquals("locked", gate.run(1, "", resume, cookie).status)
    }

    @Test fun revokeDevice() = scenario {
        gate.run(1, "", enable)
        val first = gate.run(1, "", unlock).token
        val cookie = gate.secret()
        val second = gate.run(1, "", unlock.copy(remember = true), cookie).token
        val devices = gate.run(1, first, GateInput("devices")).devices
        val target = devices.single { !it.current }.id
        val revoke = GateInput("revoke", target = target)
        assertEquals("invalid", gate.run(1, first, revoke).status)
        assertEquals("revoked", gate.run(1, first, revoke.copy(proof = proof)).status)
        assertEquals("locked", gate.run(1, second, status).status)
        assertEquals("locked", gate.run(1, "", GateInput("resume"), cookie).status)
    }

    @Test fun revokeOthersAndRecover() = scenario {
        gate.run(1, "", enable)
        val cookie = gate.secret()
        val first = gate.run(1, "", unlock.copy(remember = true), cookie).token
        val second = gate.run(1, "", unlock).token
        gate.run(1, first, GateInput("revoke", proof, target = "others"))
        assertEquals("open", gate.run(1, first, status).status)
        assertEquals("locked", gate.run(1, second, status).status)
        gate.run(1, "", GateInput("recover", recovery = code))
        gate.run(1, "", enable)
        assertEquals("locked", gate.run(1, "", GateInput("resume"), cookie).status)
    }
}

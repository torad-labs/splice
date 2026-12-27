package splice.storage.process

import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.util.EnvReader
import splice.core.util.LogSink
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.exists
import kotlin.io.path.readText
import kotlin.io.path.writeText

private const val SERVICE = "/user.slice/user-1000.slice/user@1000.service/app.slice/splice.service"

/** A real agent process with a real child, a stand-in for busctl on PATH, and a /proc and /sys/fs/cgroup of the test's own. */
class AgentScopeTest {
    @TempDir
    lateinit var dir: Path

    private val said = mutableListOf<String>()
    private val asked: Path get() = dir.resolve("asked")
    private val agent by lazy { ProcessBuilder("/bin/sh", "-c", "sleep 60 & echo up; wait").start() }

    @BeforeEach
    fun `the agent runs, and its child too`() {
        assertEquals("up", agent.inputStream.bufferedReader().readLine())
    }

    @AfterEach
    fun `the agent ends`() {
        agent.descendants().forEach { it.destroyForcibly() }
        agent.destroyForcibly()
    }

    @Test
    fun `an agent of a user service moves with its child and keeps a quota of the service's size`() {
        assertTrue(scope(SERVICE, cpuMax = "400000 100000").adopt(agent))
        val words = asked.readText().trim().lines()
        val child = agent.descendants().toList().single().pid()
        assertEquals(listOf("PIDs", "au", "2", "${agent.pid()}", "$child"), words.after("PIDs", 5))
        assertEquals(listOf("Slice", "s", "app-splice-agents.slice"), words.after("Slice", 3))
        assertEquals(listOf("PartOf", "as", "1", "splice.service"), words.after("PartOf", 4))
        assertEquals(listOf("CPUQuotaPerSecUSec", "t", "4000000", "0"), words.after("CPUQuotaPerSecUSec", 4))
        assertEquals("5", words[words.indexOf("fail") + 1])
        assertTrue(words[words.indexOf("fail") - 1].endsWith(".scope"))
    }

    @Test
    fun `a service without a quota gives the agent none`() {
        assertTrue(scope(SERVICE, cpuMax = "max 100000").adopt(agent))
        val words = asked.readText().trim().lines()
        assertFalse("CPUQuotaPerSecUSec" in words)
        assertEquals("4", words[words.indexOf("fail") + 1])
    }

    @Test
    fun `outside a user service nothing is asked of systemd`() {
        for (place in listOf("/", "/user.slice/user-1000.slice/session-2.scope", "/system.slice/splice.service")) {
            assertFalse(scope(place).adopt(agent), place)
        }
        assertFalse(asked.exists())
        assertTrue(agent.isAlive)
    }

    @Test
    fun `a refused move leaves the agent running where it was and says so`() {
        assertFalse(scope(SERVICE, exit = 1).adopt(agent))
        assertTrue(agent.isAlive)
        assertTrue(said.single().contains("stays in splice.service"), said.toString())
    }

    @Test
    fun `a broken cpu limit keeps the live child with its owner`() {
        assertFalse(scope(SERVICE, cpuMax = "2000 0").adopt(agent))
        assertFalse(asked.exists())
        assertTrue(agent.isAlive)
    }

    private fun List<String>.after(word: String, count: Int) = subList(indexOf(word), indexOf(word) + count)

    private fun scope(cgroup: String, cpuMax: String = "max 100000", exit: Int = 0): AgentScope {
        val proc = dir.resolve("proc")
        proc.resolve("self").createDirectories().resolve("cgroup").writeText("0::$cgroup\n")
        val cgroups = dir.resolve("cgroup")
        cgroups.resolve(cgroup.removePrefix("/")).createDirectories().resolve("cpu.max").writeText("$cpuMax\n")
        val bin = dir.resolve("bin").createDirectories()
        val busctl = bin.resolve("busctl")
        busctl.writeText("#!/bin/sh\nprintf '%s\\n' \"\$@\" > '$asked'\nexit $exit\n")
        assertTrue(busctl.toFile().setExecutable(true))
        assertTrue(Files.isExecutable(busctl))
        val env = EnvReader { name -> bin.toString().takeIf { name == "PATH" } }
        return AgentScope(LogSink { said += it }, env, LinuxProc(proc), cgroups)
    }
}

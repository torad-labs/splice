package splice.app.modes

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import splice.app.cli.AdminSupport
import splice.app.mods.ModFolderCheck
import splice.app.mods.install.ModBun
import splice.app.mods.run.ModEvent
import splice.app.mods.run.ModHostScript
import splice.app.mods.run.ModLine
import splice.app.mods.run.ModLineReader
import splice.core.config.StatePaths
import splice.core.util.JsonScalars
import splice.harness.agent.AgentSession
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import kotlin.io.path.ExperimentalPathApi
import kotlin.io.path.deleteRecursively

/** Only a private copy and selected runtime files enter a disposable user/pid/network namespace.
 *  Absence or refusal of any sandbox primitive is a failed load, never a direct spawn. */
internal class ProjectSandbox(paths: StatePaths) {
    private val bun = ModBun(paths.envReader)
    private val host = ModHostScript(paths.modsDir)
    private val slots = Semaphore(WORKERS)

    @OptIn(ExperimentalPathApi::class)
    fun run(source: ProjectSource, session: AgentSession, head: String, request: JsonObject? = null): JsonObject {
        check(slots.tryAcquire())
        try {
            val directory = Files.createTempDirectory("splice-worker-")
            return try {
                source.files.forEach { (file, bytes) ->
                    val target = directory.resolve(file)
                    Files.createDirectories(target.parent)
                    Files.write(target, bytes)
                }
                val server = if (source.jar) {
                    null
                } else {
                    val manifest = ModFolderCheck(directory).check().requireManifest()
                    checkNotNull(JsonScalars.str(manifest, "name"))
                }
                val start = buildJsonObject {
                    put("type", "start")
                    put("session", session.id)
                    put("model", session.model)
                    put("caller", session.caller)
                    put("head", head)
                }
                val reply = exchange(command(directory, server), start, request)
                if (server == null) reply else JsonObject(reply + ("server" to JsonPrimitive(server)))
            } finally {
                directory.deleteRecursively()
            }
        } finally {
            slots.release()
        }
    }

    private fun namespace(directory: Path): MutableList<String> {
        val args = mutableListOf(
            "/usr/bin/bwrap", "--unshare-all", "--unshare-user", "--disable-userns",
            "--new-session", "--die-with-parent",
            "--cap-drop", "ALL", "--clearenv", ENVIRONMENT, "HOME", "/tmp",
            "--dev", "/dev", "--proc", "/proc", "--size", "33554432", "--tmpfs", "/tmp",
            READ_ONLY, directory.toString(), PACKAGE_ROOT, "--chdir", PACKAGE_ROOT,
            READ_ONLY, "/usr/bin/prlimit", "/prlimit",
        )
        for (lib in listOf("/lib", "/lib64", "/usr/lib", "/usr/lib64")) {
            args.addAll(listOf("--ro-bind-try", lib, lib))
        }
        return args
    }

    private fun command(directory: Path, server: String?): ProcessBuilder {
        val args = namespace(directory)
        // Apply the process ceiling within the isolated UID. Outside it, unrelated threads of
        // the daemon user would count against the worker before bwrap could even start.
        val limits = listOf("--", "/prlimit", "--cpu=8", "--nofile=128", "--nproc=64", "--fsize=8388608", "--")
        if (server == null) {
            val runtime = Path.of(System.getProperty("java.home")).toRealPath()
            val jar = checkNotNull(AdminSupport.selfJar()).toRealPath()
            args.addAll(
                listOf(
                    READ_ONLY, runtime.toString(), "/runtime", READ_ONLY, jar.toString(), "/splice.jar",
                    "--ro-bind-try", "/etc/java-21-openjdk", "/etc/java-21-openjdk",
                ) + limits + listOf(
                    "/runtime/bin/java",
                    "-Xmx96m",
                    "-XX:+UseSerialGC",
                    "-XX:ActiveProcessorCount=2",
                    "-jar",
                    "/splice.jar",
                    PROJECT_WORKER_COMMAND,
                ),
            )
        } else {
            val runtime = checkNotNull(bun.runtimeFor(null))
            runtime.env.forEach { (key, value) -> args.addAll(listOf(ENVIRONMENT, key, value)) }
            args.addAll(
                listOf(
                    READ_ONLY, runtime.executable.toRealPath().toString(), "/bun",
                    READ_ONLY, host.install(folder = true).toString(), "/host.ts",
                    ENVIRONMENT, "SPLICE_MOD_NAME", server, ENVIRONMENT, "SPLICE_MOD_ROOT", PACKAGE_ROOT,
                    ENVIRONMENT, "SPLICE_MOD_DATA", "/tmp/data",
                ) + limits + listOf(
                    "/bun",
                    "--config=/dev/null",
                    "--no-env-file",
                    "--no-install",
                    "/host.ts",
                ),
            )
        }
        return ProcessBuilder(args).apply {
            environment().clear()
            redirectError(ProcessBuilder.Redirect.DISCARD)
        }
    }

    private fun exchange(command: ProcessBuilder, start: JsonObject, request: JsonObject?): JsonObject {
        val child = command.start()
        val deadline = CompletableFuture.delayedExecutor(WORKER_SECONDS, TimeUnit.SECONDS)
        deadline.execute { if (child.isAlive) child.destroyForcibly() }
        try {
            val output = child.outputStream
            check(ModLine.write(output, start))
            var declarations: JsonObject? = null
            ModLineReader(child.inputStream).drain { line ->
                val message = checkNotNull(line?.let(ModLine::decode))
                when (JsonScalars.str(message, "type")) {
                    "ready" -> {
                        // The Bun ready frame precedes mod.start. Its lifecycle acknowledgement
                        // proves that registration and startup have both completed.
                        declarations = message
                        if ("events" in message) {
                            check(ModLine.write(output, ModEvent("mod.start", null, JsonObject(emptyMap())).message()))
                        }
                    }
                    "handled" -> {
                        if (request == null) return checkNotNull(declarations)
                        check(ModLine.write(output, request))
                    }
                    "result" -> if (request != null) return message
                    "error", "timeout", "load-failed", "call" -> throw IOException("project worker refused request")
                }
            }
            throw IOException("project worker stopped before replying")
        } finally {
            child.destroyForcibly()
            child.waitFor()
            child.inputStream.close()
            child.outputStream.close()
        }
    }
}

// Bound simultaneous work and wall time, including constructors and registration.
private const val WORKERS = 4

// why: cap a stuck worker even when it consumes no CPU.
private const val WORKER_SECONDS = 10L
private const val READ_ONLY = "--ro-bind"
private const val ENVIRONMENT = "--setenv"
private const val PACKAGE_ROOT = "/source"

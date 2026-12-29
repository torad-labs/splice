// A home folder with one live session cut by a plan limit, in the client's own shape, and a program on the PATH that
// stands in for seatd and writes down how it was called. Every text here is made up.
package splice.app.control.wake

import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant

internal const val STOPPED_SESSION = "11111111-2222-4333-8444-555555555555"

internal class StoppedSessionHome(private val home: Path) {
    val calls: Path get() = home.resolve("calls")

    /** seatd as its CLI answers `resolve` and `inbox send`. A `seatd-pipe` beside it makes it an install to use. */
    fun standInSeatd(): Path {
        val bin = Files.createDirectories(home.resolve("bin"))
        val script = """
            #!/bin/sh
            echo "${'$'}*" >> "$calls"
            case "${'$'}2" in
              resolve) echo '{"ok":true,"command":"resolve","result":{"seat":"made-up-seat"}}' ;;
              inbox) echo '{"ok":true,"command":"inbox","result":{}}' ;;
              *) exit 2 ;;
            esac
        """.trimIndent() + "\n"
        listOf("seatd" to script, "seatd-pipe" to "#!/bin/sh\nexit 0\n").forEach { (name, text) ->
            check(Files.writeString(bin.resolve(name), text).toFile().setExecutable(true))
        }
        return bin
    }

    /** A live session, [pid]'s own, whose conversation a limit cut after a tool's result, or with [midWork] false at
     *  the prompt itself. */
    fun register(
        session: String = STOPPED_SESSION,
        pid: Long = ProcessHandle.current().pid(),
        midWork: Boolean = true,
    ): Path {
        val now = System.currentTimeMillis()
        val registry = Files.createDirectories(home.resolve(".claude/sessions"))
        Files.writeString(
            registry.resolve("$pid.json"),
            """{"pid":$pid,"sessionId":"$session","startedAt":$now,"updatedAt":$now,"status":"idle"}""",
        )
        fun line(secondsAgo: Long, type: String, message: String, more: String = "") =
            """{"type":"$type","isSidechain":false,$more"message":$message,""" +
                """"timestamp":"${Instant.ofEpochMilli(now - secondsAgo * 1_000)}"}"""
        val call = """{"type":"tool_use","id":"t1","name":"Bash","input":{}}"""
        val result = """{"type":"tool_result","tool_use_id":"t1","content":"built"}"""
        val limit = """{"type":"text","text":"You've hit your usage limit. Try again in 5 minutes."}"""
        val work = listOf(
            line(620, "assistant", """{"id":"m1","model":"made-up","content":[$call]}"""),
            line(610, "user", """{"role":"user","content":[$result]}"""),
        )
        val project = Files.createDirectories(home.resolve(".claude/projects/made-up"))
        Files.write(
            project.resolve("$session.jsonl"),
            listOf(line(630, "user", """{"role":"user","content":"Build it"}""")) + work.filter { midWork } + line(
                600,
                "assistant",
                """{"id":"m2","model":"<synthetic>","content":[$limit]}""",
                more = """"error":"rate_limit","isApiErrorMessage":true,""",
            ),
        )
        return registry
    }
}

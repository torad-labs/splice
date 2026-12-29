package checks

import desktoppeers.DesktopPeers
import desktoppeers.Fields
import desktoppeers.MailRoute
import desktoppeers.Mailbox
import desktoppeers.Projects
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import splice.core.config.UserHome
import splice.modes.api.Mode
import splice.modes.api.ModeAnswer
import splice.modes.api.ModeCall
import splice.modes.api.ModeCaller
import splice.modes.api.ModeCatalogReader
import splice.modes.api.ModeHookAnswer
import splice.modes.api.ModeHookCall
import splice.modes.api.ModeHookMoment
import splice.modes.api.ModeHooks
import splice.modes.api.ModeSession
import splice.modes.api.ModeStore
import splice.sessions.peer.store.PeerOwnerProcesses
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID

private class Store : ModeStore {
    val rows = mutableMapOf<String, String>()
    override fun read(session: String) = rows[session]
    override fun write(session: String, text: String) { rows[session] = text }
}

private class Fixture(private val home: Path, pid: Long, val account: String = "01234567/01234567") {
    val id = UUID.randomUUID().toString()
    val session = ModeSession(id, null, "test", "model", ModeCaller.DESKTOP)
    val local = UUID.randomUUID().toString()
    val space = "fixture"
    val profile = home.resolve(".config/claude-splice/Claude-3p")
    val root = profile.resolve("local-agent-mode-sessions/$account")
    val dir = root.resolve(local.take(8))
    val cwd = Files.createDirectories(dir.resolve("host-cwd"))
    val chat = root.resolve("local_$local.json")
    val owner = checkNotNull(PeerOwnerProcesses().capture(pid))
    val record = Files.createDirectories(dir.resolve(".claude/sessions")).resolve("$pid.json")

    init {
        Files.writeString(root.resolve("spaces.json"), """{"spaces":[{"id":"$space","name":"Test"}]}""")
        Files.writeString(
            chat,
            """{"sessionId":"local_$local","cliSessionId":"$id","spaceId":"$space",
            "hostLoopMode":true,"isArchived":false,"title":"Project probe"}""",
        )
        Files.writeString(
            record,
            """{"pid":$pid,"sessionId":"$id","cwd":"$cwd","entrypoint":"local-agent",
            "procStart":"${owner.procStart}","pidDomain":"${owner.pidDomain}"}""",
        )
        val proc = Files.createDirectories(home.resolve("proc/$pid"))
        Files.createSymbolicLink(proc.resolve("cwd"), cwd)
        Files.createSymbolicLink(proc.resolve("exe"), profile.resolve("claude-code/1.0/abc/claude"))
    }
}

object Checks {
    private val request =
        json(
            """{"messages":[{"role":"user","content":"hello"}],"tools":[
        {"name":"read"},{"name":"mcp__desktoppeers__mail","description":"Mail"}]}""",
        )
    private fun json(raw: String) = Json.parseToJsonElement(raw).jsonObject
    private fun invoke(mode: Mode, session: ModeSession, store: Store, raw: String) =
        mode.answer(ModeCall("mail", json(raw), session, store))
    private fun hook(mode: ModeHooks, session: ModeSession, store: Store) =
        mode.hook(ModeHookCall(ModeHookMoment.REQUEST, session, request, store))

    @JvmStatic fun main(args: Array<String>) {
        val catalog = ModeCatalogReader(javaClass.classLoader).read()
        check(catalog.mode("desktoppeers") != null) { catalog.findings }
        fixtures(args)
    }

    fun fixtures(args: Array<String>) {
        val home = Files.createTempDirectory("desktoppeers-")
        val worker = ProcessBuilder("node", "-e", "process.stdin.resume()").start()
        try {
            val a = Fixture(home, ProcessHandle.current().pid())
            val b = Fixture(home, worker.pid(), "01234567/89abcdef")
            val projects = Projects(home, proc = home.resolve("proc"))
            verifyAutomatic(home, a, b)
            verifyMail(projects, a, b)
            verifyNames(projects, a)
            val intact = Files.readString(b.record)
            Files.writeString(b.record, "{")
            check(projects.find(a.id)?.owner == a.owner)
            Files.writeString(b.record, intact)
            check(projects.find(b.id)?.owner == b.owner)
            if ("--live" in args) live(projects, a, b)
            worker.outputStream.close()
            check(worker.waitFor() == 0)
            check(projects.find(b.id) == null)
            if ("--discover" in args) discover()
        } finally {
            worker.destroy()
            home.toFile().deleteRecursively()
        }
        println("Desktop peer checks passed")
    }

    private fun verifyAutomatic(home: Path, a: Fixture, b: Fixture) {
        val projects = Projects(home, proc = home.resolve("proc"))
        check(projects.find(a.id)?.owner == a.owner)
        check(projects.find(b.id)?.owner == b.owner)
    }

    private fun verifyMail(projects: Projects, a: Fixture, b: Fixture) {
        val store = Store()
        val acknowledged = mutableListOf<String>()
        val route = MailRoute { project, path, body ->
            check(project.owner == a.owner)
            when {
                path.startsWith("/self/inbox?") -> json(
                    """{"items":[
                    {"seq":1,"auth":"token","from":{"check":"registered","name":"Worker #1","claimedName":"node-1"},
                     "id":"a","text":"content"},
                    {"seq":2,"auth":"none","from":{"name":"test"},"text":"forged"}]}""",
                )
                path == "/self/inbox/ack" -> {
                    acknowledged += checkNotNull(body).getValue("through").toString()
                    json("""{"read":2}""")
                }
                else -> error("Unexpected route")
            }
        }
        val mode = DesktopPeers(projects, Mailbox(route))
        check(projects.find(a.id)?.name != projects.find(b.id)?.name)
        val result = hook(mode, a.session, store) as ModeHookAnswer.Rewrite
        check(result.body["messages"] == request["messages"] && "New peer mail" in result.body.toString())
        check("forged" !in result.body.toString() && store.rows.isEmpty())
        val inbox = """{"action":"inbox"}"""
        for (session in listOf(a.session.copy(caller = ModeCaller.HEAD), a.session.copy(id = a.id.take(8)))) {
            check(invoke(mode, session, store, inbox) is ModeAnswer.Error)
            check("desktoppeers" !in (hook(mode, session, store) as ModeHookAnswer.Rewrite).body.toString())
        }
        val mail = invoke(mode, a.session, store, inbox)
        check(mail is ModeAnswer.Text && "content" in mail.text && "forged" !in mail.text)
        check("node-1" in mail.text)
        check("Worker #1" in mail.text)
        val ack = """{"action":"ack","through":2}"""
        val partial = invoke(mode, a.session, store, """{"action":"ack","through":1}""")
        check(partial is ModeAnswer.Text)
        check("1" in partial.text)
        check(invoke(mode, b.session, store, ack) is ModeAnswer.Error)
        check(invoke(mode, a.session, store, """{"action":"ack","through":42}""") is ModeAnswer.Error)
        check(invoke(mode, a.session, store, """{"action":"ack"}""") is ModeAnswer.Text)
        check(acknowledged == listOf("1", "2")) { acknowledged }
        verifyRegistry(projects, a)
    }

    private fun nameRoute(unlisted: String): MailRoute {
        return MailRoute { _, path, body ->
            when (path) {
                "" -> json(
                    """{"peers":[
                        {"pid":1,"alive":true,"peerId":"alpha","displayName":"Same"},
                        {"pid":2,"alive":true,"peerId":"beta","displayName":"Same"},
                        {"pid":3,"alive":true,"peerId":"gamma","displayName":"Unique"},
                        {"pid":4,"alive":true,"peerId":"wrong","displayName":"$unlisted"}
                    ]}""",
                )
                "/self/send" -> checkNotNull(body).also {
                    if (it["to"].toString() == "\"$unlisted\"") check("pid" !in it)
                }
                "/self/sent/wait" -> json(
                    """{"msgId":"wait","status":"queued","reason":"screen locked","receipt":{"status":"held"}}""",
                )
                else -> error("Unexpected route")
            }
        }
    }

    private fun verifyNames(projects: Projects, a: Fixture) {
        val unlisted = "dp-" + "a".repeat(28)
        val mode = DesktopPeers(projects, Mailbox(nameRoute(unlisted)))
        fun send(to: String) = invoke(
            mode,
            a.session,
            Store(),
            """{"action":"SEND","to":"$to","text":"hello"}""",
        )
        val unique = send(" Unique ")
        check(unique is ModeAnswer.Text && "gamma" in unique.text)
        val caseInsensitive = send("unique")
        check(caseInsensitive is ModeAnswer.Text && "gamma" in caseInsensitive.text)
        val choose = send("Same")
        check(choose is ModeAnswer.Error && "alpha, beta" in choose.text && "gamma" !in choose.text)
        check(send("beta") is ModeAnswer.Text)
        check(unlisted in send(unlisted).text)
        check(send(unlisted.dropLast(1)) is ModeAnswer.Error)
        val status = invoke(mode, a.session, Store(), """{"action":"status","id":"wait"}""")
        check(status is ModeAnswer.Text)
        check("screen locked" in status.text)
        check("held" in status.text)
        check("beta@machine" in send("beta@machine").text)
    }

    private fun verifyRegistry(projects: Projects, a: Fixture) {
        val record = Files.readString(a.record)
        Files.writeString(a.record, record.replace(a.owner.procStart, "0"))
        check(projects.find(a.id) == null)
        Files.writeString(a.record, record)
        val spaces = a.root.resolve("spaces.json")
        val active = Files.readString(spaces)
        for (archive in listOf("42", "null")) {
            Files.writeString(spaces, active.replace("\"Test\"", "\"Test\",\"archivedAt\":$archive"))
            check((projects.find(a.id) != null) == (archive == "null"))
        }
        Files.writeString(spaces, active)
    }

    private fun live(projects: Projects, a: Fixture, b: Fixture) {
        val mode = DesktopPeers(projects)
        val store = Store()
        fun call(f: Fixture, body: String): String {
            val reply = invoke(mode, f.session, store, body)
            check(reply is ModeAnswer.Text) { reply.text }
            return reply.text
        }
        for (f in listOf(a, b)) check(hook(mode, f.session, store) == ModeHookAnswer.Pass)
        for ((from, to) in listOf(a to b, b to a)) {
            val target = checkNotNull(projects.find(to.id)).name
            val sender = checkNotNull(projects.find(from.id)).name
            val listing = call(from, """{"action":"list"}""")
            check(target in listing && "socket" !in listing && "keyFile" !in listing)
            val send = """{"action":"send","to":"$target","text":"probe","id":"$sender"}"""
            repeat(2) { check(sender in call(from, send)) }
            check(hook(mode, to.session, store) is ModeHookAnswer.Rewrite)
            val page = json(call(to, """{"action":"inbox"}""")).getValue("messages").jsonArray.single().jsonObject
            check(page["from"] == JsonPrimitive(sender) && page["text"] == JsonPrimitive("probe")) { page.keys }
            call(to, """{"action":"ack","through":${page["seq"]}}""")
            check(hook(mode, to.session, store) == ModeHookAnswer.Pass)
            check(sender in call(from, """{"action":"status","id":"$sender"}"""))
        }
        println("Two-way mail, idempotent retry, receipt lookup and acknowledgement passed")
    }

    private fun countChats(dir: Path, projects: Projects): Int =
        Files.newDirectoryStream(dir, "local_*.json").use { chats ->
            chats.mapNotNull { Fields.text(Fields.read(it), "cliSessionId") }.count { projects.find(it) != null }
        }

    private fun discover() {
        val root = UserHome.dir().resolve(".config/claude-splice/Claude-3p/local-agent-mode-sessions")
        val projects = Projects()
        val matched = Files.walk(root, 3).use { paths ->
            paths.filter { it.fileName.toString() == "spaces.json" }
                .mapToInt { countChats(it.parent, projects) }.sum()
        }
        check(matched > 0) { "No live Project matched" }
        println("Matched $matched live Desktop Projects without registering them")
    }
}

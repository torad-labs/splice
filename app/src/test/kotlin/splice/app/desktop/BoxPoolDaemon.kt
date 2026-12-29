// The daemon the dynamic pool tests share: provider `box`, whose members are the runtimes upstreams.json names.
package splice.app.desktop

import splice.app.Daemon
import splice.head.awaitListening
import splice.storage.config.StatePaths
import splice.topology.TopologyLoader
import java.nio.file.Files
import java.nio.file.Path

/** Starts a daemon over [root]'s splice.toml, with [selectors] added to `[providers.box]`, and returns once [control]
 *  and [team] listen. upstreams.json in [root] is the caller's to write; a daemon that does not come up is stopped. */
internal suspend fun bootBoxPool(
    root: Path,
    paths: StatePaths,
    control: Int,
    team: Int,
    selectors: String = "",
): Daemon {
    val key = Files.writeString(root.resolve("box.key"), "fixture-provider-key")
    val toml = """
        [daemon]
        control_port = $control
        [server]
        listen = "127.0.0.1:$team"
        commands = ["box"]
        [server.upstreams.box]
        file = "upstreams.json"
        every_seconds = 1
        [providers.box]
        dialect = "openai-chat"
        auth = { kind = "api-key", file = "$key" }
        health_seconds = 1
    """.trimIndent() + "\n" + selectors
    val config = Files.writeString(root.resolve("splice.toml"), toml)
    val topology = TopologyLoader.loadForBoot(config).topology
    val daemon = Daemon(topology, statePaths = paths, log = {}, topologyPath = config)
    var listening = false
    try {
        daemon.start()
        awaitListening(control, team)
        listening = true
        return daemon
    } finally {
        if (!listening) daemon.stop()
    }
}

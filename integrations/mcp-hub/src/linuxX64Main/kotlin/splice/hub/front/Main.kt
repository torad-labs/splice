// splice-mcp-front: the one place sessions send MCP calls. It holds the port and every session's stream, checks the
// bearer, and routes calls to holders. The daemon only says where servers run and starts them, so a daemon swap
// never touches a session's connection.
//
//   splice-mcp-front --hub <state>/mcp-hub --control-port <port> [--port <port>]
//
// The listening socket is systemd's when LISTEN_FDS says so (one TCP socket, fd 3), else --port on 127.0.0.1. Files in
// the hub folder: access-key (the bearer sessions present, written by the daemon) and front.json (this front's own
// state: routes, sessions, initialized holders, generation-bound relay ledgers, and target drain contracts). The daemon's management key is <state>/mgmt-key.
@file:OptIn(ExperimentalForeignApi::class)

package splice.hub.front

import kotlinx.cinterop.ExperimentalForeignApi
import platform.posix.exit
import splice.hub.lifecycle.Front
import splice.hub.lifecycle.HubFiles

fun main(args: Array<String>) {
    val opts = args.toList().chunked(2).filter { it.size == 2 }.associate { it[0] to it[1] }
    val hub = opts["--hub"]
    val control = opts["--control-port"]?.toIntOrNull()
    if (hub == null || control == null) {
        HubFiles("").say("usage: splice-mcp-front --hub <dir> --control-port <port> [--port <port>]")
        exit(USAGE)
        return
    }
    exit(Front(hub, control, opts["--port"]?.toIntOrNull(), opts["--resume"], args.toList()).run())
}

private const val USAGE = 2

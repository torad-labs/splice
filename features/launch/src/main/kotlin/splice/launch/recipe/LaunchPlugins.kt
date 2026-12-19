// NEW: immutable constructor-injected collaborator bundle for LaunchService and LaunchRoutes (Wave 6-A).
package splice.launch.recipe

import splice.client.ManagedSettings
import splice.client.mcp.McpHubLaunch
import splice.client.mcp.OwnMcpLaunch
import splice.launch.LaunchNotices
import splice.launch.RemoteCommands

/** Optional collaborators plugged into [LaunchService] and [LaunchRoutes] at construction. */
public data class LaunchPlugins(
    /** What an organisation manages for a command's config tree and this machine, which can set telemetry of its own:
     *  the platform's managed settings, their drop-ins and the tree's remote settings (#791). Claude Code's own on this
     *  machine; a test passes one over a folder of its own so it never reads the machine's. */
    public val managed: ManagedSettings = ManagedSettings(),
    /** Native login owner guard refusing launches while a login owns the destination tree. */
    public val loginGuard: LaunchLoginGuard? = null,
    /** MCP hub step 6: every server the hub runs for this launch, handed to Claude Code with --mcp-config under its
     *  own name, plus --plugin-dir-no-mcp where a plugin's servers all run there. A launch through the wrapped
     *  `claude` falls back to the V4-445 file of hosted user servers. Null runs every launch over its own servers. */
    public val hubLaunch: McpHubLaunch? = null,
    /** The MCP servers the daemon answers itself (a mode whose kind is mcp), added to every launch whatever the hub
     *  carries of the person's own. Null adds none. */
    public val ownMcp: OwnMcpLaunch? = null,
    /** Optional post-recipe attachment hook (such as per-launch Mod MCP configs or peer bindings). */
    public val peerLaunch: LaunchService.PeerLaunch? = null,
    /** Where the daemon keeps the launch's mod settings. */
    public val launchNotices: LaunchNotices? = null,
    /** LAN share: the commands another machine serves, launched when a name no head here carries is asked for.
     *  Null launches heads only. */
    public val remotes: RemoteCommands? = null,
    /** gpt-speed: the speeds each head's launch offers as /fast and /ultrafast. Null offers none, and every head keeps
     *  Claude Code's own /fast. */
    public val speeds: LaunchSpeeds? = null,
    /** door-default: the `claude` command's launch while it is on the door. Null launches `claude` on its head. */
    public val door: ClaudeDoor? = null,
    /** Optional launch-proof attachment for routes that bind a local recipe to its daemon door grant. */
    public val proof: LaunchProof? = null,
)

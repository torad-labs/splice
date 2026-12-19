package splice.server.caller

import io.ktor.server.application.ApplicationCall
import splice.core.client.LAUNCH_OWNER_HEADER
import splice.core.client.LocalLaunchHeaders
import splice.core.turn.ToolSurfacePolicyResolver
import splice.core.turn.TurnLifecycleIdentity
import splice.core.turn.TurnLifecycleKind
import splice.core.turn.TurnLifecycleObserver
import splice.core.turn.TurnLifecycleSource
import splice.core.turn.TurnLifecycleStart
import splice.server.OpenAiRoute
import splice.server.chat.OpenAiToolSurfaceEdits

/** Set before opening the listener. Observation is optional and never changes policy or admission. */
public class NativeChatAccess {
    @Volatile
    public var policyResolver: ToolSurfacePolicyResolver? = null

    @Volatile
    public var lifecycleSource: TurnLifecycleSource? = null

    /** Admission has verified this key and command. Resolve only against the authenticated principal. */
    internal fun resolve(call: ApplicationCall, asked: OpenAiRoute.Asked): OpenAiToolSurfaceEdits? {
        val headers = call.request.headers
        val session = headers.getAll(LocalLaunchHeaders.SESSION)?.singleOrNull() ?: return null
        val owner = headers.getAll(LAUNCH_OWNER_HEADER)?.singleOrNull() ?: return null
        val principal = TurnIdentity.of(call, asked.key)
        return policyResolver
            ?.resolveNative(session, owner, principal.actor.prefix, principal.person, asked.command.name)
            ?.let(::OpenAiToolSurfaceEdits)
    }

    /** Begin observing a local, non-delegated native chat request whose principal admission verified. */
    internal fun begin(
        call: ApplicationCall,
        asked: OpenAiRoute.Asked,
        model: String?,
        principal: NativePrincipal,
    ): TurnLifecycleObserver? {
        val source = lifecycleSource ?: return null
        val raw = call.request.headers
        val headers = raw.entries().filter { LocalLaunchHeaders.lifecycleHeader(it.key) }
            .associate { it.key to it.value }
        val start = TurnLifecycleStart(
            identity = TurnLifecycleIdentity(
                sessionId = raw.getAll(LocalLaunchHeaders.SESSION)?.singleOrNull(),
                launchOwner = raw.getAll(LAUNCH_OWNER_HEADER)?.singleOrNull(),
                head = asked.command.name,
                caller = null,
                model = model,
            ),
            kind = TurnLifecycleKind.NATIVE_CHAT,
            headers = headers,
            native = splice.core.turn.NativePrincipal(principal.keyId, principal.person, principal.command),
        )
        return source.begin(start)
    }
}

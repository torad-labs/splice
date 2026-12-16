package splice.server.caller

import io.ktor.server.application.ApplicationCall
import splice.core.client.LAUNCH_OWNER_HEADER
import splice.core.client.LocalLaunchHeaders
import splice.core.turn.ToolSurfacePolicyResolver
import splice.server.OpenAiRoute
import splice.server.chat.OpenAiToolSurfaceEdits

/** Set before opening the listener. Gym correlation is optional and cannot grant or lift policy. */
public class NativeChatAccess {
    @Volatile
    public var policyResolver: ToolSurfacePolicyResolver? = null

    /** Admission has verified this key and command. Resolve only against the authenticated principal. */
    internal fun resolve(call: ApplicationCall, asked: OpenAiRoute.Asked): OpenAiToolSurfaceEdits? {
        val headers = call.request.headers
        val session = headers.getAll(LocalLaunchHeaders.GYM_SESSION)?.singleOrNull() ?: return null
        val owner = headers.getAll(LAUNCH_OWNER_HEADER)?.singleOrNull() ?: return null
        val principal = TurnIdentity.of(call, asked.key)
        return policyResolver
            ?.resolveNative(session, owner, principal.actor.prefix, principal.person, asked.command.name)
            ?.let(::OpenAiToolSurfaceEdits)
    }
}

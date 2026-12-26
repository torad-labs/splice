// PORT-OF: daemon/control/.../api/auth/AuthRoutes.kt (removeAccount, relabelAccount, respondMutation) — the
// console's account-edit slice: remove a pooled account, or give it a new label.
package splice.accounts

import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import splice.accounts.claude.ClaudeLoginPlaceId
import splice.accounts.claude.ClaudeLoginPlaces
import splice.accounts.claude.ClaudeLoginPlacesSource
import splice.accounts.signin.AccountMutation
import splice.accounts.signin.ConsoleAccountsSource
import splice.http.JsonBody

public class AccountEditRoutes(
    private val resolver: AccountHeadResolver,
    /** Read at CALL time, like the sign-in routes' port — see [ConsoleAccountsSource]. */
    private val accounts: ConsoleAccountsSource,
    private val native: ClaudeLoginPlacesSource = ClaudeLoginPlacesSource { null },
) {
    private val jsonBody = JsonBody()

    private sealed class Target {
        data class Pool(val id: String) : Target()
        data class Native(val place: ClaudeLoginPlaceId, val owner: ClaudeLoginPlaces) : Target()
    }

    /** Legacy labels are safe only when they cannot name a native place as well as a pooled login. Only a native place
     *  of this key that holds [label] makes one ambiguous: until Nov 30, 2026 any Claude login asked for a target, so
     *  Sign out on a provider with no native place at all answered 409 that its label named one. */
    private suspend fun target(call: ApplicationCall, head: AccountHead, label: String): Target? {
        val owner = native()
        val places = owner?.places().orEmpty().filter { it.head == head.key }
        val kinds = call.request.queryParameters.getAll("target_kind")
        val ids = call.request.queryParameters.getAll("target_id")
        val kind = kinds?.singleOrNull()
        return when {
            kinds == null && ids == null -> legacyTarget(call, label, places.any { it.id.wire == label })
            ids?.singleOrNull() != label || kind !in listOf("native", "pool") -> {
                AccountReplies.respondError(
                    call,
                    "target_kind and target_id must name this login",
                    HttpStatusCode.BadRequest,
                )
                null
            }
            kind == "pool" -> Target.Pool(label)
            else -> nativeTarget(call, owner, places.singleOrNull { it.id.wire == label }?.id)
        }
    }

    private suspend fun legacyTarget(call: ApplicationCall, label: String, requiresTarget: Boolean): Target? {
        if (!requiresTarget) return Target.Pool(label)
        AccountReplies.respondError(
            call,
            "'$label' names a native login place; specify its target kind and id before editing it",
            HttpStatusCode.Conflict,
        )
        return null
    }

    private suspend fun nativeTarget(
        call: ApplicationCall,
        owner: ClaudeLoginPlaces?,
        place: ClaudeLoginPlaceId?,
    ): Target? {
        if (place != null && owner != null) return Target.Native(place, owner)
        AccountReplies.respondError(call, "native login target is missing or ambiguous", HttpStatusCode.Conflict)
        return null
    }

    /** DELETE /api/auth/{head}/accounts/{label} (FEATURES.md §6): removes a pooled account. */
    public suspend fun removeAccount(call: ApplicationCall) {
        val key = call.parameters["head"].orEmpty()
        val head = resolver.resolveOrRespond(call, key) ?: return
        val label = call.parameters[AccountReplies.LABEL_FIELD].orEmpty()
        val target = target(call, head, label) ?: return
        val result = when (target) {
            is Target.Pool -> {
                val port = accounts() ?: return AccountReplies.respondUnwired(call, AccountReplies.ACCOUNTS_PORT)
                port.removeAccount(head.key, target.id, head.restart)
            }
            is Target.Native -> target.owner.remove(target.place)
        }
        respondMutation(call, result)
    }

    /** PATCH changes a display name ("name") or explicitly moves a stored selector ("label"), never both. */
    public suspend fun relabelAccount(call: ApplicationCall) {
        val key = call.parameters["head"].orEmpty()
        val head = resolver.resolveOrRespond(call, key) ?: return
        val label = call.parameters[AccountReplies.LABEL_FIELD].orEmpty()
        val target = target(call, head, label) ?: return
        rename(call, head, target)
    }

    private suspend fun rename(call: ApplicationCall, head: AccountHead, target: Target) {
        val body = jsonBody.parse(call)
        val name = AccountReplies.stringField(body, "name")
        val newLabel = AccountReplies.stringField(body, AccountReplies.LABEL_FIELD)
        if ("name" in body.orEmpty() && AccountReplies.LABEL_FIELD in body.orEmpty()) {
            return AccountReplies.respondError(call, "choose a name or a label", HttpStatusCode.BadRequest)
        }
        val value = name ?: newLabel
        if (value.isNullOrBlank()) {
            return AccountReplies.respondError(
                call,
                "body must contain a nonblank 'name' or 'label'",
                HttpStatusCode.BadRequest,
            )
        }
        val result = when (target) {
            is Target.Pool -> {
                val port = accounts() ?: return AccountReplies.respondUnwired(call, AccountReplies.ACCOUNTS_PORT)
                if (name != null) {
                    port.nameAccount(head.key, target.id, name, head.restart)
                } else {
                    port.relabelAccount(head.key, target.id, value, head.restart)
                }
            }
            is Target.Native -> target.owner.relabel(target.place, value)
        }
        respondMutation(call, result)
    }

    private suspend fun respondMutation(call: ApplicationCall, result: AccountMutation) {
        when (result) {
            AccountMutation.Ok -> AccountReplies.respond(call, "{}")
            AccountMutation.UnknownHead -> AccountReplies.respondError(call, "unknown head", HttpStatusCode.NotFound)
            // The head is real, so this is a bad request about it rather than a missing head.
            is AccountMutation.UnsupportedAuthKind -> AccountReplies.respondError(
                call,
                "this command's accounts cannot be edited here (auth kind '${result.kind}')",
                HttpStatusCode.BadRequest,
            )
            is AccountMutation.Refused -> AccountReplies.respondError(call, result.reason, HttpStatusCode.BadRequest)
        }
    }
}

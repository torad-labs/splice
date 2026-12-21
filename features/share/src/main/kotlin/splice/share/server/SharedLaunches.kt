// NEW: LAN share (docs/specs/lan-share.md). What a command another machine runs needs from this one to launch Claude
// Code: the head's models as a session here gets them (picker, tiers and pinned model), its client timeout, and where
// its logins are signed in. No credential, token or file is in it. The other machine's address chooses with two
// params, and this machine applies them here: `auth=` must name one of the head's logins, and `models=` narrows every
// part of the models to the ones it lists. A login or a model the head lacks is refused, naming what it has, so a typo
// is said when the command launches, never found out as a session on the wrong login or model.
package splice.share.server

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import splice.core.server.SharedHead
import splice.core.server.SharedLaunch
import splice.core.server.SharedLaunchRead
import splice.core.server.SharedModels
import splice.core.server.SharedSignIn
import splice.core.util.JsonScalars
import splice.core.wire.HttpStatus
import splice.launch.LaunchModels
import splice.launch.LaunchSpec
import splice.launch.PICKER_VALUE

public class SharedLaunches(private val machine: String) {
    /** [head]'s launch for an address that named login [auth] and models [models] (`a,b`), each when it did. */
    public fun of(head: SharedHead, spec: LaunchSpec?, auth: String?, models: String?): SharedLaunchRead {
        if (spec == null) {
            return SharedLaunchRead.Refused(HttpStatus.NOT_FOUND, "${head.command} on $machine launches nothing")
        }
        val wanted = models?.split(',')?.map(String::trim)?.filter(String::isNotEmpty).orEmpty().distinct()
        val why = auth?.takeIf { it !in head.logins() }?.let { noLogin(head, it, head.logins()) }
            ?: wanted.firstOrNull { it !in spec.models.availableModelIds }?.let { noModel(head, it, spec) }
        if (why != null) return SharedLaunchRead.Refused(HttpStatus.BAD_REQUEST, why)
        val shown = if (wanted.isEmpty()) spec.models else narrowed(spec.models, wanted.toSet())
        val signIn = SharedSignIn(spec.signIn.loginCommand, spec.signIn.signInLabel)
        val gateway = spec.gateway
        val launch = SharedLaunch(
            machine,
            head.command,
            head.key,
            wire(shown),
            gateway.apiTimeoutMs,
            signIn,
            gateway.clientModels,
        )
        return SharedLaunchRead.Read(launch)
    }

    /** What an address naming [login], which [head] lacks, is told. */
    private fun noLogin(head: SharedHead, login: String, logins: List<String>): String {
        val has = logins.joinToString(", ").ifEmpty { "none" }
        return "${head.command} on $machine has no login named '$login'; it has $has"
    }

    private fun noModel(head: SharedHead, model: String, spec: LaunchSpec): String {
        val has = spec.models.availableModelIds.joinToString(", ")
        return "${head.command} on $machine has no model named '$model'; it has $has"
    }

    /** [models] with every part that names a model kept to [keep]: the offered list, labels, picker rows, tier slots,
     *  tier candidates, presented overrides and client spellings. A pinned model outside it gives way to the first
     *  one kept, so the session opens on a model the address asked for. */
    private fun narrowed(models: LaunchModels, keep: Set<String>): LaunchModels {
        val offered = models.availableModelIds.filter(keep::contains)
        val tiers = models.tiers
        val picker = (models.modelOptionsCache as? JsonArray)?.let { rows ->
            JsonArray(rows.filter { row -> JsonScalars.str(row as? JsonObject, PICKER_VALUE) in keep })
        }
        return models.copy(
            pinnedModel = models.pinnedModel.takeIf(keep::contains) ?: offered.first(),
            availableModelIds = offered,
            modelLabels = models.modelLabels.filterKeys(keep::contains),
            modelOptionsCache = picker ?: models.modelOptionsCache,
            tiers = tiers.copy(
                byTier = tiers.byTier.filterValues(keep::contains),
                candidates = tiers.candidates?.filter(keep::contains),
                modelOverrides = tiers.modelOverrides.filterValues(keep::contains),
                spelled = tiers.spelled.filterKeys(keep::contains),
            ),
        )
    }

    private fun wire(models: LaunchModels): SharedModels = SharedModels(
        models.pinnedModel,
        models.availableModelIds,
        models.modelLabels,
        models.contextWindow,
        models.modelOptionsCache,
        models.tiers.byTier,
        models.tiers.candidates,
        models.tiers.modelOverrides,
        models.tiers.spelled,
        models.discoveryPrefix,
    )
}

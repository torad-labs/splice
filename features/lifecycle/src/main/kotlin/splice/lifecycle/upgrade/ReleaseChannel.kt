// NEW: the newest release on an update channel, read from the releases list splice.torad.ai publishes (Oct 13, moved off
// GitHub's list on Oct 31 with the downloads). One reader for the three places that ask: the daemon's updater
// (UpgradeAuto), `splice upgrade --check` and the console's Check (UpgradeChecks) on the beta channel, so they never
// disagree about what is newest. /latest/ on the site never follows a prerelease, which is why the beta channel reads
// this list instead. The list keeps the shape of GitHub's: tag_name, prerelease and draft per release.
package splice.lifecycle.upgrade

import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import splice.core.json.SpliceJson
import splice.core.util.EnvReader
import splice.core.util.JsonScalars
import splice.core.util.SafeFailureText
import splice.lifecycle.release.ReleaseDirectories
import splice.storage.install.ReleaseOrder

public class ReleaseChannel internal constructor(
    private val env: EnvReader,
    private val fetch: UpgradeFetch = JdkUpgradeFetch(),
) {
    private val json = SpliceJson.ignoreUnknown

    /** The highest published version on the channel: never a draft, and a prerelease only when [beta]. */
    internal fun newest(beta: Boolean): Upgraded<String> {
        val listUrl = "${ReleaseUrls.site(env)}/releases.json"
        val body = try {
            fetch(listUrl)
        } catch (failed: UpgradeFetchFailed) {
            return Upgraded.Refused("reading the releases list failed: ${failed.why}")
        }
        val releases = try {
            body?.let { json.parseToJsonElement(String(it)) as? JsonArray }
        } catch (cut: SerializationException) {
            return Upgraded.Refused("the releases list is not JSON: ${SafeFailureText.render(cut)}")
        }
        val newest = releases.orEmpty().mapNotNull { it as? JsonObject }
            .filter { JsonScalars.str(it, "draft") == "false" }
            .filter { beta || JsonScalars.str(it, "prerelease") == "false" }
            .mapNotNull { JsonScalars.str(it, "tag_name")?.removePrefix("v") }
            .filter(ReleaseDirectories::isVersion)
            .maxByOrNull(::ReleaseOrder)
        return newest?.let { Upgraded.Ok(it) } ?: Upgraded.Refused("the releases list names no release on this channel")
    }
}

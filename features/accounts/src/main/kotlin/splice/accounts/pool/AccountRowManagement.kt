// NEW: account edit capabilities and the label a row is shown by share one roster presentation boundary.
package splice.accounts.pool

import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import splice.core.topology.AuthKindRegistry

// why: the label the edit routes name a command's first OAuth account by (OAuthAccountFiles reserves it).
internal const val PRIMARY_ID = "primary"

/** A first OAuth account the console may edit: its [name], when a person gave it one, and whether it is [removable]. */
internal data class FirstAccountEdit(val name: String?, val removable: Boolean)

/** What a row lets a person do to its account, and the [id] the edit routes name it by (null: no edit target). */
internal data class RowEdit(val canRename: Boolean, val canRemove: Boolean, val id: String?)

internal class AccountRowManagement {
    /** A signed-out added slot can still own a quota or a refused link. An empty first slot owns nothing.
     *  A proved ref is named in splice's own store, even without an editable credential. */
    fun edit(row: JoinedAccount, first: FirstAccountEdit?): RowEdit {
        val target = target(row, first)
        return if (row.authExclusion.ref != null) target.copy(canRename = true) else target
    }

    private fun target(row: JoinedAccount, first: FirstAccountEdit?): RowEdit {
        val present = row.flags.credentialPresent
        return when {
            !hasEditRoute(row) -> RowEdit(false, false, null)
            row.label != null && !row.primary -> RowEdit(present, true, row.label)
            first != null -> {
                val owned = first.removable && (present || row.authExclusion.refusal != null)
                RowEdit(present, owned, row.label ?: PRIMARY_ID)
            }
            else -> RowEdit(false, false, row.label)
        }
    }

    /** A gateway pool can be served without a head. Only a file-backed OAuth login with one
     *  unambiguous provider and selector can be addressed by the provider edit routes. */
    private fun hasEditRoute(row: JoinedAccount): Boolean {
        if (row.heads.isNotEmpty()) return true
        if (row.credential.path.isNullOrBlank() || !AuthKindRegistry.isOAuth(row.credential.kind)) return false
        return row.gatewayLabels.values.singleOrNull() == (row.label ?: PRIMARY_ID)
    }

    /** [verified]: the credential proved which account it is, its ref read from the vendor and not a stored label. */
    fun write(into: JsonObjectBuilder, name: AccountName, verified: Boolean, edit: RowEdit) {
        name.write(into)
        into.put("identity_verified", verified)
        into.put("can_remove", edit.canRemove)
        into.put("can_rename", edit.canRename)
        if (edit.id != null) {
            into.putJsonObject("edit_target") {
                put("kind", "pool")
                put("id", edit.id)
            }
        } else {
            into.put("edit_target", null as String?)
        }
    }
}

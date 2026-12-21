// NEW: Oct 10, 2026 — the first account of a ChatGPT, Grok, Kimi or Muse command can be renamed and removed like the
// accounts added after it (BUILD row "Accounts: rename or remove an account"). Its credential file stays where the
// command reads it. A rename stores a name only, the shape Claude's rename already has, because the first file can
// be the vendor CLI's own and splice never writes its own fields into that. A remove deletes the file only when it is
// splice's own; a file the provider config points at on purpose (auth.file) is shared, and keeps its refusal.
// CREDENTIAL-WRITE-EXEMPT[2026-10-10]: only splice-owned slot aliases are written or moved here.
// Each .name holds display text, never a credential or vendor JSON to merge onto.
package splice.oauth

import splice.core.auth.AccountDisplayName
import splice.core.config.UserHome
import splice.core.topology.AuthKind
import splice.storage.io.SecureFile
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path

/** Display metadata belongs to the slot; neither a name nor a vendor-provided identity is a filename. */
internal class OAuthNames {
    fun file(dir: Path, label: String): Path = dir.resolve("$label.name")

    fun read(dir: Path, label: String): String? {
        val alias = file(dir, label)
        if (!Files.isRegularFile(alias, LinkOption.NOFOLLOW_LINKS)) return null
        return AccountDisplayName().stored(Files.readString(alias))
    }

    fun move(dir: Path, label: String, newLabel: String) {
        val alias = file(dir, label)
        if (label != newLabel && Files.isRegularFile(alias, LinkOption.NOFOLLOW_LINKS)) {
            Files.move(alias, file(dir, newLabel))
        }
    }

    fun write(dir: Path, label: String, name: String, selectors: Set<String>) {
        val display = AccountDisplayName().stored(name) ?: throw OAuthAccountRefused("invalid OAuth account name")
        // Compare against selectors already on disk. Display text never supplies a path, even for a lookup.
        val isSelector = display == PRIMARY || display in selectors
        if (display != label && isSelector) {
            throw OAuthAccountRefused("an OAuth account is already labeled '$display'")
        }
        Files.createDirectories(dir)
        SecureFile.writeAtomic0600(file(dir, label), display)
    }
}

public class OAuthPrimaryAccount(private val files: OAuthAccountFiles = OAuthAccountFiles()) {

    /** Only a proven absence permits Add to claim the first slot. */
    public fun labelForAdd(primaryFile: Path): String? =
        if (Files.notExists(primaryFile, LinkOption.NOFOLLOW_LINKS)) null else AUTO

    /** Discovery supplies the credential path itself, not the primary path of an added login. */
    public fun name(kind: AuthKind.OAuth, credential: Path, label: String = PRIMARY): String? =
        if (label == PRIMARY) {
            OAuthNames().read(files.poolDir(kind, credential), PRIMARY)
        } else {
            files.validation.requireLabel(label)
            OAuthNames().read(credential.parent, label)
        }

    public fun rename(kind: AuthKind.OAuth, primaryFile: Path, name: String, label: String = PRIMARY) {
        val dir = files.poolDir(kind, primaryFile)
        val exists = if (label == PRIMARY) {
            Files.isRegularFile(primaryFile)
        } else {
            files.validation.requireLabel(label)
            Files.isRegularFile(dir.resolve("$label$JSON_SUFFIX"), LinkOption.NOFOLLOW_LINKS)
        }
        if (!exists) throw OAuthAccountRefused("no OAuth account labeled '$label'")
        OAuthNames().write(dir, label, name, files.occupiedLabels(kind, primaryFile))
    }

    /** Whether [primaryFile] is not splice's own default for [kind]: a file the provider config names on purpose,
     *  which the vendor's own CLI also reads. */
    public fun shared(kind: AuthKind.OAuth, primaryFile: Path): Boolean =
        kind.defaultAuthFile?.let { Path.of(UserHome.expand(it)).normalize() } != primaryFile.normalize()

    /** Deletes the first account's credential and its name, refused for a [shared] file. True when a credential
     *  existed to remove. */
    public suspend fun remove(kind: AuthKind.OAuth, primaryFile: Path): Boolean {
        if (shared(kind, primaryFile)) {
            throw OAuthAccountRefused("this account's file is shared with the provider's own CLI; sign out there")
        }
        return files.edits.removeSlot(primaryFile, files.poolDir(kind, primaryFile), PRIMARY)
    }
}

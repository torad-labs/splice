// Opt-in canonical user MCP registry stored in Splice's state folder (`mcp-registry.json`).
// Holds MCP server definitions the user explicitly imported from Claude Code, Claude Desktop,
// Antigravity (agy), or Codex so Splice can host and sync them across every connected harness.
package splice.storage.mcp

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import splice.core.mcp.McpHarness
import splice.core.mcp.McpImportSource
import splice.core.mcp.McpRegistryNames
import splice.core.util.HandledFailures
import splice.core.util.JsonScalars
import splice.storage.config.StatePaths
import splice.storage.io.SecureFile
import splice.storage.io.TopologyFileLock
import splice.storage.io.TopologyFileTarget
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.security.MessageDigest
import java.util.HexFormat

public const val MCP_REGISTRY_FILE_NAME: String = "mcp-registry.json"

// why: 12 hex characters of SHA-256 give content-addressed MCP backups a compact, collision-resistant suffix.
public const val MCP_BACKUP_HASH_CHARS: Int = 12

// why: schema version 1 of the persisted mcp-registry.json envelope.
private const val MCP_REGISTRY_SCHEMA_VERSION = 1

private const val MCP_REGISTRY_BACKUP_DIR = "mcp-registry-backups"
private const val MCP_REG_FIELD_VERSION = "version"
private const val MCP_REG_FIELD_SERVERS = "servers"
private const val MCP_REG_FIELD_HARNESSES = "harnesses"
private const val MCP_REG_FIELD_ENTRY = "entry"
private const val MCP_REG_FIELD_SOURCE = "source"
private const val MCP_REG_FIELD_IMPORTED_AT = "imported_at"

/** One server stored in the user's Splice MCP registry. [entry] uses canonical Claude MCP JSON shape. */
public data class McpRegistryRecord(
    val name: String,
    val entry: JsonObject,
    val source: McpImportSource,
    val importedAt: String? = null,
)

/** Snapshot of `<state>/mcp-registry.json`. */
public data class McpRegistrySnapshot(
    val servers: Map<String, McpRegistryRecord> = emptyMap(),
    val harnesses: Set<McpHarness> = emptySet(),
) {
    /** Canonical `name -> entry` JSON map consumed by Splice's MCP planners and host. */
    public fun entryMap(): JsonObject = JsonObject(servers.mapValues { (_, record) -> record.entry })
}

/** Reads and persists `<state>/mcp-registry.json` atomically with owner-only permissions. */
public class McpUserRegistry(private val paths: StatePaths) {
    private val json = Json {
        ignoreUnknownKeys = true
        prettyPrint = true
    }
    private val names = McpRegistryNames()

    public val file: Path = paths.stateDir.resolve(MCP_REGISTRY_FILE_NAME)

    /** What the file holds when a change starts: its text (null when there is no file) and that text as JSON. */
    private data class Stored(val text: String?, val root: JsonObject)

    /** Tolerant read: absent, unreadable or malformed registry reads as empty. */
    public fun read(): McpRegistrySnapshot =
        snapshot(readTextOrNull()?.let { JsonScalars.objectOrNull(json, it) } ?: JsonObject(emptyMap()))

    /** Fail-closed read for mutating operations: refuses to wipe an existing malformed or unreadable registry. */
    public fun readStrict(): McpRegistrySnapshot = snapshot(stored().root)

    /** Only a file proven absent is an empty registry; a link whose target is gone is not. */
    private fun stored(): Stored {
        if (Files.notExists(file, LinkOption.NOFOLLOW_LINKS)) return Stored(null, JsonObject(emptyMap()))
        val text = Files.readString(file)
        val root = if (text.isBlank()) JsonObject(emptyMap()) else JsonScalars.objectOrNull(json, text)
        if (root == null) throw IOException("Malformed MCP registry: $file")
        unsupported(root)?.let { throw IOException(it) }
        return Stored(text, root)
    }

    /** Why a change can't be written over [root] without losing what it holds, or null when it can. */
    private fun unsupported(root: JsonObject): String? {
        val version = root[MCP_REG_FIELD_VERSION] ?: JsonPrimitive(MCP_REGISTRY_SCHEMA_VERSION)
        val servers = root[MCP_REG_FIELD_SERVERS] ?: JsonObject(emptyMap())
        val harnesses = root[MCP_REG_FIELD_HARNESSES] ?: JsonArray(emptyList())
        return when {
            version != JsonPrimitive(MCP_REGISTRY_SCHEMA_VERSION) ->
                "MCP registry $file has version $version, which a newer splice wrote; upgrade splice to change it"
            servers !is JsonObject || harnesses !is JsonArray -> "Malformed MCP registry: $file"
            else -> null
        }
    }

    private fun snapshot(root: JsonObject): McpRegistrySnapshot = McpRegistrySnapshot(
        servers = parseServers(root[MCP_REG_FIELD_SERVERS] as? JsonObject),
        harnesses = parseHarnesses(root[MCP_REG_FIELD_HARNESSES] as? JsonArray),
    )

    private fun readTextOrNull(): String? = try {
        if (Files.isRegularFile(file)) Files.readString(file) else null
    } catch (failure: IOException) {
        HandledFailures.record("mcp_registry.read", failure)
        null
    }

    /** Canonical `name -> entry` JSON map of all user-imported servers. */
    public fun entries(): JsonObject = read().entryMap()

    /** Merges [records] and [harnesses] into the persisted registry and returns the updated snapshot. The file's lock
     *  spans the read and the write, so two changes at once both land. */
    public fun merge(
        records: List<McpRegistryRecord>,
        harnesses: Set<McpHarness> = emptySet(),
    ): McpRegistrySnapshot {
        Files.createDirectories(file.parent)
        return TopologyFileLock.held(file) {
            val stored = stored()
            val existing = snapshot(stored.root)
            val updated = McpRegistrySnapshot(
                existing.servers + records.associateBy(McpRegistryRecord::name),
                existing.harnesses + harnesses,
            )
            save(updated, stored)
            updated
        }
    }

    /** Records [harnesses] as connected without altering stored servers. */
    public fun rememberHarnesses(harnesses: Set<McpHarness>): McpRegistrySnapshot = merge(emptyList(), harnesses)

    /** Atomically writes [snapshot] (0600), keeping an owner-only backup of the text it replaces. */
    private fun save(snapshot: McpRegistrySnapshot, stored: Stored) {
        val rendered = json.encodeToString(JsonObject.serializer(), encode(snapshot, stored.root)) + "\n"
        if (stored.text == rendered) return
        if (stored.text != null) writeBackup(stored.text)
        SecureFile.writeAtomic0600(TopologyFileTarget.of(file), rendered)
    }

    private fun parseServers(obj: JsonObject?): Map<String, McpRegistryRecord> {
        if (obj == null) return emptyMap()
        val out = LinkedHashMap<String, McpRegistryRecord>()
        obj.forEach { (name, value) ->
            val rec = value as? JsonObject ?: return@forEach
            val entry = rec[MCP_REG_FIELD_ENTRY] as? JsonObject ?: return@forEach
            val source = JsonScalars.str(rec, MCP_REG_FIELD_SOURCE)?.let(names::source) ?: McpImportSource.MANUAL
            val importedAt = JsonScalars.str(rec, MCP_REG_FIELD_IMPORTED_AT)
            out[name] = McpRegistryRecord(name, entry, source, importedAt)
        }
        return out
    }

    private fun parseHarnesses(arr: JsonArray?): Set<McpHarness> =
        arr.orEmpty().mapNotNull(::harness).toSet()

    private fun harness(element: JsonElement): McpHarness? = JsonScalars.str(element)?.let(names::harness)

    /** [snapshot] over [root], the file it came from: a server that did not change, or that this version can't read,
     *  and a harness it doesn't know are written back as they were. */
    private fun encode(snapshot: McpRegistrySnapshot, root: JsonObject): JsonObject = buildJsonObject {
        val before = parseServers(root[MCP_REG_FIELD_SERVERS] as? JsonObject)
        val rawServers = (root[MCP_REG_FIELD_SERVERS] as? JsonObject).orEmpty()
        val rawHarnesses = (root[MCP_REG_FIELD_HARNESSES] as? JsonArray).orEmpty()
        put(MCP_REG_FIELD_VERSION, MCP_REGISTRY_SCHEMA_VERSION)
        putJsonObject(MCP_REG_FIELD_SERVERS) {
            (rawServers.keys + snapshot.servers.keys).sorted().forEach { name ->
                val record = snapshot.servers[name]
                if (record == null || record == before[name]) {
                    put(name, rawServers.getValue(name))
                } else {
                    put(name, encode(record))
                }
            }
        }
        val known = snapshot.harnesses.map { it.wire }.sorted().map(::JsonPrimitive)
        put(MCP_REG_FIELD_HARNESSES, JsonArray(known + rawHarnesses.filter { harness(it) == null }))
    }

    private fun encode(record: McpRegistryRecord): JsonObject = buildJsonObject {
        put(MCP_REG_FIELD_ENTRY, record.entry)
        put(MCP_REG_FIELD_SOURCE, record.source.wire)
        record.importedAt?.let { put(MCP_REG_FIELD_IMPORTED_AT, it) }
    }

    private fun writeBackup(previous: String) {
        val backupDir = paths.stateDir.resolve(MCP_REGISTRY_BACKUP_DIR)
        if (Files.isSymbolicLink(backupDir)) throw IOException("MCP registry backup directory must not be a link")
        SecureFile.ownerOnlyDirectory(backupDir)?.let { reason ->
            throw IOException("MCP registry backup directory is not owner-only: $reason")
        }
        val digest = MessageDigest.getInstance("SHA-256").digest(previous.toByteArray(Charsets.UTF_8))
        val hash = HexFormat.of().formatHex(digest).take(MCP_BACKUP_HASH_CHARS)
        val target = backupDir.resolve("$MCP_REGISTRY_FILE_NAME.bak-$hash")
        if (!Files.exists(target)) SecureFile.writeAtomic0600(target, previous)
    }
}

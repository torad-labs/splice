package splice.lifecycle.seatd

import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.decodeFromJsonElement
import splice.core.GATEWAY_VERSION
import splice.core.install.HostSystem
import splice.core.util.HandledFailures
import splice.lifecycle.release.ReleaseDirectories
import splice.lifecycle.upgrade.ReleaseUrls
import splice.storage.install.seatdPipePinDocument
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path

/** One checked-in asset manifest, copied unchanged into the jar by processResources. */
@Serializable
internal data class SeatdPin(
    val version: String,
    val urlTemplate: String,
    val platforms: Map<String, SeatdAsset>,
    val repository: String,
) {
    fun reviewed(): Boolean =
        !version.endsWith("-unreleased") && ReleaseDirectories.isVersion(version) &&
            platforms.isNotEmpty() && platforms.values.all(SeatdAsset::reviewed)

    fun download(platform: SeatdPlatform, releaseBaseOverride: String? = null): SeatdDownload? =
        platform.key()?.let(platforms::get)?.let { asset ->
            SeatdDownload("${ReleaseUrls.base(GATEWAY_VERSION, releaseBaseOverride)}/${asset.asset}", asset.sha256)
        }
}

@Serializable
internal data class SeatdAsset(val asset: String, val sha256: String) {
    fun reviewed(): Boolean = SEATD_SHA256.matches(sha256) && sha256.any { it != '0' }
}

internal data class SeatdDownload(val url: String, val sha256: String) {
    val receipt: String get() = ".archive-sha256-${sha256.lowercase()}"
}

private val SEATD_SHA256 = Regex("[a-fA-F0-9]{64}")
private const val SEATD_PIN_FILE_PROPERTY = "splice.seatdPinFile"

internal object SeatdPins {
    val bundled: SeatdPin? by lazy {
        try {
            seatdPipePinDocument?.let { Json.decodeFromJsonElement<SeatdPin>(it) }
        } catch (failure: SerializationException) {
            HandledFailures.record("seatd_pin.decode_bundled", failure)
            null
        }
    }

    /** Bundled release pin, or an explicit rehearsal pin file when `-Dsplice.seatdPinFile` is set. */
    fun current(): SeatdPin? {
        val override = System.getProperty(SEATD_PIN_FILE_PROPERTY)?.takeIf(String::isNotBlank) ?: return bundled
        return try {
            Json.decodeFromString<SeatdPin>(Files.readString(Path.of(override)))
        } catch (failure: IOException) {
            HandledFailures.record("seatd_pin.read_override", failure)
            null
        } catch (failure: SerializationException) {
            HandledFailures.record("seatd_pin.decode_override", failure)
            null
        }
    }
}

internal class SeatdPlatform(private val host: HostSystem = HostSystem(), val procRoot: Path = Path.of("/proc")) {
    val os: String get() = host.osName
    val arch: String get() = host.arch
    val linux: Boolean get() = host.os == HostSystem.Os.LINUX

    fun key(): String? = when (host.cpu) {
        HostSystem.Cpu.X86_64 -> named("linux-x86_64", "darwin-x86_64")
        HostSystem.Cpu.ARM64 -> named("linux-aarch64", "darwin-arm64")
        HostSystem.Cpu.OTHER -> null
    }

    private fun named(linuxKey: String, macKey: String): String? = when (host.os) {
        HostSystem.Os.LINUX -> linuxKey
        HostSystem.Os.MAC -> macKey
        HostSystem.Os.WINDOWS, HostSystem.Os.OTHER -> null
    }
}

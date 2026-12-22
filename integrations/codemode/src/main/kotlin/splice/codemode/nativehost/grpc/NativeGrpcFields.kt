package splice.codemode.nativehost.grpc

import com.google.protobuf.ByteString
import com.google.protobuf.Descriptors
import com.google.protobuf.DynamicMessage
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.IOException

/** Checked accessors for the pinned protocol; omitted messages and unknown enum values are protocol errors. */
internal object NativeGrpcFields {
    fun text(message: DynamicMessage, name: String): String =
        NativeGrpcWire.value(message, name) as? String ?: throw IOException("Missing CodeMode field $name")

    // The official gRPC adapter accepts nonempty identifiers of at most 256 UTF-8 bytes.
    fun identifier(message: DynamicMessage, name: String): String {
        val value = text(message, name)
        val label = name.removeSuffix("_id").replace('_', ' ') + " ID"
        if (value.isEmpty()) throw NativeGrpcProtocolException("gRPC code-mode host returned an empty $label")
        if (value.toByteArray(Charsets.UTF_8).size > NATIVE_GRPC_MAX_IDENTIFIER_BYTES) {
            throw NativeGrpcProtocolException(
                "gRPC code-mode host returned $label exceeding $NATIVE_GRPC_MAX_IDENTIFIER_BYTES bytes",
            )
        }
        return value
    }

    fun message(message: DynamicMessage, name: String): DynamicMessage =
        NativeGrpcWire.value(message, name) as? DynamicMessage ?: throw NativeGrpcProtocolException(
            when (name) {
                "started" -> "gRPC code-mode execution omitted its starting event"
                "outcome" -> "code-mode execution omitted its outcome"
                "missing_cell" -> "code-mode wait omitted its outcome"
                else -> "Missing CodeMode message $name"
            },
        )

    fun optional(message: DynamicMessage, name: String): DynamicMessage? =
        NativeGrpcWire.value(message, name) as? DynamicMessage

    fun bytes(message: DynamicMessage, name: String): ByteString? = NativeGrpcWire.value(message, name) as? ByteString

    fun unsigned(message: DynamicMessage, name: String): ULong =
        (NativeGrpcWire.value(message, name) as? Long)?.toULong() ?: throw IOException("Missing CodeMode uint64 $name")

    fun enumeration(message: DynamicMessage, name: String): Descriptors.EnumValueDescriptor =
        NativeGrpcWire.value(message, name) as? Descriptors.EnumValueDescriptor
            ?: throw IOException("Missing CodeMode enum $name")

    fun messages(message: DynamicMessage, name: String): List<DynamicMessage> {
        val values = NativeGrpcWire.value(message, name) as? List<*> ?: throw IOException("Missing CodeMode list $name")
        return values.map { it as? DynamicMessage ?: throw IOException("Invalid CodeMode list element $name") }
    }
}

internal object NativeGrpcToolNames {
    fun key(name: DynamicMessage): Pair<String, String> =
        ((NativeGrpcWire.value(name, "namespace") as? String)?.takeIf(String::isNotEmpty) ?: "functions") to
            NativeGrpcFields.text(name, "name")

    fun display(name: DynamicMessage): String {
        val (namespace, member) = key(name)
        return if (namespace == "functions") member else namespace + member
    }
}

// PORT-OF: codex-rs/code-mode/src/grpc_session/conversion.rs at rust-v0.179.0.
internal object NativeGrpcContent {
    fun decode(item: DynamicMessage): JsonObject = when {
        NativeGrpcFields.optional(item, "text") != null -> buildJsonObject {
            put("type", "input_text")
            put("text", NativeGrpcFields.text(NativeGrpcFields.message(item, "text"), "text"))
        }
        NativeGrpcFields.optional(item, "image") != null -> image(NativeGrpcFields.message(item, "image"))
        NativeGrpcFields.optional(item, "audio") != null -> buildJsonObject {
            put("type", "input_audio")
            put("audio_url", NativeGrpcFields.text(NativeGrpcFields.message(item, "audio"), "audio_url"))
        }
        else -> throw NativeGrpcProtocolException("code-mode execution returned an empty content item")
    }

    private fun image(image: DynamicMessage): JsonObject = buildJsonObject {
        put("type", "input_image")
        put("image_url", NativeGrpcFields.text(image, "image_url"))
        if (NativeGrpcWire.value(image, "detail") != null) {
            val offered = NativeGrpcFields.enumeration(image, "detail")
            val detail = when (offered.name) {
                "IMAGE_DETAIL_AUTO" -> "auto"
                "IMAGE_DETAIL_LOW" -> "low"
                "IMAGE_DETAIL_HIGH" -> "high"
                "IMAGE_DETAIL_ORIGINAL" -> "original"
                else -> throw NativeGrpcProtocolException("code-mode image has invalid detail value ${offered.number}")
            }
            put("detail", detail)
        }
    }
}

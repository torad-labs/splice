package splice.server.keys

import kotlinx.serialization.KSerializer
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.json.JsonDecoder
import kotlinx.serialization.json.JsonEncoder
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import splice.server.profile.ServerKey
/** The two typed parts still occupy one flat row on disk; old keys need no rewrite to decode. */
internal object ServerKeyCodec : KSerializer<ServerKey> {
    override val descriptor: SerialDescriptor = JsonObject.serializer().descriptor

    override fun deserialize(decoder: Decoder): ServerKey {
        val wire = decoder as JsonDecoder
        val row = wire.decodeJsonElement().jsonObject
        return ServerKey(
            wire.json.decodeFromJsonElement(KeyIdentity.serializer(), row),
            wire.json.decodeFromJsonElement(KeyLifecycle.serializer(), row),
        )
    }

    override fun serialize(encoder: Encoder, value: ServerKey) {
        val wire = encoder as JsonEncoder
        val identity = wire.json.encodeToJsonElement(KeyIdentity.serializer(), value.identity).jsonObject
        val lifecycle = wire.json.encodeToJsonElement(KeyLifecycle.serializer(), value.lifecycle).jsonObject
        wire.encodeJsonElement(JsonObject(identity + lifecycle))
    }
}

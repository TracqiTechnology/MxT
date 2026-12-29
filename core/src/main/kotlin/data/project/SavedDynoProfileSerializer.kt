package data.project

import domain.model.logplotter.VehicleDynoProfile
import kotlinx.serialization.KSerializer
import kotlinx.serialization.builtins.nullable
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonDecoder

/**
 * A saved dyno profile that cannot be read must not make its car unreadable: an unknown enum name takes the
 * default, and anything else that does not decode counts as no profile.
 */
internal object SavedDynoProfileSerializer : KSerializer<VehicleDynoProfile?> {
    private val plain = VehicleDynoProfile.serializer().nullable
    private val tolerant = Json {
        ignoreUnknownKeys = true
        coerceInputValues = true
    }

    override val descriptor: SerialDescriptor = plain.descriptor

    override fun serialize(encoder: Encoder, value: VehicleDynoProfile?) = encoder.encodeSerializableValue(plain, value)

    override fun deserialize(decoder: Decoder): VehicleDynoProfile? {
        val saved = (decoder as JsonDecoder).decodeJsonElement()
        return runCatching { tolerant.decodeFromJsonElement(plain, saved) }.getOrNull()
    }
}

package domain.model.drivetrain

import domain.math.map.Map3d
import domain.model.CalibrationDefaults
import domain.model.me7settings.SettingsSnapshot
import domain.port.BinWriteGateway
import java.math.BigDecimal
import java.math.RoundingMode
import kotlin.math.abs

/** Speed limiter state read from the open file's VMAXNB constant. */
data class SpeedLimitState(
    val present: Boolean,
    val on: Boolean,
    val speedKmh: Double?,
    val maxEncodableKmh: Double?,
)

/** Unwritten edits on the Speed Limit page. */
data class SpeedLimitEdits(
    val on: Boolean? = null,
    val speedKmh: Double? = null,
)

/** What the Speed Limit page shows and asks to write. */
data class SpeedLimitPlan(
    val file: SpeedLimitState,
    val on: Boolean,
    val speedKmh: Double?,
    val values: Map<String, Map3d>,
    val refusal: String? = null,
)

/**
 * Road-speed limiter via `VMAXNB` (ME7 Funktionsrahmen me7/me7-raw.txt:128444-128457).
 * Only the highest encodable count reads Off; every lower value reads On. Thermal and ride-height
 * speed limits (`VMAXTM`, `VMAXTOL`, `VMAXNIV`, `VMAXPNG`) are never touched.
 */
object SpeedLimit {
    const val VMAXNB = "VMAXNB"
    private const val TOLERANCE = 1e-9

    fun state(snapshot: SettingsSnapshot, gateway: BinWriteGateway): SpeedLimitState {
        val definition = snapshot.definition(VMAXNB)
        val raw = snapshot.value(VMAXNB)
        if (definition == null || raw == null || !raw.isFinite()) {
            return SpeedLimitState(present = false, on = false, speedKmh = null, maxEncodableKmh = null)
        }
        val range = gateway.encodableRange(definition.zAxis)
        val maxEncodable = range?.endInclusive
        val maxStored = maxEncodable?.let { gateway.storedValue(definition.zAxis, it) }
        val fileStored = gateway.storedValue(definition.zAxis, raw)
        val isOff = maxStored != null && abs(fileStored - maxStored) <= TOLERANCE
        return SpeedLimitState(
            present = true,
            on = !isOff,
            speedKmh = if (isOff) null else raw,
            maxEncodableKmh = maxEncodable,
        )
    }

    fun plan(snapshot: SettingsSnapshot, edits: SpeedLimitEdits, gateway: BinWriteGateway): SpeedLimitPlan {
        val file = state(snapshot, gateway)
        if (!file.present) {
            return SpeedLimitPlan(file = file, on = false, speedKmh = null, values = emptyMap())
        }
        val definition = snapshot.definition(VMAXNB)!!
        val on = edits.on ?: file.on
        if (!on) {
            val top = file.maxEncodableKmh
                ?: return SpeedLimitPlan(
                    file = file,
                    on = false,
                    speedKmh = null,
                    values = emptyMap(),
                    refusal = "$VMAXNB: cannot determine maximum encodable value",
                )
            return SpeedLimitPlan(
                file = file,
                on = false,
                speedKmh = null,
                values = mapOf(VMAXNB to scalar(top)),
            )
        }

        val target = edits.speedKmh ?: file.speedKmh ?: CalibrationDefaults.SPEED_LIMIT_DEFAULT_ON_KMH
        if (!target.isFinite()) {
            return SpeedLimitPlan(
                file = file,
                on = true,
                speedKmh = target,
                values = emptyMap(),
                refusal = "$VMAXNB: enter a finite number",
            )
        }
        val range = gateway.encodableRange(definition.zAxis)
        if (range != null) {
            if (target < range.start - TOLERANCE || target > range.endInclusive + TOLERANCE) {
                return SpeedLimitPlan(
                    file = file,
                    on = true,
                    speedKmh = target,
                    values = emptyMap(),
                    refusal = "$VMAXNB: ${shown(target)} is outside ${shown(range.start)} to ${shown(range.endInclusive)}",
                )
            }
            val maxStored = gateway.storedValue(definition.zAxis, range.endInclusive)
            val targetStored = gateway.storedValue(definition.zAxis, target)
            if (abs(targetStored - maxStored) <= TOLERANCE) {
                return SpeedLimitPlan(
                    file = file,
                    on = true,
                    speedKmh = target,
                    values = emptyMap(),
                    refusal = "$VMAXNB: turn Speed limiter off to write the maximum value",
                )
            }
        }
        return SpeedLimitPlan(
            file = file,
            on = true,
            speedKmh = target,
            values = mapOf(VMAXNB to scalar(target)),
        )
    }

    private fun scalar(value: Double) = Map3d(emptyArray(), emptyArray(), arrayOf(arrayOf(value)))

    private fun shown(value: Double): String = BigDecimal.valueOf(value)
        .setScale(2, RoundingMode.HALF_UP).stripTrailingZeros().toPlainString()
}

package data.logger.uds

import data.logger.LogVariable

/**
 * Standard ISO 14229-1 (`0x22 0xF4xx`) / SAE J1979 (`0x01 0xXX`) diagnostic channel definition.
 *
 * Uses canonical ME7/MED17 signal names (`nmot_w`, `pvdks_w`, `wdkba`, `pus_w`, `vfil_w`, `zwout`,
 * `lamsoni_w`, `mshfm_w`, etc.) so recordings immediately work in MxT's Virtual Dyno, Log Plotter,
 * WOT Pull Segmenter, and Calibration workflows with zero manual column mapping.
 */
data class StandardUdsDid(
    val did: Int,
    val name: String,
    val alias: String,
    val unit: String,
    val dataLength: Int,
    val defaultSelected: Boolean = true,
    val isPayloadValid: (ByteArray) -> Boolean = { true },
    val decode: (ByteArray) -> Double,
) {
    /** Low byte equals the SAE J1979 Mode 0x01 PID (`0xF40C` -> `0x0C`). */
    val obdPid: Byte get() = (did and 0xFF).toByte()
}

/**
 * Verified ISO 14229-1 / SAE J1979 diagnostic parameter catalog for MED17 and any OBD-II CAN ECU.
 */
object StandardUdsDids {

    private fun u8(b: ByteArray, idx: Int = 0): Int = b[idx].toInt() and 0xFF
    private fun u16(b: ByteArray, idx: Int = 0): Int = ((b[idx].toInt() and 0xFF) shl 8) or (b[idx + 1].toInt() and 0xFF)

    val ALL: List<StandardUdsDid> = listOf(
        StandardUdsDid(0xF40C, "nmot_w", "EngineSpeed", "rpm", 2, true) { u16(it) / 4.0 },
        StandardUdsDid(0xF40B, "pvdks_w", "BoostPressureActual", "mbar", 1, true) { u8(it) * 10.0 },
        StandardUdsDid(
            did = 0xF470,
            name = "pvdks_ext_w",
            alias = "BoostPressureExtended",
            unit = "mbar",
            dataLength = 10,
            defaultSelected = true,
            isPayloadValid = { it.size >= 5 && (u8(it, 0) and 0x02) != 0 },
            decode = { u16(it, 3) * 0.3125 },
        ),
        StandardUdsDid(0xF433, "pus_w", "BaroPressure", "mbar", 1, true) { u8(it) * 10.0 },
        StandardUdsDid(0xF411, "wdkba", "ThrottlePlateAngle", "%", 1, true) { u8(it) * 100.0 / 255.0 },
        StandardUdsDid(0xF449, "wped_w", "AccelPedalPosition", "%", 1, true) { u8(it) * 100.0 / 255.0 },
        StandardUdsDid(0xF40D, "vfil_w", "VehicleSpeed", "km/h", 1, true) { u8(it).toDouble() },
        StandardUdsDid(0xF443, "rl_w", "AbsoluteEngineLoad", "%", 2, true) { u16(it) * 100.0 / 255.0 },
        StandardUdsDid(0xF404, "load_calc_pct", "CalculatedLoad", "%", 1, false) { u8(it) * 100.0 / 255.0 },
        StandardUdsDid(0xF40E, "zwout", "IgnitionTimingAngle", "deg", 1, true) { u8(it) / 2.0 - 64.0 },
        StandardUdsDid(0xF410, "mshfm_w", "MassAirFlow", "g/s", 2, true) { u16(it) / 100.0 },
        StandardUdsDid(0xF434, "lamsoni_w", "WidebandLambdaB1", "lambda", 4, true) { u16(it, 0) * 2.0 / 65536.0 },
        StandardUdsDid(0xF438, "lamsoni2_w", "WidebandLambdaB2", "lambda", 4, true) { u16(it, 0) * 2.0 / 65536.0 },
        StandardUdsDid(0xF424, "lamsoni_v_w", "WidebandLambdaV", "lambda", 4, false) { u16(it, 0) * 2.0 / 65536.0 },
        StandardUdsDid(0xF444, "lamsbg_w", "RequestedLambda", "lambda", 2, true) { u16(it) * 2.0 / 65536.0 },
        StandardUdsDid(0xF406, "stft_pct", "ShortTermFuelTrimB1", "%", 1, true) { (u8(it) - 128) * 100.0 / 128.0 },
        StandardUdsDid(0xF408, "stft_b2_pct", "ShortTermFuelTrimB2", "%", 1, true) { (u8(it) - 128) * 100.0 / 128.0 },
        StandardUdsDid(0xF407, "ltft_pct", "LongTermFuelTrimB1", "%", 1, false) { (u8(it) - 128) * 100.0 / 128.0 },
        StandardUdsDid(0xF409, "ltft_b2_pct", "LongTermFuelTrimB2", "%", 1, false) { (u8(it) - 128) * 100.0 / 128.0 },
        StandardUdsDid(0xF423, "railp_pflt", "FuelRailPressure", "bar", 2, true) { u16(it) * 0.1 },
        StandardUdsDid(0xF40F, "tans", "IntakeAirTemperature", "C", 1, true) { u8(it) - 40.0 },
        StandardUdsDid(0xF405, "tmot", "CoolantTemperature", "C", 1, true) { u8(it) - 40.0 },
        StandardUdsDid(0xF45C, "toel", "EngineOilTemperature", "C", 1, true) { u8(it) - 40.0 },
        StandardUdsDid(0xF446, "tumg_w", "AmbientAirTemp", "C", 1, true) { u8(it) - 40.0 },
        StandardUdsDid(0xF442, "wub", "BatteryVoltage", "V", 2, false) { u16(it) / 1000.0 },
        StandardUdsDid(0xF445, "wdk_rel", "RelativeThrottle", "%", 1, false) { u8(it) * 100.0 / 255.0 },
    )

    val BY_NAME: Map<String, StandardUdsDid> = ALL.associateBy { it.name }
    val BY_DID: Map<Int, StandardUdsDid> = ALL.associateBy { it.did }

    val DEFAULTS: List<StandardUdsDid> = ALL.filter { it.defaultSelected }

    fun toLogVariables(dids: List<StandardUdsDid>): List<LogVariable> =
        dids.mapIndexed { idx, d ->
            LogVariable(name = d.name, alias = d.alias, unit = d.unit, index = idx + 1)
        }

    /**
     * Parses a batched UDS `0x62` multi-DID response payload (bytes after `0x62`) matching the
     * requested [dids] in order. Returns `null` if the response layout does not match cleanly.
     */
    fun parseBatchedUdsResponse(response: ByteArray, dids: List<StandardUdsDid>): Map<Int, Double>? {
        if (response.isEmpty() || response[0] != 0x62.toByte()) return null
        val out = LinkedHashMap<Int, Double>(dids.size)
        var offset = 1
        for (spec in dids) {
            if (offset + 2 + spec.dataLength > response.size) return null
            val gotDid = ((response[offset].toInt() and 0xFF) shl 8) or (response[offset + 1].toInt() and 0xFF)
            if (gotDid != spec.did) return null
            offset += 2
            val slice = response.copyOfRange(offset, offset + spec.dataLength)
            out[spec.did] = spec.decode(slice)
            offset += spec.dataLength
        }
        return out
    }

    // Standard ISO 14229-1 / VAG ECU identification DIDs
    const val DID_SPARE_PART_NUMBER = 0xF187
    const val DID_SW_VERSION = 0xF189
    const val DID_VIN = 0xF190
    const val DID_SYSTEM_NAME = 0xF197
    const val DID_FLASH_STATUS = 0xF1DF

    // SAE J1979 OBD-II Service 0x09 (Request Vehicle Information)
    const val OBD_MODE_09: Byte = 0x09
    const val OBD_MODE_09_POSITIVE_RESPONSE: Byte = 0x49
    const val OBD_MODE_09_PID_CALID: Byte = 0x04
    const val OBD_MODE_09_PID_CVN: Byte = 0x06

    fun decodeAsciiTrimmed(bytes: ByteArray?): String? {
        if (bytes == null || bytes.isEmpty()) return null
        val cleaned = buildString {
            for (b in bytes) {
                val c = b.toInt() and 0xFF
                if (c in 0x20..0x7E) append(c.toChar())
            }
        }.trim()
        return cleaned.ifEmpty { null }
    }

    /**
     * Decodes an SAE J1979 / ISO 15765-4 Service `0x09` PID `0x04` (`[0x49, 0x04, count, ...ascii]`)
     * Calibration ID response. Multi-item responses (`count > 1` with 16-byte records or NUL delimiters)
     * are joined with `" / "`.
     */
    fun decodeMode09CalId(response: ByteArray?): String? {
        if (response == null || response.size < 4) return null
        if (response[0] != OBD_MODE_09_POSITIVE_RESPONSE || response[1] != OBD_MODE_09_PID_CALID) return null
        val count = response[2].toInt() and 0xFF
        if (count <= 0) return null
        val payload = response.copyOfRange(3, response.size)
        if (count > 1 && payload.size >= count * 16) {
            val items = (0 until count).mapNotNull { idx ->
                decodeAsciiTrimmed(payload.copyOfRange(idx * 16, (idx + 1) * 16))
            }
            return items.joinToString(" / ").ifEmpty { null }
        }
        val segments = mutableListOf<String>()
        val current = StringBuilder()
        for (b in payload) {
            val c = b.toInt() and 0xFF
            if (c in 0x20..0x7E) {
                current.append(c.toChar())
            } else if (current.isNotEmpty()) {
                current.toString().trim().takeIf { it.isNotEmpty() }?.let(segments::add)
                current.setLength(0)
            }
        }
        if (current.isNotEmpty()) {
            current.toString().trim().takeIf { it.isNotEmpty() }?.let(segments::add)
        }
        return segments.joinToString(" / ").ifEmpty { null }
    }

    /**
     * Decodes an SAE J1979 / ISO 15765-4 Service `0x09` PID `0x06` (`[0x49, 0x06, count, ...(4*count)]`)
     * Calibration Verification Number response as uppercase 8-character hex strings.
     */
    fun decodeMode09Cvns(response: ByteArray?): List<String> {
        if (response == null || response.size < 7) return emptyList()
        if (response[0] != OBD_MODE_09_POSITIVE_RESPONSE || response[1] != OBD_MODE_09_PID_CVN) return emptyList()
        val count = response[2].toInt() and 0xFF
        if (count <= 0) return emptyList()
        val available = minOf(count, (response.size - 3) / 4)
        if (available <= 0) return emptyList()
        return (0 until available).map { idx ->
            val off = 3 + idx * 4
            String.format(
                java.util.Locale.ROOT,
                "%02X%02X%02X%02X",
                response[off].toInt() and 0xFF,
                response[off + 1].toInt() and 0xFF,
                response[off + 2].toInt() and 0xFF,
                response[off + 3].toInt() and 0xFF,
            )
        }
    }
}

/** Result returned by [UdsNativeLogger.probeEcu] for the 1-click "Test Connection" button. */
data class UdsProbeResult(
    val success: Boolean,
    val summary: String,
    val partNumber: String? = null,
    val swVersion: String? = null,
    val systemName: String? = null,
    val vin: String? = null,
    val calId: String? = null,
    val cvns: List<String> = emptyList(),
    val flashStatusByte: Int? = null,
    val liveRpm: Double? = null,
    val udsDidSupported: Boolean = false,
    val obdMode01Supported: Boolean = false,
)

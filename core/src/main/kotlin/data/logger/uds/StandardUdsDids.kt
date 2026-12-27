package data.logger.uds

import data.logger.LogVariable
import java.io.File
import java.util.Locale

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
    const val DID_ASAM_ODX_FILE_ID = 0xF19E
    const val DID_ASAM_ODX_FILE_VERSION = 0xF1A2
    const val DID_FLASH_STATUS = 0xF1DF

    val KNOWN_IDENTIFICATION_DIDS: Map<Int, String> = mapOf(
        0xF15B to "ProgrammingFingerprint",
        0xF17C to "FazitIdentification",
        0xF17E to "ManufacturerChangeStatus",
        0xF186 to "ActiveDiagnosticSession",
        DID_SPARE_PART_NUMBER to "SparePartNumber",
        DID_SW_VERSION to "SoftwareVersion",
        DID_VIN to "VIN",
        0xF191 to "HardwarePartNumber",
        DID_SYSTEM_NAME to "SystemName",
        DID_ASAM_ODX_FILE_ID to "AsamOdxFileIdentifier",
        DID_ASAM_ODX_FILE_VERSION to "AsamOdxFileVersion",
        0xF1A3 to "HardwareVersion",
        0xF1AA to "WorkshopSystemName",
        0xF1AB to "LogicalBlockSoftwareVersions",
        DID_FLASH_STATUS to "FlashProgrammingStatus",
    )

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
        if (payload.size >= count * 16) {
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
                Locale.ROOT,
                "%02X%02X%02X%02X",
                response[off].toInt() and 0xFF,
                response[off + 1].toInt() and 0xFF,
                response[off + 2].toInt() and 0xFF,
                response[off + 3].toInt() and 0xFF,
            )
        }
    }

    /**
     * Decodes a raw positive UDS `0x22` payload into a [UdsDidScanEntry] with exact-width integer
     * views (big-endian and little-endian), printable ASCII preview, and any known ISO/VAG metadata
     * for side-by-side correlation with VCDS / ODIS Measuring Values blockmaps.
     */
    fun buildDidScanEntry(did: Int, payload: ByteArray): UdsDidScanEntry {
        val rawHex = buildString(payload.size * 2) {
            for (b in payload) {
                append(String.format(Locale.ROOT, "%02X", b.toInt() and 0xFF))
            }
        }
        val u8Val = if (payload.size == 1) payload[0].toInt() and 0xFF else null
        val u16BeVal = if (payload.size == 2) ((payload[0].toInt() and 0xFF) shl 8) or (payload[1].toInt() and 0xFF) else null
        val s16BeVal = u16BeVal?.toShort()?.toInt()
        val u16LeVal = if (payload.size == 2) ((payload[1].toInt() and 0xFF) shl 8) or (payload[0].toInt() and 0xFF) else null
        val s16LeVal = u16LeVal?.toShort()?.toInt()
        val u32BeVal = if (payload.size == 4) {
            ((payload[0].toLong() and 0xFFL) shl 24) or
                ((payload[1].toLong() and 0xFFL) shl 16) or
                ((payload[2].toLong() and 0xFFL) shl 8) or
                (payload[3].toLong() and 0xFFL)
        } else null
        val u32LeVal = if (payload.size == 4) {
            ((payload[3].toLong() and 0xFFL) shl 24) or
                ((payload[2].toLong() and 0xFFL) shl 16) or
                ((payload[1].toLong() and 0xFFL) shl 8) or
                (payload[0].toLong() and 0xFFL)
        } else null

        val asciiPreview = decodePrintableAsciiPreview(payload)
        val stdSpec = BY_DID[did]
        val idName = KNOWN_IDENTIFICATION_DIDS[did]
        val (knownSig, knownVal, knownUnit) = when {
            stdSpec != null && payload.size >= stdSpec.dataLength && stdSpec.isPayloadValid(payload) -> {
                val physical = stdSpec.decode(payload.copyOf(stdSpec.dataLength))
                Triple(stdSpec.name, String.format(Locale.ROOT, "%.4f", physical), stdSpec.unit)
            }
            idName != null -> {
                val valueText = decodeAsciiTrimmed(payload)?.takeIf { asciiPreview != null } ?: "0x$rawHex"
                Triple(idName, valueText, "")
            }
            else -> Triple(null, null, null)
        }

        return UdsDidScanEntry(
            did = did and 0xFFFF,
            byteLength = payload.size,
            rawHex = rawHex,
            u8 = u8Val,
            u16Be = u16BeVal,
            s16Be = s16BeVal,
            u16Le = u16LeVal,
            s16Le = s16LeVal,
            u32Be = u32BeVal,
            u32Le = u32LeVal,
            ascii = asciiPreview,
            knownSignal = knownSig,
            knownValue = knownVal,
            knownUnit = knownUnit,
        )
    }

    private fun decodePrintableAsciiPreview(payload: ByteArray): String? {
        if (payload.size < 2) return null
        var sawTrailingNul = false
        var nonSpacePrintable = 0
        val sb = StringBuilder(payload.size)
        for (b in payload) {
            val c = b.toInt() and 0xFF
            when {
                c == 0x00 -> sawTrailingNul = true
                sawTrailingNul -> return null
                c in 0x20..0x7E -> {
                    if (c > 0x20) nonSpacePrintable++
                    sb.append(c.toChar())
                }
                else -> return null
            }
        }
        if (nonSpacePrintable < 2) return null
        return sb.toString().trim().ifEmpty { null }
    }

    /**
     * Writes a deterministic UTF-8 CSV snapshot of all supported UDS `0x22` DIDs discovered on an ECU.
     */
    fun writeDidScanCsv(
        outputFile: File,
        entries: List<UdsDidScanEntry>,
        didRange: IntRange,
        partNumber: String? = null,
        swVersion: String? = null,
        systemName: String? = null,
        asamOdxId: String? = null,
        vin: String? = null,
        calId: String? = null,
        cvns: List<String> = emptyList(),
        flashStatusByte: Int? = null,
    ) {
        outputFile.parentFile?.mkdirs()
        val sorted = entries.sortedBy { it.did }
        outputFile.bufferedWriter(Charsets.UTF_8).use { out ->
            out.append("# MxT UDS 0x22 ReadDataByIdentifier Snapshot\n")
            partNumber?.takeIf { it.isNotBlank() }?.let { out.append("# PartNumber: ").append(sanitizeHeader(it)).append('\n') }
            swVersion?.takeIf { it.isNotBlank() }?.let { out.append("# SwVersion: ").append(sanitizeHeader(it)).append('\n') }
            systemName?.takeIf { it.isNotBlank() }?.let { out.append("# SystemName: ").append(sanitizeHeader(it)).append('\n') }
            asamOdxId?.takeIf { it.isNotBlank() }?.let { out.append("# AsamOdxId: ").append(sanitizeHeader(it)).append('\n') }
            vin?.takeIf { it.isNotBlank() }?.let { out.append("# VIN: ").append(sanitizeHeader(it)).append('\n') }
            calId?.takeIf { it.isNotBlank() }?.let { out.append("# CALID: ").append(sanitizeHeader(it)).append('\n') }
            if (cvns.isNotEmpty()) {
                out.append("# CVN: ").append(sanitizeHeader(cvns.joinToString(","))).append('\n')
            }
            flashStatusByte?.let {
                out.append("# FlashStatusF1DF: ").append(String.format(Locale.ROOT, "0x%02X", it and 0xFF)).append('\n')
            }
            out.append(
                String.format(
                    Locale.ROOT,
                    "# DidRange: 0x%04X..0x%04X\n# SupportedCount: %d\n",
                    didRange.first.coerceIn(0, 0xFFFF),
                    didRange.last.coerceIn(0, 0xFFFF),
                    sorted.size,
                )
            )
            out.append("did_hex,byte_len,raw_hex,u8,u16_be,s16_be,u16_le,s16_le,u32_be,u32_le,ascii,known_signal,known_value,known_unit\n")
            for (e in sorted) {
                val cols = listOf(
                    String.format(Locale.ROOT, "0x%04X", e.did and 0xFFFF),
                    e.byteLength.toString(),
                    e.rawHex,
                    e.u8?.toString().orEmpty(),
                    e.u16Be?.toString().orEmpty(),
                    e.s16Be?.toString().orEmpty(),
                    e.u16Le?.toString().orEmpty(),
                    e.s16Le?.toString().orEmpty(),
                    e.u32Be?.toString().orEmpty(),
                    e.u32Le?.toString().orEmpty(),
                    e.ascii.orEmpty(),
                    e.knownSignal.orEmpty(),
                    e.knownValue.orEmpty(),
                    e.knownUnit.orEmpty(),
                )
                out.append(cols.joinToString(",") { csvEscape(it) }).append('\n')
            }
        }
    }

    private fun sanitizeHeader(value: String): String =
        value.replace('\r', ' ').replace('\n', ' ').trim()

    private fun csvEscape(value: String): String =
        if (value.any { it == ',' || it == '"' || it == '\r' || it == '\n' }) {
            "\"${value.replace("\"", "\"\"")}\""
        } else {
            value
        }
}

data class UdsDidScanEntry(
    val did: Int,
    val byteLength: Int,
    val rawHex: String,
    val u8: Int? = null,
    val u16Be: Int? = null,
    val s16Be: Int? = null,
    val u16Le: Int? = null,
    val s16Le: Int? = null,
    val u32Be: Long? = null,
    val u32Le: Long? = null,
    val ascii: String? = null,
    val knownSignal: String? = null,
    val knownValue: String? = null,
    val knownUnit: String? = null,
)

data class UdsDidScanProgress(
    val scannedCount: Int,
    val totalCount: Int,
    val foundCount: Int,
    val currentDid: Int,
)

data class UdsDidScanResult(
    val success: Boolean,
    val summary: String,
    val foundCount: Int = 0,
    val scannedCount: Int = 0,
    val outputFile: File? = null,
    val partNumber: String? = null,
    val swVersion: String? = null,
    val cancelled: Boolean = false,
)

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

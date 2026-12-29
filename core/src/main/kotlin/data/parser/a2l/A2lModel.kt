package data.parser.a2l

/**
 * Data models for ASAP2/A2L file parsing.
 * Used to extract MEASUREMENT entries and COMPU_METHOD conversion formulas
 * for generating ME7Logger-compatible .ecu files, and CHARACTERISTIC blocks
 * for calibration map reading/writing.
 */

/** A2L COMPU_METHOD block — defines physical↔internal conversion. */
data class A2lCompuMethod(
    val name: String,
    val description: String,
    val unit: String,
    val coeffs: DoubleArray,  // [a, b, c, d, e, f]
    val formatStr: String = ""
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is A2lCompuMethod) return false
        return name == other.name && coeffs.contentEquals(other.coeffs)
    }

    override fun hashCode(): Int = 31 * name.hashCode() + coeffs.contentHashCode()
}

/** A2L MEASUREMENT block — a loggable RAM variable. */
data class A2lMeasurement(
    val name: String,
    val description: String,
    val dataType: String,        // UBYTE, SBYTE, UWORD, SWORD, ULONG, SLONG
    val compuMethodName: String,
    val resolution: Double,
    val accuracy: Double,
    val lowerLimit: Double,
    val upperLimit: Double,
    val ecuAddress: Long,
    val arraySize: Int = 0,
    val bitMask: Int = 0
)

// ─────────────────────────────────────────────────────────────────────────────
// CALIBRATION MODEL (CHARACTERISTIC / RECORD_LAYOUT / AXIS_PTS)
// ─────────────────────────────────────────────────────────────────────────────

/**
 * An ordered element within a RECORD_LAYOUT block.
 * [position] is ordinal (1 = first byte in memory).
 */
data class A2lLayoutEntry(
    val position: Int,
    val dataType: String   // UBYTE, SBYTE, UWORD, SWORD, ULONG, SLONG, FLOAT32_IEEE
)

/**
 * Parsed A2L RECORD_LAYOUT block.
 * Describes how axes and data values are physically laid out in the binary,
 * starting at the CHARACTERISTIC's (or AXIS_PTS') base address.
 *
 * - [noAxisPtsX]/[noAxisPtsY]: a single scalar storing the axis point count.
 * - [axisPtsX]/[axisPtsY]: the array of axis breakpoints.
 * - [fncValues]: the calibration data values (z-data).
 * - [isColumnDir]: true when the A2L says COLUMN_DIR (maps to isColumnMajor in AxisDefinition).
 */
data class A2lRecordLayout(
    val name: String,
    val fncValues: A2lLayoutEntry? = null,
    val axisPtsX: A2lLayoutEntry? = null,
    val axisPtsY: A2lLayoutEntry? = null,
    val noAxisPtsX: A2lLayoutEntry? = null,
    val noAxisPtsY: A2lLayoutEntry? = null,
    val isColumnDir: Boolean = false
)

/**
 * Address translation entry from A2L `/begin MOD_PAR` `MEMORY_SEGMENT` / `IF_DATA ... ADDRESS_MAPPING`:
 * maps ECU virtual flash addresses `[originAddress, originAddress + length)` to flat binary file offsets
 * starting at [mappingAddress] (for example Infineon TriCore `0x80800000..0x809FFFFF` → `0x200000..0x3FFFFF`).
 */
data class A2lAddressMapping(
    val originAddress: Long,
    val mappingAddress: Long,
    val length: Long,
)

/** Address range of a `/begin MEMORY_SEGMENT` block in `MOD_PAR` (used to distinguish volatile RAM from flash). */
data class A2lMemoryRange(
    val startAddress: Long,
    val length: Long,
)

/**
 * Module-wide defaults parsed from A2L `/begin MOD_COMMON ... /end MOD_COMMON` and
 * `/begin MOD_PAR ... /end MOD_PAR`.
 * Defaults match tightly-packed big-endian layout when MOD_COMMON is omitted.
 */
data class A2lModCommon(
    val lsbFirst: Boolean = false,
    val alignmentByte: Int = 1,
    val alignmentWord: Int = 1,
    val alignmentLong: Int = 1,
    val alignmentFloat32: Int = 1,
    val cpuType: String = "",
    val addressMappings: List<A2lAddressMapping> = emptyList(),
    val ramSegments: List<A2lMemoryRange> = emptyList(),
) {
    fun alignmentFor(dtype: String): Int = when (dtype) {
        "UBYTE", "SBYTE" -> maxOf(1, alignmentByte)
        "UWORD", "SWORD" -> maxOf(1, alignmentWord)
        "ULONG", "SLONG" -> maxOf(1, alignmentLong)
        "FLOAT32_IEEE"   -> maxOf(1, alignmentFloat32)
        else             -> 1
    }

    private val isTriCore: Boolean
        get() = cpuType.contains("TriCore", ignoreCase = true)

    /**
     * True when [ecuAddress] lies inside a volatile TriCore RAM / EmuRAM segment (e.g. `0xBF004000`
     * ETAS service points) rather than flash/ROM, so it cannot exist inside a flat `.bin` flash image.
     */
    fun isRamCharacteristic(ecuAddress: Long): Boolean {
        if (ecuAddress >= 0x1000_0000L && ramSegments.any { ecuAddress >= it.startAddress && ecuAddress < it.startAddress + it.length }) {
            return true
        }
        if (isTriCore || lsbFirst) {
            val segNibble = (ecuAddress ushr 28) and 0xFL
            if (segNibble in setOf(0xBL, 0xCL, 0xDL, 0xFL)) return true
        }
        return false
    }

    /**
     * Translates a TriCore virtual flash address (`0x8xxxxxxx` cached / `0xAxxxxxxx` uncached) to a
     * flat `.bin` file offset using `MOD_PAR` [addressMappings], falling back to segment-offset
     * stripping for `0x80000000..0x807FFFFF` (`TC1796`/`TC1797`) when `ADDRESS_MAPPING` is absent.
     *
     * Leaves flat file offsets (e.g. MED9 `0x000000..0x1FFFFF`) untouched.
     */
    fun toBinOffset(ecuAddress: Long): Long {
        val segNibble = (ecuAddress ushr 28) and 0xFL
        if (segNibble != 0x8L && segNibble != 0xAL) return ecuAddress

        val canonAddr = 0x8000_0000L or (ecuAddress and 0x0FFF_FFFFL)
        for (m in addressMappings) {
            val mSeg = (m.originAddress ushr 28) and 0xFL
            if (mSeg != 0x8L && mSeg != 0xAL) continue
            if (m.mappingAddress !in 0L until 0x0200_0000L) continue
            val canonOrigin = 0x8000_0000L or (m.originAddress and 0x0FFF_FFFFL)
            if (canonAddr >= canonOrigin && canonAddr < canonOrigin + m.length) {
                return m.mappingAddress + (canonAddr - canonOrigin)
            }
        }

        val lowOffset = ecuAddress and 0x0FFF_FFFFL
        if (isTriCore || lsbFirst) {
            if (lowOffset < 0x0080_0000L) {
                return lowOffset
            }
            // TC1793 / TC1798 PFLASH1 (0x80800000..0x809FFFFF / 0xA0800000..0xA09FFFFF) maps linearly
            // to 0x200000..0x3FFFFF in a 4 MB flat .bin image when IF_DATA ADDRESS_MAPPING is absent.
            if (lowOffset in 0x0080_0000L until 0x00A0_0000L) {
                return lowOffset - 0x0060_0000L
            }
        }
        return ecuAddress
    }
}

/**
 * A2L AXIS_DESCR within a CHARACTERISTIC block.
 * - STD_AXIS: axis data is embedded in the CHARACTERISTIC record (requires RECORD_LAYOUT).
 * - COM_AXIS: axis data lives in a separate AXIS_PTS block (referenced by [axisPtsRef]).
 * - FIX_AXIS: axis values are fixed/virtual (no binary data).
 */
data class A2lAxisDescr(
    val axisType: String,
    val inputQuantity: String,
    val compuMethodName: String,
    val count: Int,
    val lowerLimit: Double,
    val upperLimit: Double,
    val axisPtsRef: String = "",
    val fixAxisValues: List<Pair<Int, Float>> = emptyList()
)

/**
 * A2L CHARACTERISTIC block — a calibration parameter stored in flash/ROM.
 * [address] is the binary file byte offset (same coordinate system as the XDF).
 */
data class A2lCharacteristic(
    val name: String,
    val description: String,
    val type: String,           // VALUE, CURVE, MAP
    val address: Long,
    val recordLayoutName: String,
    val compuMethodName: String,
    val lowerLimit: Double,
    val upperLimit: Double,
    val axes: List<A2lAxisDescr>
)

/**
 * A2L AXIS_PTS block — a standalone axis with its own binary address.
 * Referenced by COM_AXIS AXIS_DESCRs.
 */
data class A2lAxisPts(
    val name: String,
    val description: String,
    val address: Long,
    val inputQuantity: String,
    val recordLayoutName: String,
    val compuMethodName: String,
    val count: Int
)

// ─────────────────────────────────────────────────────────────────────────────

/** A single ME7Logger .ecu measurement entry (output format). */
data class EcuEntry(
    val name: String,
    val alias: String,
    val address: Long,
    val size: Int,        // 1=byte, 2=word
    val bitmask: Int,
    val unit: String,
    val signed: Int,      // 0=unsigned, 1=signed
    val inverse: Int,     // 0=normal, 1=inverse
    val factor: Double,
    val offset: Double,
    val comment: String
)

/** Conversion result from A2L COMPU_METHOD to ME7Logger format. */
data class EcuConversion(
    val factor: Double,
    val offset: Double,
    val inverse: Int,
    /** Optional non-zero denominator offset for inverse RAT_FUNC: PHYS = factor / X - inverseOffset. */
    val inverseOffset: Double = 0.0
)

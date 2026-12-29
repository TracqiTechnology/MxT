package data.parser.kp

import data.parser.winols.WinOlsScale
import data.parser.xdf.AxisDefinition
import data.parser.xdf.TableDefinition
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.Charset
import kotlin.math.abs

/**
 * Counted KP map record reader covering:
 * - V1 (`1xx`, inline after project header)
 * - V2 hybrid (`2xx`/`3xx` with `headerLen == 0`, e.g. 245, inside ZIP `intern`)
 * - V2 standard (`2xx`/`3xx` with `headerLen != 0`, e.g. 292/329, inside ZIP `intern`)
 *
 * Field order was checked against the contributed MED9 bytes and the public
 * format notes at https://github.com/nyetlabs/xdfkit/blob/master/docs/kp-format.md.
 * This reader is independent of xdfkit and does not use its implementation.
 */
object KpV2Parser {
    private val KP_CHARSET: Charset = Charset.forName("ISO-8859-15")
    private const val MAX_MAP_DIM = 4096
    /** The largest dimension a standard v2 record has been read with since before [MAX_MAP_DIM]. */
    private const val MAX_STANDARD_DIM = 8192

    internal data class RawValue(val description: String, val unit: String, val factor: Double, val offset: Double) {
        /** With the factor Bosch gave [map] (an axis when none is named), not WinOLS's first six decimals of it. */
        fun exact(map: String = ""): RawValue = copy(factor = WinOlsScale.exact(map, factor))
    }

    internal data class RawAxis(
        val value: RawValue,
        val source: Int,
        val address: Int,
        val type: Int,
        val width: Int,
        val mirrored: Boolean,
        val reciprocal: Boolean,
        val signed: Boolean,
        val values: ByteArray = ByteArray(0),
    )

    internal data class RawMap(
        val name: String,
        val description: String,
        val organization: Int,
        val type: Int,
        val width: Int,
        val reciprocal: Boolean,
        val signed: Boolean,
        val cols: Int,
        val rows: Int,
        val value: RawValue,
        val address: Int,
        val end: Int,
        val imageSize: Int,
        val x: RawAxis,
        val y: RawAxis,
        val storedCols: Int,
        val storedRows: Int,
    )

    private enum class RecordVariant { V1, V2_HYBRID, V2 }

    private class Reader(val bytes: ByteArray, startOffset: Int = 0) {
        var position = startOffset
        fun take(count: Int): ByteArray {
            require(count >= 0 && count <= bytes.size - position) { "Truncated KP record" }
            return bytes.copyOfRange(position, position + count).also { position += count }
        }
        fun int(): Int = ByteBuffer.wrap(take(4)).order(ByteOrder.LITTLE_ENDIAN).int
        fun double(): Double = ByteBuffer.wrap(take(8)).order(ByteOrder.LITTLE_ENDIAN).double
        fun flag(): Boolean = when (val value = take(1)[0].toInt()) {
            0 -> false
            1 -> true
            else -> error("Invalid KP flag: $value")
        }
        fun mirrorI32(): Boolean = when (val value = int()) {
            0 -> false
            1 -> true
            else -> error("Invalid KP backwards int32: $value")
        }
        fun string(): String {
            val count = int()
            require(count in 0..65536) { "Invalid KP string length" }
            if (count == 0) return ""
            val text = take(count).toString(KP_CHARSET)
            require(take(1)[0] == 0.toByte()) { "Unterminated KP string" }
            return text
        }
        fun value(): RawValue = RawValue(string(), string(), double(), double())
        fun axis(variant: RecordVariant): RawAxis {
            val value = value()
            val source = int(); val address = int(); val type = int(); val width = int()
            int() // display base
            val mirrored: Boolean
            val reciprocal: Boolean
            when (variant) {
                RecordVariant.V1 -> {
                    mirrored = flag()
                    reciprocal = flag()
                }
                RecordVariant.V2_HYBRID -> {
                    mirrored = mirrorI32()
                    take(1) // 1-byte BackwardsPad
                    reciprocal = flag()
                }
                RecordVariant.V2 -> {
                    mirrored = flag(); reciprocal = flag(); take(2) // 4-byte flag word: Backwards, Reciprocal, FlagPad
                    take(9) // BackwardsPad
                    flag() // ReciprocalPad (0)
                }
            }
            int() // precision
            val signed = flag()
            val length = int(); require(length in 0..400000 && length % 4 == 0)
            val values = take(length)
            int(); int() // header length before the data address, signature byte
            return RawAxis(value, source, address, type, width, mirrored, reciprocal, signed, values)
        }
    }

    /** One named record of the stream, in stream order: its hint, and its definition when the layout is one MxT reads. */
    data class Entry(val hint: KpMapHint, val definition: KpMapDefinition?)

    fun parse(blob: ByteArray): Pair<List<KpMapHint>, List<KpMapDefinition>> = summarize(entries(blob))

    /**
     * The hints and definitions [parse] returns for [all]. Several folders contain duplicate copies of the same map.
     * Conflicting definitions for a name are withheld, since downstream merging is by name; of a map listed for two
     * MAP sensors, [forTheStockSensor] is kept.
     */
    fun summarize(all: List<Entry>): Pair<List<KpMapHint>, List<KpMapDefinition>> {
        val distinct = all.mapNotNull { it.definition }.distinct()
        val safe = distinct.groupBy { it.name }.values.mapNotNull { it.singleOrNull() ?: forTheStockSensor(it) }.sortedBy { it.name }
        return all.map { it.hint }.distinct().sortedBy { it.name } to safe
    }

    /**
     * The 2019 KP has a folder for BINs whose pressures are stored halved, so that a MAP sensor beyond 2560 hPa fits:
     * it lists DSLGRAD, DSLOFS and some twenty other maps again, the same bytes at twice the pressure per count. Of
     * two such copies, this is the one in the ECU's own units: the smaller factor of a pressure (hPa, hPa/V), the
     * larger one of something per pressure (%/100hPa). Null when [copies] differ in anything else.
     */
    private fun forTheStockSensor(copies: List<KpMapDefinition>): KpMapDefinition? {
        val (small, large) = copies.takeIf { it.size == 2 }?.sortedBy { abs(it.scale) } ?: return null
        fun bytes(map: KpMapDefinition) = map.tableDefinition?.let { t ->
            listOfNotNull(t.zAxis, t.xAxis, t.yAxis).map { listOf(it.address, it.type, it.sizeBits, it.rowCount, it.columnCount, it.lsbFirst) }
        }
        if (bytes(small) != bytes(large) || small.units != large.units || small.xScale != large.xScale || small.yScale != large.yScale) return null
        if (abs(large.scale / small.scale - 2) > 1e-3) return null
        return when {
            "hPa" in small.units.substringAfter('/', "") -> large
            small.units.substringBefore('/') == "hPa" -> small
            else -> null
        }
    }

    /**
     * Every named record of the counted standard v2 `intern` stream [blob], in stream order.
     *
     * [strict] rejects the whole stream for a record with an odd value (image size, factor, width, precision,
     * dimensions, term bytes), as a sign that the records are misframed. `292`/`329` files with such a record have
     * long been read, so [KpHintParser] passes false: the record's own values then decide whether it is a map or
     * only a hint, and the other records are kept. A stream that does not read to its exact end still fails.
     */
    fun entries(blob: ByteArray, strict: Boolean = true): List<Entry> =
        readStream(blob, startOffset = 0, variant = RecordVariant.V2, strict = strict)

    /** Every named record of a V2-hybrid (245-class) `intern` stream [blob], in stream order. */
    internal fun entriesHybrid(blob: ByteArray): List<Entry> =
        readStream(blob, startOffset = 0, variant = RecordVariant.V2_HYBRID)

    /** Every named record of an inline V1 (`1xx`) map list starting at [startOffset] in the raw KP container. */
    internal fun entriesV1(rawContainer: ByteArray, startOffset: Int): List<Entry> =
        readStream(rawContainer, startOffset = startOffset, variant = RecordVariant.V1)

    private fun readStream(
        bytes: ByteArray,
        startOffset: Int,
        variant: RecordVariant,
        strict: Boolean = true,
    ): List<Entry> {
        val r = Reader(bytes, startOffset)
        if (variant != RecordVariant.V1) {
            require(!r.flag()) { "Unsupported KP intern flag" }
        }
        val count = r.int(); require(count in 0..100000)
        val entries = mutableListOf<Entry>()
        var expectedImageSize: Int? = null
        repeat(count) { idx ->
            val raw = readMapRecord(r, variant, strict)
            if (expectedImageSize == null) {
                expectedImageSize = raw.imageSize
            } else {
                require(!strict || raw.imageSize == expectedImageSize) {
                    "KP map[$idx] imageSize 0x${raw.imageSize.toString(16)} disagrees with 0x${expectedImageSize.toString(16)}"
                }
            }
            // Dimensions no map has leave the record a hint; buildEntry must not allocate by them.
            val sized = raw.cols in 0..MAX_STANDARD_DIM && raw.rows in 0..MAX_STANDARD_DIM
            buildEntry(if (sized) raw else raw.copy(cols = 0, rows = 0))?.let { entries += it }
        }
        if (variant != RecordVariant.V1) {
            require(r.position == bytes.size) { "Trailing or unparsed KP records" }
        }
        return entries
    }

    private fun readMapRecord(r: Reader, variant: RecordVariant, strict: Boolean): RawMap {
        r.flag() // Marked
        if (variant == RecordVariant.V2) {
            r.int(); r.string(); r.flag() // LinkID, Comment, CommentFlag
        }
        val description = r.string()
        val organization = r.int(); r.int() // display pane (RWin)
        val type = r.int(); val width = r.int(); r.int(); r.int() // base (Radix), folder
        val name = r.string()
        // IDPad(4) + IDFlag(1) + [IDState(4) on V2 and V2_HYBRID] + Range(48)
        r.take((if (variant == RecordVariant.V1) 5 else 9) + 48)
        val reciprocal = r.flag(); val signed = r.flag(); r.flag(); r.flag() // Reciprocal, Signed, Difference, Percent
        val cols = r.int(); val rows = r.int()
        require(!strict || width in 1..8) { "KP map width out of range: $width" }
        require(!strict || (cols in 0..MAX_MAP_DIM && rows in 0..MAX_MAP_DIM)) { "KP map dims out of range: ${cols}x${rows}" }
        r.take(8) // Cursor[2]
        val precision = r.int()
        require(!strict || precision in -1..16) { "KP map precision out of range: $precision" }
        val value = r.value().exact(name)
        require(!strict || (value.factor.isFinite() && abs(value.factor) <= 1e9)) { "KP map factor out of range: ${value.factor}" }
        val address = r.int(); val end = r.int(); val imageSize = r.int()
        require(!strict || ((cols > 0 && rows > 0) || end == address)) { "Zero-dimension KP stub has nonzero byte span" }
        // ImageSizePad(8 on V2 only) + Addr2(4) + Addr2Flags(8) + Addr2ImageSize(4) + Addr2Pad(4)
        r.take(if (variant == RecordVariant.V2) 28 else 20)
        val x = r.axis(variant).let { it.copy(value = it.value.exact()) }
        val y = r.axis(variant).let { it.copy(value = it.value.exact()) }
        r.take(6) // Original(4) + YPad(2)
        val storedCols = r.int(); val storedRows = r.int()
        r.take(63) // ViewMode through ViewOffset
        val t0 = r.flag(); val t1 = r.flag(); r.flag() // Term2: first two bytes are always 1; third is 0 or 1
        require(!strict || (t0 && t1)) { "Unexpected KP record term2 prefix" }

        return RawMap(
            name = name,
            description = description,
            organization = organization,
            type = type,
            width = width,
            reciprocal = reciprocal,
            signed = signed,
            cols = cols,
            rows = rows,
            value = value,
            address = address,
            end = end,
            imageSize = imageSize,
            x = x,
            y = y,
            storedCols = storedCols,
            storedRows = storedRows,
        )
    }

    internal fun buildEntry(raw: RawMap): Entry? {
        // WinOLS keeps unnamed entries (often a map's axis on its own); there is no name to
        // offer or merge them by, so they are read past and left out.
        if (raw.name.isBlank()) return null
        if (raw.imageSize <= 0 || raw.address <= 0 || raw.end <= raw.address || raw.end > raw.imageSize) {
            return if (raw.address > 0) Entry(KpMapHint(raw.name, raw.description, raw.address), null) else null
        }
        val hint = KpMapHint(raw.name, raw.description, raw.address)
        // Keep unsupported encodings or mismatched start..end byte spans as hints, never fabricate writable definitions.
        if (raw.organization !in 2..5 || raw.reciprocal || !encoding(raw.type, raw.width) || !valid(raw.value) ||
            raw.end.toLong() - raw.address != raw.rows.toLong() * raw.cols * raw.width
        ) {
            return Entry(hint, null)
        }
        // Some KP exports (e.g. ME7 551M NMAXOG) store a 1x1 scalar alongside the adjacent word
        // (NMXDKPU) as cols=2, rows=1, stored counts 1x1, with both axes source=0. Offer only the
        // first word so generic table writers can never touch the second word.
        val firstWordScalar = raw.rows == 1 && raw.cols == 2 && raw.storedCols == 1 && raw.storedRows == 1 &&
            raw.x.source == 0 && raw.y.source == 0 && raw.end.toLong() - raw.address == 2L * raw.width
        if (firstWordScalar) {
            val z = definition("z", raw.value, raw.address, raw.type, raw.width, raw.signed, 1, 1)
            return Entry(hint, KpMapDefinition(
                raw.name, raw.description, raw.address, 1, 1, raw.width * 8, raw.value.factor, raw.value.unit, raw.address,
                -1, -1, raw.x.value.factor, raw.y.value.factor, raw.x.value.unit, raw.y.value.unit,
                TableDefinition(raw.name, raw.description, null, null, z),
                addressNote = false
            ))
        }
        // Type 5, "2D inverse", swaps only the stored counts. The ECU still holds the cells row by
        // row (`cols` contiguous): the 551M KP's KFZW reads as DAMOS and its XDF read it only so.
        val inverse = raw.organization == 5
        val xa = if (raw.cols > 1) axisDefinition("x", raw.x, raw.cols, raw.imageSize) else null
        val ya = if (raw.rows > 1) axisDefinition("y", raw.y, raw.rows, raw.imageSize) else null
        if (raw.storedCols != (if (inverse) raw.rows else raw.cols) ||
            raw.storedRows != (if (inverse) raw.cols else raw.rows) ||
            (raw.cols > 1 && xa == null) || (raw.rows > 1 && ya == null)
        ) {
            return Entry(hint, null)
        }
        val z = definition("z", raw.value, raw.address, raw.type, raw.width, raw.signed, raw.rows, raw.cols)
        return Entry(hint, KpMapDefinition(
            raw.name, raw.description, raw.address, raw.cols, raw.rows, raw.width * 8, raw.value.factor, raw.value.unit, raw.address,
            xa?.takeUnless { it.isVirtual }?.address ?: -1,
            ya?.takeUnless { it.isVirtual }?.address ?: -1,
            raw.x.value.factor, raw.y.value.factor, raw.x.value.unit, raw.y.value.unit,
            TableDefinition(raw.name, raw.description, xa, ya, z),
            addressNote = false
        ))
    }

    private fun encoding(type: Int, width: Int): Boolean = when (type) {
        1 -> width == 1
        2, 3 -> width == 2
        4, 5, 6, 7 -> width == 4
        else -> false
    }

    private fun valid(v: RawValue) = v.factor.isFinite() && v.factor != 0.0 && v.offset.isFinite()

    private fun axisDefinition(id: String, a: RawAxis, count: Int, imageSize: Int): AxisDefinition? {
        if (a.mirrored || a.reciprocal || !encoding(a.type, a.width) || !valid(a.value)) return null
        return when (a.source) {
            1 -> {
                if (a.address <= 0 || a.address.toLong() + count.toLong() * a.width > imageSize) return null
                definition(id, a.value, a.address, a.type, a.width, a.signed, 1, count)
            }
            4 -> freeEditableAxis(id, a, count)
            else -> null
        }
    }

    /**
     * WinOLS `DSFreeEditable` (source 4) embeds `count` consecutive elements of [a.width] bytes
     * inside a `4 * count` (zero-padded) blob rather than referencing BIN storage. Exposes them
     * as a virtual (read-only) [AxisDefinition] so [data.parser.bin.BinParser] displays exact
     * breakpoints and [data.writer.BinWriter] never attempts to write axis bytes to the BIN.
     */
    private fun freeEditableAxis(id: String, a: RawAxis, count: Int): AxisDefinition? {
        if (a.type in setOf(6, 7)) return null // float free-editable axes are not used in WinOLS
        if (a.values.size < count * a.width || count <= 0) return null
        val lsbFirst = a.type in setOf(1, 3, 5)
        val buf = ByteBuffer.wrap(a.values).order(if (lsbFirst) ByteOrder.LITTLE_ENDIAN else ByteOrder.BIG_ENDIAN)
        var nonZero = false
        val labels = List(count) { i ->
            val off = i * a.width
            val raw: Long = when (a.width) {
                1 -> if (a.signed) buf.get(off).toLong() else (buf.get(off).toInt() and 0xFF).toLong()
                2 -> if (a.signed) buf.getShort(off).toLong() else (buf.getShort(off).toInt() and 0xFFFF).toLong()
                4 -> if (a.signed) buf.getInt(off).toLong() else (buf.getInt(off).toLong() and 0xFFFF_FFFFL)
                else -> return null
            }
            if (raw != 0L) nonZero = true
            i to raw.toFloat()
        }
        if (!nonZero) return null
        return AxisDefinition(
            id = id,
            type = if (a.signed) 1 else 0,
            address = 0,
            indexCount = count,
            sizeBits = a.width * 8,
            rowCount = 1,
            columnCount = count,
            unit = a.value.unit,
            equation = "${a.value.factor} * X + ${a.value.offset}",
            varId = "X",
            axisValues = labels,
            majorStrideBits = -32,
            lsbFirst = lsbFirst,
            isFloat = false,
        )
    }

    private fun definition(
        id: String,
        v: RawValue,
        address: Int,
        type: Int,
        width: Int,
        signed: Boolean,
        rows: Int,
        cols: Int,
    ): AxisDefinition = AxisDefinition(
        id = id,
        type = if (signed) 1 else 0,
        address = address,
        indexCount = rows * cols,
        sizeBits = width * 8,
        rowCount = rows,
        columnCount = cols,
        unit = v.unit,
        equation = "${v.factor} * X + ${v.offset}",
        varId = "X",
        axisValues = emptyList(),
        lsbFirst = type in setOf(1, 3, 5, 7),
        isFloat = type in setOf(6, 7),
    )
}

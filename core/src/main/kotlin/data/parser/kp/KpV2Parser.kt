package data.parser.kp

import data.parser.xdf.AxisDefinition
import data.parser.winols.WinOlsScale
import data.parser.xdf.TableDefinition
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.Charset
import kotlin.math.abs

/** Counted v2 `intern` stream (outer format 0x124/0x149).
 * Field order was checked against the contributed MED9 bytes and the public
 * format notes at https://github.com/nyetlabs/xdfkit/blob/master/docs/kp-format.md.
 * This reader is independent of xdfkit and does not use its implementation.
 */
object KpV2Parser {
    private val KP_CHARSET: Charset = Charset.forName("ISO-8859-15")

    private data class Value(val description: String, val unit: String, val factor: Double, val offset: Double) {
        /** With the factor Bosch gave [map] (an axis when none is named), not WinOLS's first six decimals of it. */
        fun exact(map: String = ""): Value = copy(factor = WinOlsScale.exact(map, factor))
    }
    private data class Axis(val value: Value, val source: Int, val address: Int, val type: Int,
                            val width: Int, val mirrored: Boolean, val reciprocal: Boolean, val signed: Boolean)
    private class Reader(val bytes: ByteArray) {
        var position = 0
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
        fun string(): String {
            val count = int()
            require(count in 0..65536) { "Invalid KP string length" }
            if (count == 0) return ""
            val text = take(count).toString(KP_CHARSET)
            require(take(1)[0] == 0.toByte()) { "Unterminated KP string" }
            return text
        }
        fun value(): Value = Value(string(), string(), double(), double())
        fun axis(): Axis {
            val value = value()
            val source = int(); val address = int(); val type = int(); val width = int()
            int() // display base
            val mirrored = flag(); val reciprocal = flag(); take(2) // 292/329 4-byte flag word: Backwards, Reciprocal, FlagPad
            take(9) // BackwardsPad
            flag() // ReciprocalPad (0)
            int() // precision
            val signed = flag()
            val length = int(); require(length in 0..400000 && length % 4 == 0)
            take(length) // free-editable values; not promoted to writable axes
            int(); int() // header length before the data address, signature byte
            return Axis(value, source, address, type, width, mirrored, reciprocal, signed)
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

    /** Every named record of the counted stream [blob], in stream order. */
    fun entries(blob: ByteArray): List<Entry> {
        val r = Reader(blob)
        require(!r.flag()) { "Unsupported KP intern flag" }
        val count = r.int(); require(count in 0..100000)
        val entries = mutableListOf<Entry>()
        repeat(count) {
            r.flag(); r.int(); r.string(); r.flag() // marker, link, comment, comment flag
            val description = r.string()
            val organization = r.int(); r.int() // display pane
            val type = r.int(); val width = r.int(); r.int(); r.int() // base, folder
            val name = r.string()
            r.take(9 + 48) // ID state and raw display ranges
            val reciprocal = r.flag(); val signed = r.flag(); r.flag(); r.flag()
            val cols = r.int(); val rows = r.int()
            require(cols in 0..8192 && rows in 0..8192)
            r.take(12) // cursor and precision
            val value = r.value().exact(name)
            val address = r.int(); val end = r.int(); val imageSize = r.int()
            require((cols > 0 && rows > 0) || end == address) { "Zero-dimension KP stub has nonzero byte span" }
            r.take(28) // image padding, secondary address and image metadata
            val x = r.axis().let { it.copy(value = it.value.exact()) }; val y = r.axis().let { it.copy(value = it.value.exact()) }
            r.take(6)
            val storedCols = r.int(); val storedRows = r.int()
            r.take(63)
            repeat(3) { r.flag() } // trailing flags; 1, 1, 0 occurs in the ME7 551M KP
            // WinOLS keeps unnamed entries (often a map's axis on its own); there is no name to
            // offer or merge them by, so they are read past and left out.
            if (name.isBlank()) return@repeat
            if (imageSize <= 0 || address <= 0 || end <= address || end > imageSize) {
                if (address > 0) entries += Entry(KpMapHint(name, description, address), null)
                return@repeat
            }
            val hint = KpMapHint(name, description, address)
            // Keep unsupported encodings as hints, never fabricate writable definitions.
            if (organization !in 2..5 || reciprocal || !encoding(type, width) || !valid(value) ||
                end.toLong() - address != rows.toLong() * cols * width) {
                entries += Entry(hint, null)
                return@repeat
            }
            // Some KP exports (e.g. ME7 551M NMAXOG) store a 1x1 scalar alongside the adjacent word
            // (NMXDKPU) as cols=2, rows=1, stored counts 1x1, with both axes source=0. Offer only the
            // first word so generic table writers can never touch the second word.
            val firstWordScalar = rows == 1 && cols == 2 && storedCols == 1 && storedRows == 1 &&
                x.source == 0 && y.source == 0 && end.toLong() - address == 2L * width
            if (firstWordScalar) {
                val z = definition("z", value, address, type, width, signed, 1, 1)
                entries += Entry(hint, KpMapDefinition(
                    name, description, address, 1, 1, width * 8, value.factor, value.unit, address,
                    -1, -1, x.value.factor, y.value.factor, x.value.unit, y.value.unit,
                    TableDefinition(name, description, null, null, z),
                    addressNote = false
                ))
                return@repeat
            }
            // Type 5, "2D inverse", swaps only the stored counts. The ECU still holds the cells row by
            // row (`cols` contiguous): the 551M KP's KFZW reads as DAMOS and its XDF read it only so.
            val inverse = organization == 5
            val xa = if (cols > 1) axisDefinition("x", x, cols, imageSize) else null
            val ya = if (rows > 1) axisDefinition("y", y, rows, imageSize) else null
            if (storedCols != (if (inverse) rows else cols) || storedRows != (if (inverse) cols else rows) ||
                (cols > 1 && xa == null) || (rows > 1 && ya == null)) {
                entries += Entry(hint, null)
                return@repeat
            }
            val z = definition("z", value, address, type, width, signed, rows, cols)
            entries += Entry(hint, KpMapDefinition(
                name, description, address, cols, rows, width * 8, value.factor, value.unit, address,
                xa?.address ?: -1, ya?.address ?: -1, x.value.factor, y.value.factor, x.value.unit, y.value.unit,
                TableDefinition(name, description, xa, ya, z),
                addressNote = false
            ))
        }
        require(r.position == blob.size) { "Trailing or unparsed KP records" }
        return entries
    }

    private fun encoding(type: Int, width: Int): Boolean = when (type) {
        1 -> width == 1
        2, 3 -> width == 2
        4, 5, 6, 7 -> width == 4
        else -> false
    }
    private fun valid(v: Value) = v.factor.isFinite() && v.factor != 0.0 && v.offset.isFinite()
    private fun axisDefinition(id: String, a: Axis, count: Int, imageSize: Int): AxisDefinition? {
        if (a.source != 1 || a.mirrored || a.reciprocal || !encoding(a.type, a.width) || !valid(a.value)) return null
        if (a.address <= 0 || a.address.toLong() + count.toLong() * a.width > imageSize) return null
        return definition(id, a.value, a.address, a.type, a.width, a.signed, 1, count)
    }
    private fun definition(id: String, v: Value, address: Int, type: Int, width: Int, signed: Boolean,
                           rows: Int, cols: Int): AxisDefinition = AxisDefinition(
        id = id, type = if (signed) 1 else 0, address = address, indexCount = rows * cols,
        sizeBits = width * 8, rowCount = rows, columnCount = cols, unit = v.unit,
        equation = "${v.factor} * X + ${v.offset}", varId = "X", axisValues = emptyList(),
        lsbFirst = type in setOf(1, 3, 5, 7), isFloat = type in setOf(6, 7)
    )
}

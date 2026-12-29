package data.parser.csv

import java.util.Locale
import java.util.TreeSet
import kotlin.math.abs

/**
 * Works out how wide the breakpoints of each axis are (#597). A CSV row names one width, that of its values, and an
 * axis often has another: `TVUB` of the 551M holds words over breakpoints of one byte.
 *
 * In this order, and only from the export itself:
 * 1. A row at the axis' own address says the width. WinOLS lists many axes as rows without a name.
 * 2. A word never starts at an odd address on these ECUs.
 * 3. The next address the export names leaves no room for words.
 * 4. Words fill the space up to it exactly, or up to the count word that comes before the next axis.
 * 5. The scale is too fine for a byte to reach what the unit measures: 255 * 0.25 rpm is no engine speed.
 * 6. The values are bytes, and a byte does reach it at the axis' scale.
 *
 * What none of them settles stays null.
 */
internal object WinOlsCsvAxisWidths {

    private const val BYTE_MAX = 255.0

    /** [rows] with the widths of their axes, and with the file's byte order on rows of bytes, which name none. */
    fun settle(rows: List<WinOlsCsvMapDefinition>): List<WinOlsCsvMapDefinition> {
        val starts = TreeSet<Int>()
        val listed = HashMap<Int, MutableSet<Int>>()
        for (row in rows) {
            if (row.hasAddress) {
                starts += row.address
                listed.getOrPut(row.address) { mutableSetOf() } += row.sizeBits
            }
            if (row.hasXAxis) starts += row.xAddress
            if (row.hasYAxis) starts += row.yAddress
        }
        val valueWidths = HashMap<Pair<Int, Int>, MutableSet<Int>>()
        for (row in rows) {
            if (row.hasXAxis) valueWidths.getOrPut(row.xAddress to row.columns) { mutableSetOf() } += row.sizeBits
            if (row.hasYAxis) valueWidths.getOrPut(row.yAddress to row.rows) { mutableSetOf() } += row.sizeBits
        }
        val wordOrder = rows.filter { it.sizeBits > 8 }.map { it.lsbFirst }.distinct().singleOrNull()

        fun width(address: Int, count: Int, scale: Double, unit: String, valueBits: Int): Int? {
            // One point is no axis to interpolate on; nothing here can tell its width either.
            if (count <= 1) return valueBits
            listed[address]?.singleOrNull()?.takeIf { it == 8 || it == 16 }?.let { return it }
            if (address % 2 != 0) return 8
            val room = starts.higher(address)?.let { it - address }
            if (room != null) {
                if (room < 2 * count) return 8
                if (room == 2 * count || room == 2 * count + 2) return 16
            }
            val needed = topOf(unit) ?: return null
            if (!scale.isFinite() || scale == 0.0) return null
            if (BYTE_MAX * abs(scale) < needed) return 16
            return 8.takeIf { it in valueWidths.getValue(address to count) }
        }

        return rows.map { row ->
            row.copy(
                lsbFirst = if (row.sizeBits == 8) wordOrder ?: row.lsbFirst else row.lsbFirst,
                xSizeBits = if (row.hasXAxis) {
                    width(row.xAddress, row.columns, row.xScale, row.xUnits, row.sizeBits)
                } else row.xSizeBits,
                ySizeBits = if (row.hasYAxis) {
                    width(row.yAddress, row.rows, row.yScale, row.yUnits, row.sizeBits)
                } else row.ySizeBits,
            )
        }
    }

    /** The least an axis in [unit] goes up to, or null for a unit that says nothing about it. */
    private fun topOf(unit: String): Double? {
        val u = unit.trim().lowercase(Locale.ROOT)
        return when {
            listOf("u/min", "upm", "rpm", "1/min").any { it in u } -> 2000.0
            "%" in u -> 50.0
            "hpa" in u || "mbar" in u -> 500.0
            listOf("grad c", "deg c", "degc", "°c").any { it in u } -> 100.0
            "kw" in u -> 20.0 // crank angle
            else -> null
        }
    }
}

package replay

import java.io.File
import java.nio.charset.StandardCharsets
import kotlin.math.abs
import kotlin.math.max
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * W2: what Bosch's own description of the 551M 0002 software says each map is, and how that is compared with what
 * MxT shows.
 *
 *  - The DAMOS (`C22mb31g.dam`, private test data; its HEX is byte-identical to 8D0907551M-0002.bin) gives every
 *    characteristic's address, kind, element width, sign, conversion and axes.
 *  - The Funktionsrahmen's "SST 73.1" listing (private test data) names the maps each axis distribution feeds.
 *
 * Nothing here imports an MxT parser, writer or math class: the test hands over what MxT shows as plain
 * [ShownMap]s, and every expected value is decoded here from the BIN bytes.
 *
 * Record shapes (ISO-8859-1, CRLF; descriptions in braces contain commas):
 * ```
 * 2301, /SPZ, KFZW, {...}, 8, $811C72, $811C72         number, name, kind, address(es)
 * /SPW, 442, -1, -96, 95.25                            REG number, bytes per value (negative = signed), range
 * /SPX, 165, 1, 0, 10200, 3052                         the same for the x axis; group maps: last = distribution
 * /SPY, 256, 1, 0, 191.3, 3085
 * /FKX, 0, 0, 0                                        inline/fixed axes: point count (fixed: count, shift, start)
 * 442, /REG, zw_sb_q0p75, {}, 6, 0, {grad KW}, 2, 5, -96, 95.25
 * /REP, 255, 0, 0, 191.25, 0, 0;                       A, B, C, D
 * ```
 * A conversion is raw = (A * phys + B) / (C * phys + D), so phys = (D * raw - B) / (A - C * raw): KFZW's gives
 * raw * 191.25 / 255 = raw * 0.75, `temp_ub_q0p75_o48` (A 1, B 48, D 0.75) gives raw * 0.75 - 48.
 *
 * In the BIN (C167, little-endian, file offset = address - 0x800000):
 *  - a distribution (kind 6) is a count, then the breakpoints;
 *  - an inline curve or map (kinds 2, 3) is [nx]([ny]) x (y) z, the counts bytes unless every array is words, and
 *    each word array starting on an even address;
 *  - a group curve or map (7, 8) is z alone, its axes in the distributions the record names;
 *  - map values are stored x-major, y varying fastest;
 *  - fixed axes (4, 5) are not stored: raw[i] = start + i * 2^shift;
 *  - a record with two different addresses (34 of them) gives a pointer variable first and the data second.
 */
internal object DamosW2 {

    const val DAMOS_FILE = "example/me7/damos/C22mb31g.dam"
    const val FR_FILE = "example/me7/damos/me7-raw-SST73.1-distributions.txt"
    private const val FLASH_BASE = 0x800000

    // ── conversions ───────────────────────────────────────────────────────

    /** phys = (d * raw - b) / (a - c * raw). */
    data class Conv(val a: Double, val b: Double, val c: Double, val d: Double) {
        fun phys(raw: Long): Double = (d * raw - b) / (a - c * raw)

        /** The step of one raw count; 0 for the reciprocal conversions, which have none. */
        val quantum: Double get() = if (c == 0.0) abs(d / a) else 0.0

        companion object {
            /** As a definition file writes it: factor * raw + offset. */
            fun linear(factor: Double, offset: Double = 0.0) = Conv(1.0, -offset, 0.0, factor)
        }
    }

    /** Equal within half a quantum of [conv]. */
    fun close(expected: Double, actual: Double, conv: Conv): Boolean =
        abs(expected - actual) <= conv.quantum / 2 + 1e-9 * max(1.0, abs(expected))

    // ── the DAMOS ─────────────────────────────────────────────────────────

    class Reg(val name: String, val unit: String, val min: Double, val max: Double, val conv: Conv)

    /** `/SPW`, `/SPX` or `/SPY`: the REG, the bytes per element (negative = signed), and for group axes the distribution. */
    class Ref(val reg: Int, val bytes: Int, val distribution: Int)

    class Spz(
        val number: Int, val name: String, val kind: Int, val addresses: List<Int>,
        val w: Ref, val x: Ref, val y: Ref, val fkx: List<Int>, val fky: List<Int>
    ) {
        /** File offset of the data: the second address (equal to the first except for the pointer records). */
        val at: Int get() = addresses.last() - FLASH_BASE
    }

    /** Numbers stored in the BIN (or computed, for a fixed axis, where [at] is null). */
    class Axis(
        val label: String, val at: Int?, val width: Int, val signed: Boolean, val conv: Conv, val unit: String,
        val raw: LongArray
    ) {
        val values: DoubleArray get() = DoubleArray(raw.size) { conv.phys(raw[it]) }
        val count: Int get() = raw.size
    }

    /** One characteristic decoded: [nx] by [ny] values from [zAt], x-major. */
    class Layout(
        val name: String, val kind: Int, val zAt: Int, val width: Int, val signed: Boolean, val conv: Conv,
        val unit: String, val nx: Int, val ny: Int, val x: Axis?, val y: Axis?
    )

    fun raw(bin: ByteArray, at: Int, width: Int, signed: Boolean): Long {
        var v = 0L
        for (k in width - 1 downTo 0) v = (v shl 8) or (bin[at + k].toLong() and 0xff)
        val bits = 8 * width
        return if (signed && v >= (1L shl (bits - 1))) v - (1L shl bits) else v
    }

    class Damos(file: File) {
        val regs: Map<Int, Reg>
        val records: List<Spz>
        val byName: Map<String, Spz>
        private val byNumber: Map<Int, Spz>

        init {
            val lines = file.readText(StandardCharsets.ISO_8859_1).split("\r\n")
            val regs = HashMap<Int, Reg>()
            val records = ArrayList<Spz>()
            val head = Regex("""^\d+, /(SPZ|REG), .*""")
            for ((i, line) in lines.withIndex()) {
                val type = head.matchEntire(line)?.groupValues?.get(1) ?: continue
                val f = fields(line)
                if (type == "REG") {
                    val rep = fields(lines[i + 1])
                    check(rep[0] == "/REP") { "REG ${f[2]} without /REP" }
                    regs[f[0].toInt()] = Reg(
                        f[2], f[6].removeSurrounding("{", "}"), f[f.size - 2].toDouble(), f.last().toDouble(),
                        Conv(rep[1].toDouble(), rep[2].toDouble(), rep[3].toDouble(), rep[4].toDouble())
                    )
                } else {
                    val sub = HashMap<String, List<String>>()
                    var j = i + 1
                    while (j < lines.size && lines[j].startsWith("/") && !lines[j].startsWith("/ABL")) {
                        val s = fields(lines[j++])
                        sub.putIfAbsent(s[0], s.drop(1))
                    }
                    fun ref(key: String): Ref {
                        val s = sub.getValue(key)
                        return Ref(s[0].toInt(), s[1].toInt(), s.getOrNull(4)?.toIntOrNull() ?: 0)
                    }
                    records += Spz(
                        f[0].toInt(), f[2], f[4].toInt(), f.drop(5).filter { it.startsWith("$") }.map { it.drop(1).toInt(16) },
                        ref("/SPW"), ref("/SPX"), ref("/SPY"),
                        sub.getValue("/FKX").map { it.toInt() }, sub.getValue("/FKY").map { it.toInt() }
                    )
                }
            }
            this.regs = regs
            this.records = records
            byName = records.associateBy { it.name }
            byNumber = records.associateBy { it.number }
            assertEquals(records.size, byName.size, "DAMOS characteristic names are unique")
        }

        private fun fields(line: String): List<String> {
            val out = ArrayList<String>()
            val cur = StringBuilder()
            var depth = 0
            for (ch in line) {
                if (ch == '{') depth++
                if (ch == '}') depth--
                if (ch == ',' && depth == 0) {
                    out += cur.toString().trim()
                    cur.clear()
                } else cur.append(ch)
            }
            out += cur.toString().trim().removeSuffix(";")
            return out
        }

        fun record(number: Int): Spz = byNumber.getValue(number)

        private fun stored(label: String, bin: ByteArray, at: Int, count: Int, ref: Ref): Axis {
            val reg = regs.getValue(ref.reg)
            val width = abs(ref.bytes)
            val signed = ref.bytes < 0
            return Axis(label, at, width, signed, reg.conv, reg.unit, LongArray(count) { raw(bin, at + it * width, width, signed) })
        }

        private fun fixed(label: String, ref: Ref, fk: List<Int>): Axis {
            val reg = regs.getValue(ref.reg)
            val (count, shift, start) = fk
            return Axis(label, null, 0, false, reg.conv, reg.unit, LongArray(count) { start + it * (1L shl shift) })
        }

        /** A distribution: a count of the elements' own width, then the breakpoints. */
        fun distribution(rec: Spz, bin: ByteArray): Axis {
            check(rec.kind == 6) { "${rec.name} is kind ${rec.kind}, not a distribution" }
            val width = abs(rec.x.bytes)
            val count = raw(bin, rec.at, width, false).toInt()
            assertEquals(rec.fkx[0], count, "${rec.name}: count at 0x${rec.at.toString(16)}")
            return stored(rec.name, bin, rec.at + width, count, rec.x)
        }

        /** Where [rec]'s values and axes are in [bin]; null for strings. */
        fun layout(rec: Spz, bin: ByteArray): Layout? {
            var zAt = rec.at
            var zRef = rec.w
            var x: Axis? = null
            var y: Axis? = null
            var nx = 1
            var ny = 1
            when (rec.kind) {
                1 -> {}
                13 -> nx = rec.fkx[0]
                6 -> {
                    val d = distribution(rec, bin)
                    zAt = d.at!!
                    zRef = rec.x
                    nx = d.count
                }
                2, 3 -> {
                    val two = rec.kind == 3
                    val refs = listOfNotNull(rec.w, rec.x, rec.y.takeIf { two })
                    val countWidth = refs.minOf { abs(it.bytes) }
                    fun count(at: Int) = raw(bin, at, countWidth, false).toInt()
                    var p = rec.at
                    nx = count(p)
                    assertEquals(rec.fkx[0], nx, "${rec.name}: x count at 0x${p.toString(16)}")
                    p += countWidth
                    if (two) {
                        ny = count(p)
                        assertEquals(rec.fky[0], ny, "${rec.name}: y count at 0x${p.toString(16)}")
                        p += countWidth
                    }
                    fun aligned(at: Int, ref: Ref) = if (abs(ref.bytes) == 2) at + (at and 1) else at
                    p = aligned(p, rec.x)
                    x = stored("x", bin, p, nx, rec.x)
                    p += nx * x.width
                    if (two) {
                        p = aligned(p, rec.y)
                        y = stored("y", bin, p, ny, rec.y)
                        p += ny * y.width
                    }
                    zAt = aligned(p, rec.w)
                }
                4, 5 -> {
                    x = fixed("x", rec.x, rec.fkx)
                    nx = x.count
                    if (rec.kind == 5) {
                        y = fixed("y", rec.y, rec.fky)
                        ny = y.count
                    }
                }
                7, 8 -> {
                    x = distribution(record(rec.x.distribution), bin)
                    nx = x.count
                    if (rec.kind == 8) {
                        y = distribution(record(rec.y.distribution), bin)
                        ny = y.count
                    }
                }
                12 -> return null
                else -> error("${rec.name}: unknown kind ${rec.kind}")
            }
            val reg = regs.getValue(zRef.reg)
            return Layout(rec.name, rec.kind, zAt, abs(zRef.bytes), zRef.bytes < 0, reg.conv, reg.unit, nx, ny, x, y)
        }
    }

    // ── the decoder's own proof, before it judges MxT ─────────────────────

    /** [bin] is the stock 8D0907551M-0002.bin. */
    fun selfCheck(damos: Damos, bin: ByteArray) {
        assertEquals(
            mapOf(1 to 2978, 2 to 251, 3 to 109, 4 to 35, 5 to 2, 6 to 125, 7 to 217, 8 to 138, 12 to 6, 13 to 614),
            damos.records.groupingBy { it.kind }.eachCount(), "DAMOS records per kind"
        )

        // KFZW: "2301, /SPZ, KFZW, ..., 8, $811C72"; "/SPW, 442, -1"; REG 442 zw_sb_q0p75 = 191.25 / 255 = 0.75.
        // xxd -s 0x11c72: 22 22 1a 14 11 0a 00 00 f2 f2 f2 f2, so z[0][0] = 0x22 * 0.75 = 25.5 and
        // z[0][8] = (0xf2 - 256) * 0.75 = -10.5. Its axes: SPX 3052 SNM16ZUUB, SPY 3085 SRL12ZUUB.
        val kfzw = damos.layout(damos.byName.getValue("KFZW"), bin)!!
        assertEquals(listOf(8, 0x11C72, 1, true, 16, 12), listOf(kfzw.kind, kfzw.zAt, kfzw.width, kfzw.signed, kfzw.nx, kfzw.ny))
        assertEquals(25.5, kfzw.conv.phys(raw(bin, 0x11C72, 1, true)))
        assertEquals(-10.5, kfzw.conv.phys(raw(bin, 0x11C7A, 1, true)))
        // SNM16ZUUB: 0x100c1 = 10 (16 points), then 0b ... a3: 11 * 40 = 440 ... 163 * 40 = 6520 rpm.
        assertEquals(listOf(0x100C2, 16), listOf(kfzw.x!!.at, kfzw.x.count))
        assertEquals(440.0, kfzw.x.values.first())
        assertEquals(6520.0, kfzw.x.values.last())
        // SRL12ZUUB: 0x100fe = 0c (12 points), then 0d ... ff: 13 * 191.3 / 255 and 255 * 191.3 / 255; the REP
        // says 0.75, so 9.75 ... 191.25 %.
        assertEquals(listOf(0x100FF, 12), listOf(kfzw.y!!.at, kfzw.y.count))
        assertEquals(9.75, kfzw.y.values.first())
        assertEquals(191.25, kfzw.y.values.last())

        // KFMIRL, kind 3 at 0x14bb2: `10 00 0c 00` (16, 12 as words: every array is words), rpm from 0x14bb6
        // (`e0 06` = 1760 * 0.25 = 440), torque from 0x14bd6, values from 0x14bee (`39 01` = 313 * 0.75 / 32).
        val kfmirl = damos.layout(damos.byName.getValue("KFMIRL"), bin)!!
        assertEquals(listOf(0x14BB6, 0x14BD6, 0x14BEE), listOf(kfmirl.x!!.at, kfmirl.y!!.at, kfmirl.zAt))
        assertEquals(440.0, kfmirl.x.values.first())
        assertEquals(313 * 0.75 / 32, kfmirl.conv.phys(raw(bin, 0x14BEE, 2, false)))
        // LAMFA, kind 3 at 0x1c370: byte counts `0f 06`, 15 rpm bytes from 0x1c372 (`19` = 25 * 40 = 1000), then the
        // word axis on the next even address 0x1c382 (`a4 00` = 164 * 199.9969.. / 65536 = 0.5004..), z at 0x1c38e.
        val lamfa = damos.layout(damos.byName.getValue("LAMFA"), bin)!!
        assertEquals(listOf(0x1C372, 0x1C382, 0x1C38E), listOf(lamfa.x!!.at, lamfa.y!!.at, lamfa.zAt))
        assertEquals(1000.0, lamfa.x.values.first())
        assertEquals(164 * 200.0 / 65536, lamfa.y.values.first(), 1e-9)

        // REG 373 temp_ub_q0p75_o48 "/REP, 1, 48, 0, 0.75", range -48 ... 143.25: the offset is subtracted.
        assertEquals(-48.0, damos.regs.getValue(373).conv.phys(0))

        selfCheckRanges(damos)
        selfCheckWidths(damos)

        // Two addresses: the first is a pointer to the second. FNSA_0_A $813FD0 holds `5a 0b 06 02`, offset 0x0b5a
        // in page 0x206 = 0x818000 + 0x0b5a = $818B5A; the near ones (FKSTT_0_A `9a 4f`) hold the offset alone.
        val twice = damos.records.filter { it.addresses.distinct().size > 1 }
        assertEquals(34, twice.size, "records with a pointer")
        for (r in twice) {
            val pointer = raw(bin, r.addresses[0] - FLASH_BASE, 2, false).toInt()
            assertEquals(r.addresses[1] and 0x3FFF, pointer and 0x3FFF, "${r.name}: the pointer at its first address")
        }
    }

    /** Every REG's decoded raw range is the physical range the REG states. */
    private fun selfCheckRanges(damos: Damos) {
        val used = HashSet<Pair<Int, Int>>()
        for (r in damos.records) {
            if (r.kind == 12) continue
            if (r.w.bytes != 0) used += r.w.reg to r.w.bytes
            // Fixed axes (kinds 4, 5) are computed and their fields give no stored width.
            if (r.kind in listOf(2, 3, 6, 7, 8)) used += r.x.reg to r.x.bytes
            if (r.kind in listOf(3, 8)) used += r.y.reg to r.y.bytes
        }
        val wrong = used.mapNotNull { (number, bytes) ->
            val reg = damos.regs.getValue(number)
            // Its REP is all zeros: no conversion to check.
            if (reg.name == "zk10msxs_uw_b2p55T") return@mapNotNull null
            val bits = 8 * abs(bytes)
            var low = if (bytes < 0) -(1L shl (bits - 1)) else 0L
            val high = if (bytes < 0) (1L shl (bits - 1)) - 1 else (1L shl bits) - 1
            if (reg.conv.c != 0.0 && low == 0L) low = 1
            val ends = listOf(reg.conv.phys(low), reg.conv.phys(high))
            val slack = reg.conv.quantum * 1.01 + 1e-4 * max(1.0, abs(reg.max))
            if (abs(ends.min() - reg.min) <= slack && abs(ends.max() - reg.max) <= slack) null
            else "${reg.name} ($bytes bytes): decodes ${ends.min()} ... ${ends.max()}, states ${reg.min} ... ${reg.max}"
        }
        assertEquals(emptyList(), wrong, "REG conversions")
    }

    /**
     * Width and sign are the byte field of `/SPW`, `/SPX`, `/SPY`; most REG names say the same (`_ub`, `_sw`, an
     * `@_UW` override). Three names do not, and their REG ranges side with the byte field: temp_sb_q0p75 is
     * 0 ... 191.25 (unsigned), vfzg_ub_q1p25 -160 ... 158.75 (signed), nmot_ub_q0p25 0 ... 16383.75 (a word).
     */
    private fun selfCheckWidths(damos: Damos) {
        val override = Regex("""@_([US][BWL])$""")
        val suffix = Regex("""_([us][bwl])(?=_|$)""")
        val disagreeing = sortedSetOf<String>()
        for (r in damos.records) {
            if (r.kind == 12 || r.w.bytes == 0) continue
            val name = damos.regs.getValue(r.w.reg).name
            val code = override.find(name)?.groupValues?.get(1)?.lowercase() ?: suffix.find(name)?.groupValues?.get(1) ?: continue
            val bytes = mapOf('b' to 1, 'w' to 2, 'l' to 4).getValue(code[1]) * if (code[0] == 's') -1 else 1
            if (bytes != r.w.bytes) disagreeing += name
        }
        assertEquals(sortedSetOf("nmot_ub_q0p25", "temp_sb_q0p75", "vfzg_ub_q1p25"), disagreeing, "REG names against /SPW")
    }

    // ── the Funktionsrahmen ───────────────────────────────────────────────

    /** Map name to the distributions the "SST 73.1" listing files it under. */
    fun distributionsByMap(file: File): Map<String, Set<String>> {
        // A section starts at "-----...-----SNM16ZUUB"; its members are the lines that are one name and nothing
        // else, between description lines. Page headers and footers match neither.
        val section = Regex("""^-{20,}\s*([A-Z][A-Z0-9_]*)\s*$""")
        val member = Regex("""^[A-Z][A-Z0-9_]+$""")
        var current: String? = null
        var sections = 0
        val out = HashMap<String, MutableSet<String>>()
        for (line in file.readLines(StandardCharsets.UTF_8)) {
            val start = section.matchEntire(line)
            if (start != null) {
                current = start.groupValues[1]
                sections++
            } else if (current != null && member.matches(line.trim())) {
                out.getOrPut(line.trim()) { sortedSetOf() }.add(current)
            }
        }
        assertEquals(107, sections, "distribution sections in ${file.name}")
        // The listing's SNM16ZUUB and SRL12ZUUB sections both name KFZW.
        assertTrue(out.getValue("KFZW").containsAll(listOf("SNM16ZUUB", "SRL12ZUUB")), "KFZW's sections: ${out["KFZW"]}")
        return out
    }

    // ── what MxT shows ────────────────────────────────────────────────────

    /** An axis as the definition behind the screen describes it, and the breakpoints MxT shows for it. */
    class ShownAxis(
        val at: Int, val count: Int, val width: Int, val signed: Boolean, val littleEndian: Boolean,
        /** No address of its own: the definition lists labels (or nothing). */
        val virtual: Boolean, val unit: String, val values: DoubleArray
    )

    class ShownMap(
        val name: String, val zAt: Int, val zWidth: Int, val zSigned: Boolean, val zLittleEndian: Boolean,
        val rows: Int, val cols: Int, val zUnit: String, val z: List<DoubleArray>, val x: ShownAxis?, val y: ShownAxis?
    )

    // ── known definition differences ──────────────────────────────────────

    /** The definition files the pairs load. */
    enum class Def(val file: String) {
        XDF_2019("8D0907551M-20190711.xdf"),
        XDF_2019_NEW("8D0907551M-20190711-kfldhbn16.xdf"),
        XDF_2017("8D0907551M-20170411.xdf"),
        KP_2019("8D0907551M-20190711.kp")
    }

    /**
     * One way a definition describes a table differently from the DAMOS, as the definition file states it. The
     * comparison then expects exactly that reading from MxT, so a listed table is still checked byte for byte.
     * Widths are bytes per element, negative when signed.
     */
    sealed interface Claim {
        data class ZAt(val at: Int) : Claim
        data class ZType(val bytes: Int) : Claim
        data class ZConv(val factor: Double, val offset: Double = 0.0) : Claim
        data class ZUnit(val unit: String) : Claim
        /** The definition shows only the first [rows] rows of the map. */
        data class FirstRows(val rows: Int) : Claim
        /** The definition puts the x axis on the rows and the y axis on the columns of x-major values. */
        data object SwappedAxes : Claim
        data class AxisAt(val axis: Char, val at: Int) : Claim
        data class AxisType(val axis: Char, val bytes: Int) : Claim
        data class AxisConv(val axis: Char, val factor: Double, val offset: Double = 0.0) : Claim
        data class AxisUnit(val axis: Char, val unit: String) : Claim
        /** The definition types [labels] in as the breakpoints, so MxT shows those instead of the stored axis. */
        data class AxisLabels(val axis: Char, val labels: List<String>) : Claim
        /** The definition gives this dimension no axis at all, so MxT has none. */
        data class NoAxis(val axis: Char) : Claim
        /** MxT reads this axis from [at], which is not where the definition's maker stores it; not compared. */
        data class AxisUnread(val axis: Char, val at: Int) : Claim
        /** A table named after a characteristic that is not one: patch code, or a view the DAMOS has no record of. */
        data object NotInDamos : Claim
        /** The definition as parsed points this axis at [at]; MxT replaces it with the axis this BIN has. */
        data class ParsedAxis(val axis: Char, val at: Int) : Claim
    }

    /**
     * [copy] is for a table a definition lists more than once at one address, read differently: it names the one
     * meant by its values' type and equation, as "u8 40.000000 * X". Null covers every copy.
     */
    class Known(
        val defs: Set<Def>, val table: String, val zAt: Int, val claim: Claim, val why: String, val copy: String? = null
    ) {
        override fun toString() = "'$table' at 0x${zAt.toString(16)}${copy?.let { " [$it]" } ?: ""}: $claim ($why)"
    }

    /** A group map the DAMOS puts on [distribution] and the Funktionsrahmen of the other software files elsewhere. */
    class FrDifference(val map: String, val distribution: String, val listed: Set<String>, val why: String)

    class Problem(val check: String, val message: String)

    // ── name matching ─────────────────────────────────────────────────────

    private val word = Regex("""[A-Za-z0-9_]+""")

    /**
     * The characteristics [tableName] names, as whole words, longest first. A definition's variant suffix after a
     * name ("KFLBTS_0_A", "KFLDHBN_PSI", "KFMI_UM_TRANSPOSE") still names the characteristic before it.
     */
    fun named(damos: Damos, tableName: String): List<Spz> =
        word.findAll(tableName).mapNotNull { match ->
            generateSequence(match.value) { it.substringBeforeLast('_', "").ifEmpty { null } }
                .firstNotNullOfOrNull { damos.byName[it] }
        }.distinct().sortedByDescending { it.name.length }.toList()

    /** "Axis: ... KFLAMKR, ..." and the like: a table of breakpoints, not the map it names. */
    fun isAxisTable(tableName: String) = tableName.contains("axis", ignoreCase = true)

    // ── units ─────────────────────────────────────────────────────────────

    private val synonyms = mapOf(
        "upm" to "rpm", "u/min" to "rpm", "rpm" to "rpm",
        "grad kw" to "°kw", "°kw" to "°kw", "deg" to "°kw", "degress cw" to "°kw",
        "grad c" to "°c", "°c" to "°c",
        "-" to ""
    )

    fun unit(u: String): String = u.trim().lowercase().let { synonyms[it] ?: it }

    // ── comparing ─────────────────────────────────────────────────────────

    /** Everything about [shown] that is neither what the DAMOS says nor what a listed [claims] says. */
    fun compare(damos: Damos, bin: ByteArray, shown: ShownMap, claims: List<Claim>): List<Problem> {
        val problems = ArrayList<Problem>()
        if (Claim.NotInDamos in claims) return problems
        val records = named(damos, shown.name)
        if (isAxisTable(shown.name)) compareAxisTable(damos, bin, records, shown, claims, problems)
        else compareTable(damos.layout(records.first(), bin)!!, bin, shown, claims, problems)
        return problems
    }

    private fun hex(v: Int) = "0x${v.toString(16).uppercase()}"

    private fun type(width: Int, signed: Boolean) = "${if (signed) "s" else "u"}${8 * width}"

    private class Reading(var at: Int, var width: Int, var signed: Boolean, var conv: Conv)

    private fun zReading(layout: Layout, claims: List<Claim>, problems: MutableList<Problem>): Reading {
        val r = Reading(layout.zAt, layout.width, layout.signed, layout.conv)
        for (c in claims) when (c) {
            is Claim.ZAt -> {
                if (c.at == layout.zAt) problems += Problem("claim", "$c is what the DAMOS says")
                r.at = c.at
            }
            is Claim.ZType -> {
                if (abs(c.bytes) == layout.width && (c.bytes < 0) == layout.signed) problems += Problem("claim", "$c is what the DAMOS says")
                r.width = abs(c.bytes)
                r.signed = c.bytes < 0
            }
            is Claim.ZConv -> {
                val conv = Conv.linear(c.factor, c.offset)
                if (conv == layout.conv) problems += Problem("claim", "$c is what the DAMOS says")
                r.conv = conv
            }
            else -> {}
        }
        return r
    }

    private fun checkElements(
        what: String, expected: Reading, shown: ShownMap, problems: MutableList<Problem>
    ): Boolean {
        if (shown.zAt != expected.at) {
            problems += Problem("z-address", "$what: values at ${hex(expected.at)}, MxT reads ${hex(shown.zAt)}")
            return false
        }
        if (shown.zWidth != expected.width || shown.zSigned != expected.signed) {
            problems += Problem(
                "z-type", "$what: values are ${type(expected.width, expected.signed)}, MxT reads ${type(shown.zWidth, shown.zSigned)}"
            )
            return false
        }
        if (expected.width > 1 && !shown.zLittleEndian) problems += Problem("byte-order", "$what: MxT reads big-endian")
        return true
    }

    private fun checkUnit(check: String, what: String, damosUnit: String, shownUnit: String, claimed: String?, problems: MutableList<Problem>) {
        if (claimed != null) {
            if (unit(claimed) == unit(damosUnit)) problems += Problem("claim", "$what: unit '$claimed' agrees with the DAMOS")
            if (shownUnit != claimed) problems += Problem(check, "$what: unit listed as '$claimed', MxT shows '$shownUnit'")
        } else if (unit(shownUnit) != unit(damosUnit)) {
            problems += Problem(check, "$what: unit '$damosUnit' in the DAMOS, '$shownUnit' in MxT")
        }
    }

    private fun zUnitClaim(claims: List<Claim>) = claims.filterIsInstance<Claim.ZUnit>().singleOrNull()?.unit

    private fun compareTable(
        layout: Layout, bin: ByteArray, shown: ShownMap, claims: List<Claim>, problems: MutableList<Problem>
    ) {
        val what = "${layout.name} (kind ${layout.kind})"
        val z = zReading(layout, claims, problems)
        if (!checkElements(what, z, shown, problems)) return
        checkUnit("z-unit", what, layout.unit, shown.zUnit, zUnitClaim(claims), problems)

        val firstRows = claims.filterIsInstance<Claim.FirstRows>().singleOrNull()?.rows
        val swapped = Claim.SwappedAxes in claims
        val twoD = layout.nx > 1 && layout.ny > 1
        val count = layout.nx * layout.ny
        // Rows follow the DAMOS x axis ("straight"), or its y axis (the definition shows the map transposed).
        val straight: Boolean
        if (twoD) {
            // An axis listed as read from the wrong place says nothing about which way round the map is.
            val unread = claims.filterIsInstance<Claim.AxisUnread>().map { it.axis }
            fun at(id: Char, a: ShownAxis?) = a?.takeUnless { it.virtual || id in unread }?.at
            val nx = firstRows ?: layout.nx
            straight = when {
                swapped -> true
                layout.y!!.at != null && at('x', shown.x) == layout.y.at -> true
                layout.x!!.at != null && at('x', shown.x) == layout.x.at -> false
                layout.x.at != null && at('y', shown.y) == layout.x.at -> true
                layout.y.at != null && at('y', shown.y) == layout.y.at -> false
                else -> shown.rows == nx && shown.cols == layout.ny
            }
            val rows = if (straight) nx else layout.ny
            val cols = if (straight) layout.ny else nx
            if (shown.rows != rows || shown.cols != cols) {
                problems += Problem("shape", "$what: ${rows}x$cols, MxT shows ${shown.rows}x${shown.cols}")
                return
            }
        } else {
            straight = true
            if (shown.rows * shown.cols != count || minOf(shown.rows, shown.cols) != 1) {
                problems += Problem("shape", "$what: $count values, MxT shows ${shown.rows}x${shown.cols}")
                return
            }
        }

        // Values.
        val flat = shown.z.flatMap { it.asList() }
        if (shown.z.size != shown.rows || flat.size != shown.rows * shown.cols) {
            problems += Problem("z-values", "$what: MxT holds ${flat.size} values for ${shown.rows}x${shown.cols}")
            return
        }
        var wrong = 0
        var first = ""
        for (r in 0 until shown.rows) for (c in 0 until shown.cols) {
            val index = if (!twoD) r * shown.cols + c else if (straight) r * layout.ny + c else c * layout.ny + r
            val expected = z.conv.phys(raw(bin, z.at + index * z.width, z.width, z.signed))
            if (!close(expected, shown.z[r][c], z.conv)) {
                if (wrong++ == 0) first = "z[$r][$c] is $expected, MxT shows ${shown.z[r][c]}"
            }
        }
        if (wrong > 0) problems += Problem("z-values", "$what: $wrong of ${flat.size} values differ; first: $first")

        // Axes.
        if (twoD) {
            val rowsAxis = if (straight != swapped) layout.x!! else layout.y!!
            val colsAxis = if (straight != swapped) layout.y!! else layout.x!!
            requireAxis(what, 'x', shown.x, claims, problems)
            requireAxis(what, 'y', shown.y, claims, problems)
            shown.x?.let { compareAxis(what, 'x', colsAxis, bin, it, claims, firstRows.takeIf { !straight }, problems) }
            shown.y?.let { compareAxis(what, 'y', rowsAxis, bin, it, claims, firstRows.takeIf { straight }, problems) }
        } else {
            // A curve needs its breakpoints along the dimension MxT lays the values out in.
            if (layout.x != null && count > 1) {
                if (shown.cols == count) requireAxis(what, 'x', shown.x, claims, problems)
                else requireAxis(what, 'y', shown.y, claims, problems)
            }
            for ((id, axis, dimension) in listOf(Triple('x', shown.x, shown.cols), Triple('y', shown.y, shown.rows))) {
                val own = layout.x?.takeIf { dimension == count }
                // One point or none is a dummy axis, except along a curve's stored breakpoints.
                if (axis == null || (axis.count <= 1 && (own == null || count == 1))) continue
                if (own != null) compareAxis(what, id, own, bin, axis, claims, null, problems)
                // A characteristic without an axis here may carry index labels, but no stored breakpoints.
                else if (!axis.virtual) unread(what, id, axis, claims, "the DAMOS gives no axis there", problems)
            }
        }
    }

    /** [shown] is MxT's axis along a dimension the DAMOS has breakpoints for. */
    private fun requireAxis(what: String, id: Char, shown: ShownAxis?, claims: List<Claim>, problems: MutableList<Problem>) {
        val listed = Claim.NoAxis(id) in claims
        if (shown == null && !listed) problems += Problem("$id-missing", "$what: MxT has no $id axis")
        if (shown != null && listed) problems += Problem("claim", "$what: listed as having no $id axis, MxT has one")
    }

    private fun unread(
        what: String, id: Char, shown: ShownAxis, claims: List<Claim>, why: String, problems: MutableList<Problem>
    ) {
        val claim = claims.filterIsInstance<Claim.AxisUnread>().singleOrNull { it.axis == id }
        if (claim == null) problems += Problem("$id-axis", "$what: MxT reads a $id axis at ${hex(shown.at)}; $why")
        else if (shown.at != claim.at) problems += Problem("$id-axis", "$what: listed as read from ${hex(claim.at)}, MxT reads ${hex(shown.at)}")
    }

    private fun compareAxis(
        what: String, id: Char, damosAxis: Axis, bin: ByteArray, shown: ShownAxis, claims: List<Claim>,
        firstOnly: Int?, problems: MutableList<Problem>
    ) {
        claims.filterIsInstance<Claim.AxisUnread>().singleOrNull { it.axis == id }?.let {
            if (it.at == damosAxis.at) problems += Problem("claim", "$what: $it is where the DAMOS has it")
            unread(what, id, shown, claims, "", problems)
            return
        }
        var at = damosAxis.at
        var width = damosAxis.width
        var signed = damosAxis.signed
        var conv = damosAxis.conv
        var claimedUnit: String? = null
        var labels: List<String>? = null
        for (c in claims) when {
            c is Claim.AxisAt && c.axis == id -> {
                if (c.at == damosAxis.at) problems += Problem("claim", "$what: $c is what the DAMOS says")
                at = c.at
            }
            c is Claim.AxisType && c.axis == id -> {
                if (abs(c.bytes) == damosAxis.width && (c.bytes < 0) == damosAxis.signed) {
                    problems += Problem("claim", "$what: $c is what the DAMOS says")
                }
                width = abs(c.bytes)
                signed = c.bytes < 0
            }
            c is Claim.AxisConv && c.axis == id -> {
                val claimed = Conv.linear(c.factor, c.offset)
                if (claimed == damosAxis.conv) problems += Problem("claim", "$what: $c is what the DAMOS says")
                conv = claimed
            }
            c is Claim.AxisUnit && c.axis == id -> claimedUnit = c.unit
            c is Claim.AxisLabels && c.axis == id -> labels = c.labels
        }
        val count = firstOnly ?: damosAxis.count
        if (labels != null) {
            if (!shown.virtual || damosAxis.at == null) problems += Problem("claim", "$what: $id axis is not typed-in labels for a stored axis")
            // A blank label is no number, so only the numbered ones are compared.
            if (shown.values.size != labels.size || labels.indices.any { labels[it].isNotBlank() && labels[it].toDouble() != shown.values[it] }) {
                problems += Problem("$id-values", "$what: the definition labels the $id axis $labels, MxT shows ${shown.values.toList()}")
            }
            checkUnit("$id-unit", "$what $id axis", damosAxis.unit, shown.unit, claimedUnit, problems)
            return
        } else if (at == null) {
            if (!shown.virtual) {
                problems += Problem("$id-address", "$what: the $id axis is fixed, not stored; MxT reads one at ${hex(shown.at)}")
                return
            }
        } else if (shown.virtual) {
            problems += Problem("$id-address", "$what: $id axis stored at ${hex(at)}, MxT shows labels")
            return
        } else {
            if (shown.at != at) {
                problems += Problem("$id-address", "$what: $id axis at ${hex(at)}, MxT reads ${hex(shown.at)}")
                return
            }
            if (shown.width != width || shown.signed != signed) {
                problems += Problem("$id-type", "$what: $id axis is ${type(width, signed)}, MxT reads ${type(shown.width, shown.signed)}")
                return
            }
            if (width > 1 && !shown.littleEndian) problems += Problem("byte-order", "$what: $id axis read big-endian")
        }
        if (shown.values.size != count) {
            problems += Problem("$id-count", "$what: $id axis has $count points, MxT shows ${shown.values.size}")
            return
        }
        // A claim that moves or retypes the axis reads those bytes; otherwise the DAMOS elements are used.
        val moved = at != damosAxis.at || width != damosAxis.width || signed != damosAxis.signed
        val expected = DoubleArray(count) { i ->
            conv.phys(if (moved) raw(bin, at!! + i * width, width, signed) else damosAxis.raw[i])
        }
        val i = expected.indices.firstOrNull { !close(expected[it], shown.values[it], conv) }
        if (i != null) problems += Problem("$id-values", "$what: $id[$i] is ${expected[i]}, MxT shows ${shown.values[i]}")
        checkUnit("$id-unit", "$what $id axis", damosAxis.unit, shown.unit, claimedUnit, problems)
    }

    /** A table of breakpoints must be one of the axes of a characteristic it names, whole. */
    private fun compareAxisTable(
        damos: Damos, bin: ByteArray, records: List<Spz>, shown: ShownMap, claims: List<Claim>,
        problems: MutableList<Problem>
    ) {
        val what = "axis table of ${records.joinToString { it.name }}"
        val axes = records.flatMap { rec ->
            val layout = damos.layout(rec, bin)!!
            // A distribution's own breakpoints are its values.
            if (rec.kind == 6) listOf(damos.distribution(rec, bin)) else listOfNotNull(layout.x, layout.y)
        }
        val claimedAt = claims.filterIsInstance<Claim.ZAt>().singleOrNull()?.at
        // Matched by address; a claimed address stands in for the axis with the definition's point count.
        val axis = if (claimedAt == null) axes.firstOrNull { it.at == shown.zAt }
        else axes.firstOrNull { it.count == shown.rows * shown.cols }
        if (axis?.at == null) {
            problems += Problem(
                "z-address",
                "$what: axes at ${axes.mapNotNull { it.at }.distinct().joinToString { hex(it) }}, MxT reads ${hex(shown.zAt)}"
            )
            return
        }
        val layout = Layout(records.first().name, 6, axis.at, axis.width, axis.signed, axis.conv, axis.unit, axis.count, 1, null, null)
        val z = zReading(layout, claims, problems)
        if (!checkElements(what, z, shown, problems)) return
        checkUnit("z-unit", what, axis.unit, shown.zUnit, zUnitClaim(claims), problems)
        val flat = shown.z.flatMap { it.asList() }
        if (flat.size != axis.count || minOf(shown.rows, shown.cols) != 1) {
            problems += Problem("shape", "$what: ${axis.count} breakpoints, MxT shows ${shown.rows}x${shown.cols}")
            return
        }
        val i = flat.indices.firstOrNull { !close(z.conv.phys(raw(bin, z.at + it * z.width, z.width, z.signed)), flat[it], z.conv) }
        if (i != null) {
            problems += Problem(
                "z-values", "$what: [$i] is ${z.conv.phys(raw(bin, z.at + i * z.width, z.width, z.signed))}, MxT shows ${flat[i]}"
            )
        }
    }
}

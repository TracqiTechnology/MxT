package replay

import org.w3c.dom.Element
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import kotlin.math.abs

/**
 * An XDF read from its text, and maps read from a BIN's bytes with it. It shares no code with MxT's parser,
 * writer or equation evaluator, so a mistake in one of those cannot hide itself in a test that compares with this.
 *
 * What it knows about the format: `BASEOFFSET` (added, or subtracted when `subtract="1"`), `mmedtypeflags`
 * (1 signed, 2 low byte first, 4 column by column), sizes, row and column counts, `MATH` equations in X, and
 * axes that point at another table (`embedinfo type="3"`). [extra] are tables read by hand from another definition.
 * With [sixDecimals] the scales are rounded as WinOLS stores them in a KP, except those below 0.0001: MxT reads
 * Bosch's exact ones there, as this XDF writes them out (but for 1/16384, which it cuts to 0.000061 itself).
 *
 * MxT departs from the text in two places, where the ME7 551M's XDFs are wrong, and so does this: [ECU_AXES], and KFURL's
 * factor, which is 0.3 / 65536 or half of that and not the rounded 0.000005, 0.000003 or 0.0000025.
 */
class RawXdf(file: File, extra: List<Table> = emptyList(), private val sixDecimals: Boolean = false, oneByteKfzwLoad: Boolean = false) {

    data class Axis(
        val address: Int?, val bits: Int, val rows: Int, val cols: Int, val signed: Boolean, val lowFirst: Boolean,
        val byColumn: Boolean, val equation: String, val link: Int?, val labels: List<Double>, val units: String = "",
    ) {
        val bytes: IntRange? get() = address?.let { it until it + rows * cols * (bits / 8) }

        fun raw(bin: ByteArray, r: Int, c: Int): Long {
            val size = bits / 8
            val at = address!! + size * if (byColumn) c * rows + r else r * cols + c
            val unsigned = (0 until size).fold(0L) { acc, k ->
                acc or ((bin[at + k].toLong() and 0xff) shl (8 * if (lowFirst) k else size - 1 - k))
            }
            return if (signed && unsigned shr (bits - 1) == 1L) unsigned - (1L shl bits) else unsigned
        }

        fun value(raw: Double): Double = Equation(equation).at(raw)
        fun values(bin: ByteArray): List<List<Double>> = List(rows) { r -> List(cols) { c -> value(raw(bin, r, c).toDouble()) } }

        /** The largest value this many bits can hold. */
        fun largest(): Double = value((if (signed) (1L shl (bits - 1)) - 1 else (1L shl bits) - 1).toDouble())

        /** The largest step one raw count makes at the stored values: what storing a value can round away. */
        fun oneCount(bin: ByteArray): Double {
            var step = 0.0
            for (r in 0 until rows) for (c in 0 until cols) raw(bin, r, c).toDouble().let { step = maxOf(step, abs(value(it + 1) - value(it))) }
            return step
        }
    }

    data class Table(val title: String, val description: String, val id: Int?, val x: Axis?, val y: Axis?, val z: Axis) {
        val name: String get() = title.trim()

        /** Bosch's name, where the description begins with it: MED17's titles say what the map does. */
        val symbol: String get() = description.trim().substringBefore(' ')
        val isIgnitionAngle: Boolean get() = Regex("grad\\s*kw|°\\s*(crk|kw)", RegexOption.IGNORE_CASE).containsMatchIn(z.units)

        /** The engine-speed axis of a map: its breakpoints end in the thousands. MED9 lists it as x, the others as y. */
        fun speedAxis(bin: ByteArray): Axis = listOfNotNull(y, x).firstOrNull { it.address != null && it.values(bin).flatten().last() > 1500 } ?: error("$title has no engine-speed axis")

        /** The axis that is not engine speed: load, torque or pressure. */
        fun otherAxis(bin: ByteArray): Axis = if (speedAxis(bin) === x) y!! else x!!

        /** Between the breakpoints as the ECU reads it: a straight line on both axes, held at the ends. */
        fun at(bin: ByteArray, other: Double, speed: Double): Double {
            val onX = speedAxis(bin) === x
            fun place(axis: List<Double>, v: Double): Pair<Int, Double> {
                val i = axis.indexOfLast { it <= v }.coerceIn(0, axis.size - 2)
                return i to ((v - axis[i]) / (axis[i + 1] - axis[i])).coerceIn(0.0, 1.0)
            }
            val (o, p) = place(otherAxis(bin).values(bin).flatten(), other)
            val (s, q) = place(speedAxis(bin).values(bin).flatten(), speed)
            val cells = z.values(bin)
            fun cell(o: Int, s: Int) = if (onX) cells[o][s] else cells[s][o]
            return (cell(o, s) * (1 - p) + cell(o + 1, s) * p) * (1 - q) + (cell(o, s + 1) * (1 - p) + cell(o + 1, s + 1) * p) * q
        }

        /**
         * Every cell of this KFMI_UM that was more than 1 % of torque off [kfmiop] in [after] is on it now, and the others kept
         * their bytes. A KFMIOP that moved by more than that all over [mustMove] some.
         */
        fun assertFollows(kfmiop: Table, before: ByteArray, after: ByteArray, what: String, mustMove: Boolean = true) {
            val speeds = speedAxis(after).values(after).flatten(); val loads = otherAxis(after).values(after).flatten()
            val onX = speedAxis(after) === x
            var moved = 0
            for (s in speeds.indices) for (l in loads.indices) {
                val (r, c) = if (onX) l to s else s to l
                val torque = minOf(kfmiop.at(after, loads[l], speeds[s]), z.largest())
                val was = z.values(before)[r][c]; val now = z.values(after)[r][c]
                if (abs(was - torque) > 1.0) { moved++; check(abs(now - torque) <= z.oneCount(after)) { "$what: KFMI_UM at ${loads[l]} % and ${speeds[s]} rpm holds $now, KFMIOP $torque" } }
                else check(now == was) { "$what: KFMI_UM at ${loads[l]} % and ${speeds[s]} rpm went from $was to $now, and KFMIOP has $torque" }
            }
            check(moved > 0 || !mustMove) { "$what: KFMI_UM did not have to follow KFMIOP" }
        }
    }

    private val base: Int
    private val lowFirstByDefault: Boolean
    private val signedByDefault: Boolean
    val tables: List<Table>

    init {
        // TunerPro reads to the end of the file: the DTC XDFs close the root in the middle and go on, the big ones never close it.
        val text = file.readText(Charsets.ISO_8859_1).replace("</XDFFORMAT>", "") + "</XDFFORMAT>"
        val root = DocumentBuilderFactory.newInstance().newDocumentBuilder()
            .parse(text.replaceFirst(Regex("^<\\?xml[^>]*\\?>"), "").reader().let { org.xml.sax.InputSource(it) }).documentElement
        val offset = root.all("BASEOFFSET").firstOrNull()
        base = offset?.let { number(it.getAttribute("offset"))!! * if (it.getAttribute("subtract") == "1") -1 else 1 } ?: 0
        val defaults = root.all("DEFAULTS").firstOrNull()
        lowFirstByDefault = defaults?.getAttribute("lsbfirst") == "1"
        signedByDefault = defaults?.getAttribute("signed") == "1"
        // A constant (KRKTE, a limit) holds its address and equation itself, where a table holds them on its axes.
        val constants = root.children("XDFCONSTANT").map { Table(it.words("title"), it.words("description"), number(it.getAttribute("uniqueid")), null, null, axis(it)) }
        val read = root.children("XDFTABLE").map { t ->
            val axes = t.children("XDFAXIS").associateBy { it.getAttribute("id") }
            Table(
                t.words("title"), t.words("description"),
                number(t.getAttribute("uniqueid")), axes["x"]?.let { axis(it, breakpoints = true) }, axes["y"]?.let { axis(it, breakpoints = true) }, axis(axes.getValue("z")),
            )
        }
        val byId = read.filter { it.id != null && it.id != 0 }.associateBy { it.id }
        // The table an axis points at may give any row and column count (the 404 XDFs write 14 x 14 for 14 loads): this axis's own count holds.
        fun follow(a: Axis?): Axis? = a?.link?.let { byId[it]?.z }?.copy(rows = 1, cols = a.cols) ?: a
        tables = read.map { it.copy(x = follow(it.x), y = follow(it.y)) }.map { t ->
            fun ecuMatch(a: Axis?): EcuAxis? = ECU_AXES.firstOrNull { it.wrongMap == t.z.address && it.wrong == a?.address }
            fun ecu(a: Axis?): Axis? = ecuMatch(a)?.let { a?.copy(address = it.right) } ?: a
            val zFixed = (ecuMatch(t.x) ?: ecuMatch(t.y))?.let { if (it.wrongMap != it.map) t.z.copy(address = it.map) else t.z } ?: t.z
            fun load(a: Axis?): Axis? = if (oneByteKfzwLoad && a?.address == KFZW_LOAD_16_BIT) a.copy(address = KFZW_LOAD_8_BIT, bits = 8, equation = "0.750000 * X") else a
            t.copy(x = load(ecu(t.x)), y = ecu(t.y), z = if (t.name == "KFURL") zFixed.copy(equation = kfurl(zFixed.equation)) else zFixed)
        } + constants + extra
    }

    private fun kfurl(equation: String): String = when (equation.substringBefore('*').trim()) {
        "0.000005" -> "0.00000457763671875 * X"
        "0.000003", "0.0000025" -> "0.000002288818359375 * X"
        else -> equation
    }

    class EcuAxis(val name: String, val map: Int, val wrong: Int, val right: Int, val wrongMap: Int = map)

    companion object {
        /**
         * The 551M's two KFZW load axes: the 16-bit one of a patched BIN, where the 2017 and 2019 definitions put
         * "KFZW (16-bit load)", and the one-byte timing load axis of the stock code ("Axis: Load (timing)").
         */
        private const val KFZW_LOAD_16_BIT = 0x10032
        private const val KFZW_LOAD_8_BIT = 0x100FF

        /**
         * The axes some 551M definitions take from another place than the ECU: the map and where its values are, the place in
         * those definitions, and the ECU's, from the DAMOS (DamosW2) and the 2019 XDF. The BIN has the count in front of each.
         */
        val ECU_AXES: List<EcuAxis> = listOf(
            EcuAxis("KFTARX", 0x1DBD2, 0x15FD8, 0x12AB6), EcuAxis("KFTARXZK", 0x1DC52, 0x15FD8, 0x12AB6),
            EcuAxis("KFFLLDE", 0x1DA52, 0x15FD8, 0x12AB6), EcuAxis("KFFSLDE", 0x1DAD2, 0x15FD8, 0x12AB6),
            EcuAxis("KFWPLGTA", 0x19749, 0x12AE2, 0x12AB6), EcuAxis("KFLDHBN", 0x19816, 0x197B6, 0x10085),
            EcuAxis("TABLDOBN", 0x197E2, 0x197B6, 0x10085), EcuAxis("TLDOBAN", 0x197EA, 0x197B6, 0x10085),
            EcuAxis("LDORXN", 0x19856, 0x197B6, 0x10085), EcuAxis("LDPBN", 0x1985E, 0x197B6, 0x10085),
            EcuAxis("RLKRLDA", 0x19866, 0x197B6, 0x10085), EcuAxis("WPEDKO", 0x11F8D, 0x11F34, 0x11F40),
            EcuAxis("KFFWL_0_A", 0x18CEF, 0x10165, 0x10158), EcuAxis("KFFWL_1_A", 0x18D7F, 0x10165, 0x10158),
            EcuAxis("KFMDZOF_UM", 0x14129, 0x1407E, 0x14075), EcuAxis("KFDYES", 0x1CB3E, 0x18278, 0x18267),
            EcuAxis("KFNLLNST", 0x19A21, 0x1830A, 0x18303, wrongMap = 0x19A1B),
            EcuAxis("NFSM", 0x19A58, 0x1830A, 0x18303), EcuAxis("NLL2M_0_A", 0x19A5F, 0x1830A, 0x18303),
            EcuAxis("NLL2M_1_A", 0x19A65, 0x1830A, 0x18303), EcuAxis("NLLM", 0x19A7C, 0x1830A, 0x18303),
        )
    }

    /** The table called [title] whose values start at [address] of the BIN file. */
    fun table(title: String, address: Int): Table =
        tables.firstOrNull { it.name == title.trim() && it.z.address == address }
            ?: throw AssertionError("the XDF text has no '$title' at 0x${address.toString(16)}; it has ${tables.filter { it.name == title.trim() }.map { it.z.address?.toString(16) }}")

    /** Breakpoints are one run of `indexcount` elements, whatever row and column count the element also names. */
    private fun axis(e: Element, breakpoints: Boolean = false): Axis {
        val data = e.children("EMBEDDEDDATA").firstOrNull()
        val flags = data?.getAttribute("mmedtypeflags")?.let(::number)
        val count = e.children("indexcount").firstOrNull()?.textContent?.trim()?.toIntOrNull() ?: 1
        val address = data?.getAttribute("mmedaddress")?.let(::number)?.takeIf { it != 0 }?.let { it + base }
        val rows = data?.getAttribute("mmedrowcount")?.let(::number)?.takeIf { it > 0 && !breakpoints }
        val cols = data?.getAttribute("mmedcolcount")?.let(::number)?.takeIf { it > 0 && !breakpoints }
        return Axis(
            address, number(data?.getAttribute("mmedelementsizebits").orEmpty()) ?: 8,
            rows ?: 1, cols ?: if (rows != null) 1 else count,
            signed = flags?.let { it and 1 != 0 } ?: signedByDefault, lowFirst = flags?.let { it and 2 != 0 } ?: lowFirstByDefault,
            byColumn = (flags ?: 0) and 4 != 0,
            equation = e.children("MATH").firstOrNull()?.getAttribute("equation")?.let(::scale) ?: "X",
            link = e.children("embedinfo").firstOrNull { it.getAttribute("type") == "3" }?.getAttribute("linkobjid")?.let(::number),
            labels = e.children("LABEL").mapNotNull { it.getAttribute("value").trim().toDoubleOrNull() },
            units = e.words("units").trim(),
        )
    }

    private fun scale(equation: String): String = if (!sixDecimals) equation else
        equation.replace(Regex("\\d*\\.\\d{6,}")) {
            val exact = it.value.toBigDecimal()
            if (exact < java.math.BigDecimal("0.0001")) it.value.replace(Regex("^0?\\.000061$"), "0.00006103515625")
            else exact.setScale(6, java.math.RoundingMode.HALF_UP).toPlainString()
        }

    private fun Element.words(tag: String): String = children(tag).firstOrNull()?.textContent.orEmpty()

    private fun Element.children(tag: String): List<Element> =
        (0 until childNodes.length).mapNotNull { childNodes.item(it) as? Element }.filter { it.tagName == tag }

    private fun Element.all(tag: String): List<Element> = getElementsByTagName(tag).let { l -> List(l.length) { l.item(it) as Element } }

    private fun number(text: String): Int? {
        val t = text.trim().trimEnd(']')
        return if (t.startsWith("0x", ignoreCase = true)) t.drop(2).toLongOrNull(16)?.toInt() else t.toIntOrNull()
    }

    /** `0.75 * X - 48`, `(X*.75)-48`, `X/40`: numbers, X, + - * / and brackets. */
    private class Equation(text: String) {
        private val s = text.filterNot { it.isWhitespace() }
        private var at = 0
        private var x = 0.0

        fun at(value: Double): Double {
            at = 0; x = value
            return sum().also { check(at == s.length) { "cannot read the equation '$s' from character $at" } }
        }

        private fun peek(): Char? = s.getOrNull(at)
        private fun sum(): Double {
            var v = product()
            while (peek() == '+' || peek() == '-') v = if (s[at++] == '+') v + product() else v - product()
            return v
        }
        private fun product(): Double {
            var v = factor()
            while (peek() == '*' || peek() == '/') v = if (s[at++] == '*') v * factor() else v / factor()
            return v
        }
        private fun factor(): Double = when (val c = peek()) {
            '-' -> { at++; -factor() }
            '+' -> { at++; factor() }
            '(' -> { at++; sum().also { check(peek() == ')') { "no closing bracket in '$s'" }; at++ } }
            'X', 'x' -> { at++; x }
            else -> {
                val end = Regex("[0-9.]+([eE][+-]?[0-9]+)?").matchAt(s, at)?.range?.last ?: error("cannot read '$c' in the equation '$s'")
                s.substring(at, end + 1).toDouble().also { at = end + 1 }
            }
        }
    }
}

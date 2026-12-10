package data.writer

import data.parser.bin.BinParser
import data.parser.xdf.AxisDefinition
import data.parser.xdf.TableDefinition
import data.parser.xdf.XdfParser
import domain.math.map.Map3d
import java.io.ByteArrayInputStream
import kotlin.math.abs
import java.io.File
import java.io.FileInputStream
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import support.GlobalTestStateSnapshot
import support.PrivateTestData
import support.RequiresPrivateTestData
import support.SharedAxisResampleOracle
import replay.ReplayFixtures

/**
 * Bug: on ME7 551M, KFMIOP, KFZWOP and KFZWOP2 store their breakpoints in the same
 * bytes (load 0x162E8, rpm 0x12B04). Writing KFMIOP with a rescaled load axis moved
 * the breakpoints under KFZWOP/KFZWOP2 without resampling their values — and KFZWOP2,
 * absent from the MBox profile, was never resampled at all. The same applies to the
 * MED17 linked-axis families (404E: KFZWOP's load axis 0x35260 is stored once for the
 * 18-table 'Opt model ref ignition' family).
 *
 * Mechanism (Admiral decision): BinWriter never writes tables the user didn't ask
 * for. It refuses an axis change on shared storage unless the batch includes every
 * table on that storage (SharedAxisWriteRefusedException.missing lists them; the
 * detection is #133's, bug #15); the caller builds the full resampled batch with
 * SharedAxisBatch.build and retries.
 */
class SharedAxisWriteRefusalTest {

    companion object {
        private val XDF_2019 = ReplayFixtures.file("example/me7/xdf/8D0907551M-20190711.xdf")
        private val BIN_STOCK = ReplayFixtures.file("example/me7/bin/8D0907551M-0002.bin")

        private const val LOAD_AXIS_ADDR = 0x162E8
        private const val RPM_AXIS_ADDR = 0x12B04
        private const val KFMIOP_Z = 0x16186
        private const val KFZWOP_Z = 0x1140E
        private const val KFZWOP2_Z = 0x114BE
        private const val KFMDS_Z = 0x1E302
        private const val LOAD_SCALE = 0.023438
        private const val Z_SCALE = 0.75

        // Hand-derived target: max boost 2500 mbar abs, ambient 1030 -> rlsol load 243.22983066828698 %
        // (ME7 Funktionsrahmen me7-raw.txt l.54322, l.130334-130343, no external EGR:
        // rl = (ps * vpsspls * fpbrkds - pirg) * fupsrl = (2500 * 1.016 * 1.016 - 71.1747) * 0.096925).
        // The PLSOL FR fix re-derived this from 226.19935864270857 %, which had omitted the pirg term and
        // used the external EGR offset psagr = 250 (it still passed because the axis was a literal, not
        // computed). The new load axis is the RescaleAxis proportional stretch keeping the first breakpoint:
        //   new[i] = a0 + (stock[i] − a0)/(stock[10] − a0) × (243.22983066828698 − a0)
        val NEW_LOAD_AXIS = arrayOf(
            9.750208, 20.362918121285773, 31.940420071779343, 61.848966777221065,
            77.28563604454583, 92.7223053118706, 122.63085201731232, 152.53939872275407,
            183.4127372574036, 213.32128396284526, 243.22983066828698
        )
        // new[i] / 0.023438 truncated (writer encode rule: 868.80, 1362.76, 2638.83, 3297.45, 3956.07,
        // 5232.14, 6508.21, 7825.44, 9101.51, 10377.58)
        val NEW_LOAD_AXIS_RAW = intArrayOf(416, 868, 1362, 2638, 3297, 3956, 5232, 6508, 7825, 9101, 10377)
    }

    private lateinit var state: GlobalTestStateSnapshot
    private lateinit var merged: List<TableDefinition>
    private lateinit var kfmiop: Pair<TableDefinition, Map3d>
    private lateinit var tmpBin: File
    private lateinit var stock: ByteArray

    @BeforeTest
    fun setUp() {
        state = GlobalTestStateSnapshot.capture()
        ReplayFixtures.require(XDF_2019)
        ReplayFixtures.require(BIN_STOCK)
        val (_, defs) = XdfParser.parseToList(FileInputStream(XDF_2019))
        merged = BinParser.mergeDefinitions(defs, emptyList())
        val kfmiopDef = merged.first { it.tableName == "KFMIOP" }
        kfmiop = kfmiopDef to BinParser.parseToList(FileInputStream(BIN_STOCK), listOf(kfmiopDef)).single().second
        tmpBin = File.createTempFile("mxt-sharedaxis", ".bin")
        BIN_STOCK.copyTo(tmpBin, overwrite = true)
        stock = BIN_STOCK.readBytes()
        // #133's detection takes its known definitions from the production map
        // list (exactly as the app runs); unit tests install it directly.
        installKnownDefinitions(merged)
    }

    private fun installKnownDefinitions(defs: List<TableDefinition>) {
        BinParser.setMapListForTesting(defs.map { it to Map3d(emptyArray(), emptyArray(), emptyArray()) })
    }

    @AfterTest
    fun tearDown() {
        tmpBin.delete()
        state.restore()
    }

    private fun stockU16Axis(addr: Int, count: Int): DoubleArray =
        DoubleArray(count) { i ->
            val lo = stock[addr + 2 * i].toInt() and 0xFF
            val hi = stock[addr + 2 * i + 1].toInt() and 0xFF
            ((hi shl 8) or lo) * LOAD_SCALE
        }

    private fun stockZRaw(addr: Int, rows: Int, cols: Int): Array<IntArray> =
        Array(rows) { r -> IntArray(cols) { c -> stock[addr + r * cols + c].toInt() and 0xFF } }

    // Changed for #136 (Admiral ruling, edge hold): a sibling resampled by
    // SharedAxisBatch.build interpolates inside the old range and holds its edge
    // values past it (new breakpoints 198.47 and 226.20 % lie past the old 191.25 %,
    // so columns 9 and 10 take stock column 10), with no ignition floor.
    private fun expectedResampled(zAddr: Int): Array<IntArray> =
        SharedAxisResampleOracle.expectedResampledBytes(
            stockU16Axis(LOAD_AXIS_ADDR, 11),
            stockZRaw(zAddr, 16, 11),
            NEW_LOAD_AXIS.toDoubleArray(),
            Z_SCALE,
            floor = Double.NEGATIVE_INFINITY,
            holdEdges = true
        )

    private fun writtenZ(bytes: ByteArray, addr: Int): Array<IntArray> =
        Array(16) { r -> IntArray(11) { c -> bytes[addr + r * 11 + c].toInt() and 0xFF } }

    private fun kfmiopPrimary(): Pair<TableDefinition, Map3d> {
        val (def, map) = kfmiop
        return def to Map3d(NEW_LOAD_AXIS, map.yAxis, map.zAxis)
    }

    @Test
    fun `changing the shared load axis without the siblings refuses and names them`() {
        val error = assertFailsWith<SharedAxisWriteRefusedException> {
            BinWriter.writeBatch(tmpBin, listOf(kfmiopPrimary()))
        }
        // #184: the bundled XDF now defines KFMDS (DAMOS 0x1E302) on KFMIOP's axes, so it is a sharer too.
        assertEquals(setOf("KFMDS", "KFZWOP", "KFZWOP2"), error.missing.map { it.tableName }.toSet())
        // The refusal lists exactly the contracted detection's load-axis sharers.
        val kfmiopDef = kfmiop.first
        val loadAxis = kfmiopDef.xAxis!!
        assertEquals(
            BinWriter.sharedAxisSiblings(kfmiopDef, merged)
                .filter { d -> listOfNotNull(d.xAxis, d.yAxis).any { it.address == loadAxis.address } }
                .map { it.tableName to it.zAxis.address }.toSet(),
            error.missing.map { it.tableName to it.zAxis.address }.toSet()
        )
        // The message names the missing tables and says the changed axis is shared.
        // Changed for #133 (bug #15), which owns the detection and its wording
        // ("its x-axis at 0x162e8 is shared by 2 other map(s); the batch is missing: ...").
        val message = error.message.orEmpty()
        for (d in error.missing) assertTrue(d.tableName in message, "message must name ${d.tableName}: $message")
        assertTrue("is shared by" in message && "the batch is missing" in message, message)
        assertContentEquals(stock, tmpBin.readBytes(), "refused write must leave the BIN byte-identical")
    }

    @Test
    fun `the full SharedAxisBatch passes and holds the hand-derived resampled bytes`() {
        val primary = kfmiopPrimary()
        val missing = assertFailsWith<SharedAxisWriteRefusedException> {
            BinWriter.writeBatch(tmpBin, listOf(primary))
        }.missing
        val siblings = BinParser.parseToList(FileInputStream(tmpBin), missing)
        BinWriter.writeBatch(tmpBin, SharedAxisBatch.build(primary, siblings))
        val after = tmpBin.readBytes()

        // The shared axis itself holds the hand-derived encoding.
        for (i in 0 until 11) {
            val lo = after[LOAD_AXIS_ADDR + 2 * i].toInt() and 0xFF
            val hi = after[LOAD_AXIS_ADDR + 2 * i + 1].toInt() and 0xFF
            assertEquals(NEW_LOAD_AXIS_RAW[i], (hi shl 8) or lo, "axis[$i]")
        }
        // KFZWOP and KFZWOP2 hold their stock values resampled onto the new breakpoints.
        val expectedKfzwop = expectedResampled(KFZWOP_Z)
        val expectedKfzwop2 = expectedResampled(KFZWOP2_Z)
        for (r in 0 until 16) {
            assertContentEquals(expectedKfzwop[r], writtenZ(after, KFZWOP_Z)[r], "KFZWOP z row $r")
            assertContentEquals(expectedKfzwop2[r], writtenZ(after, KFZWOP2_Z)[r], "KFZWOP2 z row $r")
        }
        // #184: KFMDS (16 x 11 u16, DAMOS 0x1E302) is on the same axes: its last two columns lie past the old end
        // (191.25 %), so they hold the old edge column; column 0 is the kept first breakpoint.
        fun kfmdsWord(image: ByteArray, r: Int, c: Int): Int {
            val at = KFMDS_Z + 2 * (r * 11 + c)
            return (image[at].toInt() and 0xFF) or ((image[at + 1].toInt() and 0xFF) shl 8)
        }
        for (r in 0 until 16) {
            assertEquals(kfmdsWord(stock, r, 0), kfmdsWord(after, r, 0), "KFMDS row $r column 0 keeps its first breakpoint's value")
            assertEquals(kfmdsWord(stock, r, 10), kfmdsWord(after, r, 10), "KFMDS row $r column 10 holds the old edge value")
            assertEquals(kfmdsWord(stock, r, 10), kfmdsWord(after, r, 9), "KFMDS row $r column 9 holds the old edge value")
        }
        assertTrue((0 until 16).any { kfmdsWord(stock, it, 5) != kfmdsWord(after, it, 5) }, "KFMDS was resampled in the middle")
        // Nothing outside {shared load axis, KFMIOP z, KFZWOP z, KFZWOP2 z, KFMDS z} changed.
        val allowed = listOf(
            LOAD_AXIS_ADDR until LOAD_AXIS_ADDR + 22,
            KFMIOP_Z until KFMIOP_Z + 352,
            KFZWOP_Z until KFZWOP_Z + 176,
            KFZWOP2_Z until KFZWOP2_Z + 176,
            KFMDS_Z until KFMDS_Z + 352
        )
        val illegal = stock.indices.filter { i -> stock[i] != after[i] && allowed.none { i in it } }
        assertTrue(illegal.isEmpty(), "unexpected bytes changed: " +
            illegal.take(8).joinToString { "0x${it.toString(16)}" })
        assertContentEquals(
            stock.copyOfRange(RPM_AXIS_ADDR, RPM_AXIS_ADDR + 32),
            after.copyOfRange(RPM_AXIS_ADDR, RPM_AXIS_ADDR + 32),
            "shared rpm axis must be unchanged"
        )
    }

    /**
     * Changed for #136 (Admiral ruling, edge hold): build no longer extrapolates, so
     * stretching the last load breakpoint (191.25 -> 300 %) holds KFZWOP's old edge
     * values (row 0: 2.25, see the edge-hold test) instead of extrapolating row 0 to
     * -1.2578581. A sibling's parsed values are encodable and the resample stays
     * between them, so a parsed BIN can no longer reach the saturation; it remains
     * for a sibling handed to build with a value its z storage cannot encode. Here
     * KFZWOP's current z[0][10] is -200 (#192: the bundled XDF now has KFZWOP as DAMOS
     * has it, signed 8-bit 0.75 * X, which encodes -96 .. 95.25): held at 300 % it
     * saturates at -96; row 15 holds its stock 23.25 (raw 31).
     */
    @Test
    fun `SharedAxisBatch build saturates a sibling at its encodable z range`() {
        val (def, map) = kfmiop
        val stockAxis = stockU16Axis(LOAD_AXIS_ADDR, 11)
        val newAxis = stockAxis.copyOf().also { it[10] = 300.0 }
        val primary = def to Map3d(newAxis.toTypedArray(), map.yAxis, map.zAxis)
        val missing = assertFailsWith<SharedAxisWriteRefusedException> {
            BinWriter.writeBatch(tmpBin, listOf(primary))
        }.missing
        val siblings = BinParser.parseToList(FileInputStream(tmpBin), missing).map { (d, m) ->
            if (d.zAxis.address != KFZWOP_Z) d to m
            else d to Map3d(m.xAxis, m.yAxis, Array(m.zAxis.size) { r ->
                Array(m.zAxis[r].size) { c -> if (r == 0 && c == 10) -200.0 else m.zAxis[r][c] }
            })
        }
        val range = BinWriter.encodableRange(siblings.single { it.first.zAxis.address == KFZWOP_Z }.first.zAxis)!!
        assertEquals(-96.0, range.start, 1e-12, "precondition: KFZWOP z encodes from -96 (signed 8 bit, #192)")

        val batch = SharedAxisBatch.build(primary, siblings)
        val kfzwop = batch.single { it.first.zAxis.address == KFZWOP_Z }.second
        assertEquals(-96.0, kfzwop.zAxis[0][10], "row 0 holds -200 past the old end and saturates at the encodable minimum")
        assertEquals(23.25, kfzwop.zAxis[15][10], 1e-9, "row 15 holds its old edge value")

        // And the saturated batch is writable as one atomic commit.
        BinWriter.writeBatch(tmpBin, batch)
        val after = tmpBin.readBytes()
        assertEquals(0x80, after[KFZWOP_Z + 10].toInt() and 0xFF, "KFZWOP z[0][10] byte (-96 / 0.75 = -128)")
        assertEquals(31, after[KFZWOP_Z + 15 * 11 + 10].toInt() and 0xFF, "KFZWOP z[15][10] byte (23.25 / 0.75)")
    }

    /**
     * Admiral ruling (#136, edge hold): a sibling cell past the old axis end holds the
     * old edge value; build never extrapolates (#20's validated default: Bosch never
     * extrapolates a map along an axis).
     *
     * Only the last shared load breakpoint moves outward: 191.25 % (raw 8160 at 0x162FC,
     * x 0.023438 = 191.254080) -> 300 %. Breakpoints 0..9 are the old ones, so every
     * KFZWOP/KFZWOP2 cell there is copied, and column 10 (300 %, past the old end) holds
     * each row's old column 10. Stock KFZWOP row 0 (`xxd -s 0x1140e -l 11`:
     * 22 22 1a 15 13 11 0d 09 07 04 03, x 0.75) ends 3.0, 2.25, so z[0][10] = 2.25;
     * row 15 (`xxd -s 0x114b3 -l 11`: ... 21 1f) ends 24.75, 23.25, so z[15][10] = 23.25.
     * Both are encodable (0 .. 191.25), so both z storages stay byte-identical to stock.
     * 0699b7d extrapolated instead: row 0 -> -1.2578581, saturated to 0; row 15 -> 16.2342839.
     */
    @Test
    fun `SharedAxisBatch build holds a sibling's old edge value past the old axis end`() {
        val (def, map) = kfmiop
        val newAxis = stockU16Axis(LOAD_AXIS_ADDR, 11).also { it[10] = 300.0 }
        val primary = def to Map3d(newAxis.toTypedArray(), map.yAxis, map.zAxis)
        val missing = assertFailsWith<SharedAxisWriteRefusedException> {
            BinWriter.writeBatch(tmpBin, listOf(primary))
        }.missing
        val siblings = BinParser.parseToList(FileInputStream(tmpBin), missing)

        val batch = SharedAxisBatch.build(primary, siblings)
        val kfzwop = batch.single { it.first.zAxis.address == KFZWOP_Z }.second
        assertEquals(2.25, kfzwop.zAxis[0][10], 1e-9, "KFZWOP z[0][10] holds the old edge value 2.25")
        assertEquals(23.25, kfzwop.zAxis[15][10], 1e-9, "KFZWOP z[15][10] holds the old edge value 23.25")

        BinWriter.writeBatch(tmpBin, batch)
        val after = tmpBin.readBytes()
        assertEquals(3, after[KFZWOP_Z + 10].toInt() and 0xFF, "KFZWOP z[0][10] byte (2.25 / 0.75)")
        assertEquals(31, after[KFZWOP_Z + 15 * 11 + 10].toInt() and 0xFF, "KFZWOP z[15][10] byte (23.25 / 0.75)")
        for (z in listOf(KFZWOP_Z, KFZWOP2_Z)) {
            assertContentEquals(
                stock.copyOfRange(z, z + 176), after.copyOfRange(z, z + 176),
                "z@0x${z.toString(16)}: only the last breakpoint moved outward, so every cell keeps its stock byte"
            )
        }
        // 300 / 0.023438 = 12799.73, between two steps: the writer keeps the count below.
        assertEquals(12799, (after[LOAD_AXIS_ADDR + 20].toInt() and 0xFF) or ((after[LOAD_AXIS_ADDR + 21].toInt() and 0xFF) shl 8))
    }

    /**
     * Admiral ruling (#136, no ignition floor in build): 551M KFZW's rpm axis (16 x u8 at
     * 0x100C2, 40 * X; stock `0b 12 19 1f 26 2c 32 3f 4b 58 64 71 7d 8a 96 a3` = 440 ...
     * 6000, 6520) is KFZWMS's and KFZW2's y axis too (XDF: KFZWMS z 0x11BB0, KFZW2 z
     * 0x11D32, both 16 x 12 signed 8-bit, 0.75 * X). Only rpm[15] moves, 6520 -> 9000
     * (raw 225 = 0xE1 at 0x100D1), outward: rows 0..14 sit on their old breakpoints and
     * row 15 (9000, past the old end) holds the old row 15, so both z storages stay
     * byte-identical to stock. KFZWMS stores -95.25 (0x81) in columns 0..2 of every row
     * (`xxd -s 0x11bb0 -l 192 -c 12`); Kfzw.generateKfzw's -13.5 grad KW minimum is the
     * KFZWOP calculator's rule, not a property of every map on the axis.
     */
    @Test
    fun `SharedAxisBatch build keeps KFZWMS and KFZW2 bytes when only the last KFZW rpm breakpoint moves outward`() {
        val kfzwDef = merged.first { it.tableName == "KFZW" && it.xAxis?.address == 0x100FF }
        assertEquals(0x100C2, kfzwDef.yAxis?.address, "KFZW rpm axis storage")
        val kfzw = BinParser.parseToList(FileInputStream(BIN_STOCK), listOf(kfzwDef)).single().second
        assertEquals(6520.0, kfzw.yAxis[15], 1e-9, "stock rpm[15] = 0xA3 * 40")
        val newRpm = kfzw.yAxis.copyOf().also { it[15] = 9000.0 }
        val primary = kfzwDef to Map3d(kfzw.xAxis, newRpm, kfzw.zAxis)
        val missing = assertFailsWith<SharedAxisWriteRefusedException> {
            BinWriter.writeBatch(tmpBin, listOf(primary))
        }.missing
        val siblings = BinParser.parseToList(FileInputStream(tmpBin), missing)
        val kfzwmsZ = 0x11BB0
        val kfzw2Z = 0x11D32
        assertTrue(
            siblings.any { it.first.tableName == "KFZWMS" && it.first.zAxis.address == kfzwmsZ } &&
                siblings.any { it.first.tableName == "KFZW2" && it.first.zAxis.address == kfzw2Z },
            "KFZWMS and KFZW2 must be in the batch: ${siblings.map { it.first.tableName }}"
        )

        BinWriter.writeBatch(tmpBin, SharedAxisBatch.build(primary, siblings))
        val after = tmpBin.readBytes()
        assertEquals(0xE1, after[0x100D1].toInt() and 0xFF, "rpm[15] = 9000 / 40 = 225")
        for ((title, z) in listOf("KFZWMS" to kfzwmsZ, "KFZW2" to kfzw2Z)) {
            val changed = (0 until 192).filter { stock[z + it] != after[z + it] }
            assertTrue(
                changed.isEmpty(),
                "$title z@0x${z.toString(16)} must keep its stock bytes; ${changed.size} differ, first " +
                    changed.take(3).joinToString { i ->
                        "[${i / 12}][${i % 12}] ${stock[z + i] * 0.75} -> ${after[z + i] * 0.75}"
                    }
            )
        }
    }

    @Test
    fun `identity KFMIOP write is not refused and expands nothing`() {
        val (def, map) = kfmiop
        BinWriter.writeBatch(tmpBin, listOf(def to map))
        val after = tmpBin.readBytes()
        assertContentEquals(
            stock.copyOfRange(KFZWOP_Z, KFZWOP2_Z + 176),
            after.copyOfRange(KFZWOP_Z, KFZWOP2_Z + 176),
            "identity write must not touch siblings"
        )
        assertContentEquals(
            stock.copyOfRange(LOAD_AXIS_ADDR, LOAD_AXIS_ADDR + 22),
            after.copyOfRange(LOAD_AXIS_ADDR, LOAD_AXIS_ADDR + 22),
            "identity write must leave the shared axis unchanged"
        )
    }

    @Test
    fun `SharedAxisBatch build fails closed on mismatched overlap geometry`() {
        val misaligned = TableDefinition(
            "MISALIGNED", "mis-authored overlap",
            AxisDefinition(
                id = "x", type = 0, address = LOAD_AXIS_ADDR + 2, indexCount = 10, sizeBits = 16,
                rowCount = 1, columnCount = 10, unit = "%", equation = "0.023438 * X", varId = "X",
                axisValues = emptyList()
            ),
            null,
            AxisDefinition(
                id = "z", type = 0, address = 0x20000, indexCount = 10, sizeBits = 8,
                rowCount = 1, columnCount = 10, unit = "-", equation = "X", varId = "X",
                axisValues = emptyList()
            )
        )
        val current = BinParser.parseToList(ByteArrayInputStream(stock), listOf(misaligned)).single().second
        val error = assertFailsWith<SharedAxisWriteRefusedException> {
            SharedAxisBatch.build(kfmiopPrimary(), listOf(misaligned to current))
        }
        assertEquals(listOf("MISALIGNED"), error.missing.map { it.tableName })
        assertTrue("mismatched geometry" in error.message.orEmpty(), error.message)
    }

    @Test
    @RequiresPrivateTestData
    fun `MED17 404E - KFZWOP axis change needs the full consumer-map family batch`() {
        val xdf = PrivateTestData.file("example/med17/404E/404E_normal.xdf")
        val bin = PrivateTestData.file("example/med17/404E/MED17_1_62_STOCK.bin")
        val (_, defs) = XdfParser.parseToList(FileInputStream(xdf))
        installKnownDefinitions(defs)
        // 404E 'Opt model ref ignition' (the MED17 profile's KFZWOP): its load axis
        // 0x35260 is stored once for the whole consumer-map family.
        val def = defs.first { it.tableName == "Opt model ref ignition" }
        assertEquals(0x35260, def.xAxis?.address)
        val med17Tmp = File.createTempFile("mxt-med17-kfzwop", ".bin")
        try {
            bin.copyTo(med17Tmp, overwrite = true)
            val cur = BinParser.parseToList(FileInputStream(bin), listOf(def)).single().second
            val newX = cur.xAxis.copyOf().also { it[it.size - 1] = it[it.size - 1] + 15.0 }
            val primary = def to Map3d(newX, cur.yAxis, cur.zAxis)

            val error = assertFailsWith<SharedAxisWriteRefusedException> {
                BinWriter.writeBatch(med17Tmp, listOf(primary))
            }
            // Admiral: assert what the contracted detection returns, never a hand count —
            // the definitions whose breakpoint storage is this (changed) load axis.
            val axis = def.xAxis!!
            val expectedFamily = BinWriter.sharedAxisSiblings(def, defs)
                .filter { d -> listOfNotNull(d.xAxis, d.yAxis).any { it.address == axis.address } }
                .filter { it.zAxis.address != def.zAxis.address }
                .distinctBy { it.zAxis.address }
                .map { it.tableName to it.zAxis.address }
                .toSet()
            assertTrue(expectedFamily.isNotEmpty(), "the 404E KFZWOP family must be non-trivial")
            assertEquals(
                expectedFamily,
                error.missing.map { it.tableName to it.zAxis.address }.toSet(),
                "the refusal must list exactly sharedAxisSiblings' sharers of 0x${axis.address.toString(16)}"
            )
            assertContentEquals(bin.readBytes(), med17Tmp.readBytes(), "refused write leaves BIN untouched")

            val siblings = BinParser.parseToList(FileInputStream(med17Tmp), error.missing)
            BinWriter.writeBatch(med17Tmp, SharedAxisBatch.build(primary, siblings))
            // Only the shared axis and the 18 family z regions may change.
            val before = bin.readBytes()
            val after = med17Tmp.readBytes()
            val stride = def.xAxis!!.sizeBits / 8
            val allowed = buildList {
                add(def.xAxis!!.address until def.xAxis!!.address + def.xAxis!!.indexCount * stride)
                for (d in listOf(def) + error.missing) {
                    val cells = maxOf(d.zAxis.rowCount, 1) * maxOf(d.zAxis.columnCount, 1)
                    add(d.zAxis.address until d.zAxis.address + cells * d.zAxis.sizeBits / 8)
                }
            }
            val illegal = before.indices.filter { i -> before[i] != after[i] && allowed.none { i in it } }
            assertTrue(illegal.isEmpty(), "unexpected bytes changed: " +
                illegal.take(8).joinToString { "0x${it.toString(16)}" })
        } finally {
            med17Tmp.delete()
        }
    }

    @Test
    @RequiresPrivateTestData
    fun `MED17 404E - the case-duplicate closed-charge-flap maps are ordinary siblings in the KFZW batch`() {
        // Master's name-only mergeDefinitions dropped one map of each same-title pair
        // ('Ignition closed charge flap/exh cam control' and its '…/special valve
        // lift' sibling), making them hidden sharers of KFZW's load axis 0x598D6.
        // The (name, description, unit) dedupe keeps both, so the refusal lists them
        // and SharedAxisBatch.build resamples them like any other sibling.
        val xdf = PrivateTestData.file("example/med17/404E/404E_normal.xdf")
        val bin = PrivateTestData.file("example/med17/404E/MED17_1_62_STOCK.bin")
        val (_, defs) = XdfParser.parseToList(FileInputStream(xdf))
        val merged = BinParser.mergeDefinitions(defs, emptyList())
        installKnownDefinitions(merged)
        val kfzw = merged.first { it.tableName == "Ignition GDI ex cam control/std valve lift (MAIN) Gasoline 0" }
        assertEquals(0x598d6, kfzw.xAxis?.address)
        val med17Tmp = File.createTempFile("mxt-med17-kfzw-dups", ".bin")
        try {
            bin.copyTo(med17Tmp, overwrite = true)
            val cur = BinParser.parseToList(FileInputStream(bin), listOf(kfzw)).single().second
            val newX = cur.xAxis.copyOf().also { it[it.size - 1] = it[it.size - 1] + 15.0 }
            val primary = kfzw to Map3d(newX, cur.yAxis, cur.zAxis)
            val missing = assertFailsWith<SharedAxisWriteRefusedException> {
                BinWriter.writeBatch(med17Tmp, listOf(primary))
            }.missing
            // Both maps of each duplicated title are listed (z addresses from the XDF).
            val dupZ = listOf(0x54a77, 0x590ee, 0x54937, 0x5922e)
            for (z in dupZ) {
                assertTrue(
                    missing.any { it.zAxis.address == z },
                    "duplicate-title sibling z@0x${z.toString(16)} must be in the refusal: " +
                        missing.filter { it.tableName.startsWith("Ignition closed charge flap") }
                            .map { "${it.tableName}|z=0x${it.zAxis.address.toString(16)}" }
                )
            }
            // Each duplicated title is listed with every z storage the contracted
            // detection finds for it (no hand counts).
            val detected = BinWriter.sharedAxisSiblings(kfzw, merged)
            for (title in listOf(
                "Ignition closed charge flap/exh cam control",
                "Ignition closed charge flap/exh cam control/special valve lift"
            )) {
                assertEquals(
                    detected.filter { it.tableName == title }.map { it.zAxis.address }.toSet(),
                    missing.filter { it.tableName == title }.map { it.zAxis.address }.toSet(),
                    "'$title' variants in the refusal"
                )
            }
            // And both appear in the resampled batch SharedAxisBatch.build produces.
            val siblings = BinParser.parseToList(FileInputStream(med17Tmp), missing)
            val batch = SharedAxisBatch.build(primary, siblings)
            for (z in dupZ) {
                assertTrue(batch.any { it.first.zAxis.address == z }, "batch must include z@0x${z.toString(16)}")
            }
        } finally {
            med17Tmp.delete()
        }
    }

    @Test
    @RequiresPrivateTestData
    fun `MED17 404E - unshared-axis change is not refused`() {
        val xdf = PrivateTestData.file("example/med17/404E/404E_normal.xdf")
        val bin = PrivateTestData.file("example/med17/404E/MED17_1_62_STOCK.bin")
        val (_, defs) = XdfParser.parseToList(FileInputStream(xdf))
        installKnownDefinitions(defs)
        val def = defs.first { it.tableName == "ATL surge limit" && it.xAxis?.address == 0x2b1c2 }
        val cur = BinParser.parseToList(FileInputStream(bin), listOf(def)).single().second
        val med17Tmp = File.createTempFile("mxt-med17-unshared", ".bin")
        try {
            bin.copyTo(med17Tmp, overwrite = true)
            val newX = cur.xAxis.copyOf().also { it[it.size - 1] = it[it.size - 1] + 1.0 }
            BinWriter.writeBatch(med17Tmp, listOf(def to Map3d(newX, cur.yAxis, cur.zAxis)))
            val before = bin.readBytes()
            val after = med17Tmp.readBytes()
            val stride = def.xAxis!!.sizeBits / 8
            val cells = maxOf(def.zAxis.rowCount, 1) * maxOf(def.zAxis.columnCount, 1)
            val allowed = listOf(
                def.xAxis!!.address until def.xAxis!!.address + def.xAxis!!.indexCount * stride,
                def.zAxis.address until def.zAxis.address + cells * def.zAxis.sizeBits / 8
            )
            val illegal = before.indices.filter { i -> before[i] != after[i] && allowed.none { i in it } }
            assertTrue(illegal.isEmpty())
        } finally {
            med17Tmp.delete()
        }
    }

    /**
     * 551M 2019 XDF defines KFZW2 twice: an 8-bit-load variant (x 0x100FF, 12 x 8-bit)
     * and a 16-bit-load variant (x 0x10032, 12 x 16-bit); both keep their z at
     * 0x11D32 (8D0907551M-20190711.xdf). On the 16-bit KFZW BIN, a change to the
     * 16-bit KFZW's load axis 0x10032 must resample the KFZW2 that reads 0x10032.
     * First-by-name resolution handed SharedAxisBatch.build the 8-bit KFZW2,
     * which build skips (it reads no written axis), so KFZW2 was never resampled.
     */
    @Test
    fun `551M 16-bit KFZW load-axis change resamples the 16-bit KFZW2, not the 8-bit one`() {
        val bin16 = ReplayFixtures.file("example/me7/bin/8D0907551M-0002 (16Bit KFZW).bin")
        ReplayFixtures.require(bin16)
        val parsed = BinParser.parseToList(FileInputStream(bin16), merged)
        BinParser.setMapListForTesting(parsed)
        val (kfzwDef, cur) = parsed.first { it.first.tableName == "KFZW" && it.first.xAxis?.address == 0x10032 }
        assertEquals(16, kfzwDef.xAxis!!.sizeBits)
        assertEquals(
            setOf(0x100FF, 0x10032),
            parsed.filter { it.first.tableName == "KFZW2" }.mapNotNull { it.first.xAxis?.address }.toSet(),
            "premise: both KFZW2 variants are parsed"
        )
        // Changed for #136 (Admiral ruling, edge hold): moving the last breakpoint
        // outward would leave KFZW2's bytes as they are (each row holds its edge), so
        // the last breakpoint moves inward to the midpoint of the last two, where every
        // KFZW2 row's last cell must be the mean of its old last two cells.
        val newX = cur.xAxis.copyOf().also { it[it.lastIndex] = (it[it.lastIndex - 1] + it.last()) / 2 }
        val primary = kfzwDef to Map3d(newX, cur.yAxis, cur.zAxis)

        val impacts = data.parser.xdf.SharedAxisQuery.affectedTables(merged, kfzwDef, primary.second, cur)
        assertTrue(impacts.any { "KFZW2" in it.affectedTables }, "KFZW2 shares 0x10032: $impacts")
        val siblings = ui.components.sharedAxisSiblingPairs(impacts, parsed)
        assertEquals(
            listOf(0x10032),
            siblings.filter { it.first.tableName == "KFZW2" }.map { it.first.xAxis?.address },
            "the KFZW2 resolved for a 0x10032 change must be the one that reads 0x10032"
        )
        assertEquals(
            listOf(0x10032),
            BinWriter.sharedAxisSiblings(kfzwDef, merged).filter { it.tableName == "KFZW2" }.map { it.xAxis?.address },
            "sharedAxisSiblings must return the KFZW2 that reads 0x10032"
        )

        // build resamples the 16-bit KFZW2 (it reads the written axis) instead of
        // skipping the 8-bit one and leaving KFZW2 out of the batch. (Writing it is
        // not under test here. 'Axis: Load (KFZW, 16bit) (HEX)' views 0x10030..0x1004A;
        // #133's partial-overlap rule refused the batch for that until the fix "Allow
        // writing an axis whose raw hex view covers the same bytes".)
        val batch = SharedAxisBatch.build(primary, siblings)
        val kfzw2 = batch.filter { it.first.tableName == "KFZW2" }
        assertEquals(listOf(0x10032), kfzw2.map { it.first.xAxis?.address }, "KFZW2 in the built batch")
        assertTrue(kfzw2.single().second.xAxis.contentEquals(newX), "KFZW2 on the new breakpoints")
        val stockKfzw2 = parsed.first { it.first.tableName == "KFZW2" && it.first.xAxis?.address == 0x10032 }.second
        assertTrue(
            kfzw2.single().second.zAxis.indices.any { r -> !kfzw2.single().second.zAxis[r].contentEquals(stockKfzw2.zAxis[r]) },
            "the 16-bit KFZW2's z must be resampled onto the moved breakpoint"
        )
        val last = newX.lastIndex
        for (r in stockKfzw2.zAxis.indices) {
            val old = stockKfzw2.zAxis[r]
            val now = kfzw2.single().second.zAxis[r]
            for (c in 0 until last) assertEquals(old[c], now[c], 1e-9, "KFZW2 z[$r][$c] sits on an old breakpoint")
            assertEquals((old[last - 1] + old[last]) / 2, now[last], 1e-9, "KFZW2 z[$r][$last] at the midpoint")
        }
    }
}

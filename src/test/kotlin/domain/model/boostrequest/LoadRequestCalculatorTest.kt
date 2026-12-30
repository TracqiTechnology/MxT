package domain.model.boostrequest

import data.writer.BinWriter
import data.model.EcuPlatform
import domain.math.map.Map3d
import support.PrivateTestData
import java.io.File
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The ME7 and MED9 request on the repository's own files. Expected loads are worked by hand from the
 * Funktionsrahmen relation (me7-raw.txt l.54322, l.130334-130343) and the definition's scaling.
 */
class LoadRequestCalculatorTest {

    private val xdf = File("example/me7/xdf/8D0907551M-20190711.xdf")
    private val bin = File("example/me7/bin/8D0907551M-0002.bin")
    private val tables = readTables(xdf, bin)
    private val file = LoadRequestFile.resolve(EcuPlatform.ME7, tables, emptyMap(), false)

    private val conditions = RequestConditions(baroMbar = 1013.0, intakeC = 20.0, kfurl = 0.1, useTableKfurl = true)

    private fun propose(edits: LoadRequestEdits, using: LoadRequestFile = file) =
        LoadRequestCalculator.propose(using, edits, conditions, writerStorage)

    private fun boost(rpm: Double, mbar: Double) = LoadRequestEdits(ldrxn = mapOf(rpm to PrimaryEdit.Boost(mbar)))
    private fun load(vararg cells: Pair<Double, Double>) =
        LoadRequestEdits(ldrxn = cells.associate { it.first to PrimaryEdit.Load(it.second) })

    private fun ldrxn(proposal: LoadRequestProposal, rpm: Double): Double =
        proposal.ldrxn!!.let { it.values[it.curve.rpm.indexOf(rpm)] }

    private fun knock(proposal: LoadRequestProposal, rpm: Double): Double =
        proposal.knock!!.let { it.values[it.curve.rpm.indexOf(rpm)] }

    @Test
    fun `an untouched file proposes its own values and writes nothing`() {
        val proposal = propose(LoadRequestEdits())

        assertEquals(139.011, ldrxn(proposal, 3000.0), 0.001)
        assertEquals(99.002, knock(proposal, 3000.0), 0.001)
        assertTrue(proposal.writes.isEmpty())
        assertNull(proposal.refusal)
    }

    @Test
    fun `boost becomes LDRXN and the knock limit follows 15 percent below`() {
        // rl = (2000 * 1.016 - 35) * 0.0950042724609375 * 273/294.52 * 693.425/731.334 = 166.745
        val proposal = propose(boost(3000.0, 987.0))

        assertEquals(166.745, ldrxn(proposal, 3000.0), 0.02)
        // 15 % below what LDRXN will hold, raw 7114 x 0.023438 = 166.738 %: 141.727 %, stored as raw 6047.
        assertEquals(141.730, knock(proposal, 3000.0), 0.001)

        val written = File.createTempFile("mxt-boost-", ".bin").apply { deleteOnExit() }
        bin.copyTo(written, overwrite = true)
        BinWriter.writeBatch(written, proposal.writes)
        val bytes = written.readBytes()
        // Raw 7114 and 6047, least significant byte first, at the eighth cell of each curve.
        assertContentEquals(byteArrayOf(0xCA.toByte(), 0x1B), bytes.copyOfRange(0x1DD02, 0x1DD04))
        assertContentEquals(byteArrayOf(0x9F.toByte(), 0x17), bytes.copyOfRange(0x1DD44, 0x1DD46))
        val before = bin.readBytes()
        assertContentEquals(before.copyOfRange(0x1DCF4, 0x1DD02), bytes.copyOfRange(0x1DCF4, 0x1DD02))
        assertContentEquals(before.copyOfRange(0x1DD04, 0x1DD14), bytes.copyOfRange(0x1DD04, 0x1DD14))
    }

    @Test
    fun `the knock limit interpolates the proposed LDRXN onto its own engine speeds`() {
        // LDRXNZK has a column at 5400 rpm and LDRXN does not: 150 to 160 over 5000 to 5500 is 158 there.
        val proposal = propose(load(5000.0 to 150.0, 5500.0 to 160.0))

        assertEquals(134.3, knock(proposal, 5400.0), 0.03)
        // LDRXN is 137 at 3500 and 4000 rpm and untouched there.
        assertEquals(99.002, knock(proposal, 4000.0), 0.001)
    }

    /** The knock columns whose proposed value is not the file's, by engine speed. */
    private fun knockChanged(proposal: LoadRequestProposal): List<Double> =
        proposal.knock!!.let { curve -> curve.changed.sorted().map { curve.curve.rpm[it] } }

    private fun names(proposal: LoadRequestProposal): List<String> = proposal.writes.map { it.first.tableName }

    @Test
    fun `lowering only the top LDRXN cell lowers only the top knock cell`() {
        // 0.85 * 110 = 93.5, under the file's 99. At 6100 rpm LDRXN falls from 120.9 to 119.9, and 0.85 of that
        // is over 99, so the file's value stays.
        val proposal = propose(load(6700.0 to 110.0))

        assertEquals(listOf(6700.0), knockChanged(proposal))
        assertEquals(93.5, knock(proposal, 6700.0), 0.03)
        val written = File.createTempFile("mxt-knock-", ".bin").apply { deleteOnExit() }
        bin.copyTo(written, overwrite = true)
        BinWriter.writeBatch(written, proposal.writes)
        val knockDefinition = proposal.knock!!.curve.definition.zAxis
        // Sixteen two-byte cells; only the last one may differ.
        assertContentEquals(
            bin.readBytes().copyOfRange(knockDefinition.address, knockDefinition.address + 30),
            written.readBytes().copyOfRange(knockDefinition.address, knockDefinition.address + 30),
        )
    }

    @Test
    fun `lowering the load request never raises the knock limit`() {
        // 0.85 * 130 = 110.5, over the file's 99.
        val proposal = propose(load(3000.0 to 130.0))

        assertEquals(99.002, knock(proposal, 3000.0), 0.001)
        assertEquals(emptyList(), knockChanged(proposal))
        assertEquals(listOf("LDRXN_1_A"), names(proposal))
    }

    @Test
    fun `raising LDRXN at one engine speed moves only that knock cell`() {
        val proposal = propose(load(3000.0 to 150.0))

        assertEquals(listOf(3000.0), knockChanged(proposal))
        assertEquals(127.5, knock(proposal, 3000.0), 0.03)
        assertEquals(listOf("LDRXN_1_A", "LDRXNZK"), names(proposal))
    }

    @Test
    fun `LDRXN typed back to the file's value takes the knock proposal with it and leaves typed cells`() {
        val proposal = propose(load(3000.0 to 139.011).copy(knock = mapOf(4000.0 to 110.0)))

        assertEquals(listOf(4000.0), knockChanged(proposal))
        assertEquals(110.0, knock(proposal, 4000.0), 0.03)
        assertEquals(99.002, knock(proposal, 3000.0), 0.001)
        assertEquals(listOf("LDRXNZK"), names(proposal))
    }

    @Test
    fun `a typed knock limit stays put and a knock-only entry writes only LDRXNZK`() {
        // 99.01 % is between raw 4224 and 4225; the writer stores the lower one, the file's own 99.002.
        val both = propose(boost(3000.0, 987.0).copy(knock = mapOf(3000.0 to 99.01)))
        assertEquals(99.002, knock(both, 3000.0), 0.001)

        val only = propose(LoadRequestEdits(knock = mapOf(3000.0 to 120.0)))
        assertEquals(listOf("LDRXNZK"), only.writes.map { it.first.tableName })
        assertEquals(139.011, ldrxn(only, 3000.0), 0.001)
    }

    @Test
    fun `a load past the end of KFMIOP's load axis is refused with that number, never clamped`() {
        val refused = propose(load(3000.0 to 192.0))

        val reason = assertNotNull(refused.refusal)
        assertTrue("3000 rpm" in reason && "191.3" in reason, reason)
        assertEquals(192.0, ldrxn(refused, 3000.0), 0.03)
        assertNull(propose(load(3000.0 to 191.0)).refusal)
        // The same through boost: 1300 mbar is past 191 % here.
        assertNotNull(propose(boost(3000.0, 1300.0)).refusal)
    }

    private fun ceilingColumn(proposal: LoadRequestProposal, rpm: Double): List<Double> =
        proposal.ceiling!!.let { c -> c.ratios.map { it[c.table.rpm.indexOf(rpm)] } }

    @Test
    fun `KFLDHBN is lifted to the ratio a new request needs at sea level wherever it holds less`() {
        // At 4000 rpm and 20 degrees the stored ratio is 1.9684: 981 mbar of boost at 1013. 987 mbar asks for
        // (1013 + 987) / 1013 = 1.9743; at 1/64 the first ratio at or above it is 127 counts, 1.984375.
        val proposal = propose(boost(4000.0, 987.0))
        val file = ceilingColumn(propose(LoadRequestEdits()), 4000.0)
        val lifted = ceilingColumn(proposal, 4000.0)
        assertEquals(file.map { maxOf(it, 1.984375) }, lifted)
        assertTrue(file.any { it < 1.984375 }, "the stock column needs the lift: $file")
        assertEquals(emptyList(), proposal.cappedRpm)
        assertTrue("KFLDHBN" in proposal.writes.map { it.first.tableName })
        // At 3000 rpm the file holds 2.25, more than 987 mbar needs: nothing is lowered or written there.
        assertEquals(listOf("LDRXN_1_A", "LDRXNZK"), propose(boost(3000.0, 987.0)).writes.map { it.first.tableName })
    }

    @Test
    fun `the lift writes only the deficient cells of the engine speed it is for`() {
        val proposal = propose(boost(4000.0, 987.0))
        val written = File.createTempFile("mxt-ceiling-", ".bin").apply { deleteOnExit() }
        bin.copyTo(written, overwrite = true)
        val ceiling = proposal.writes.single { it.first.tableName == "KFLDHBN" }
        BinWriter.writeBatch(written, listOf(ceiling))
        val address = ceiling.first.zAxis.address
        val cells = ceiling.first.zAxis.rowCount * ceiling.first.zAxis.columnCount
        val before = bin.readBytes()
        val changed = (0 until cells).filter { before[address + it] != written.readBytes()[address + it] }
        assertTrue(changed.isNotEmpty())
        // 1.984375 x 64 = 127 counts.
        changed.forEach { assertEquals(127, written.readBytes()[address + it].toInt() and 0xFF) }
    }

    @Test
    fun `a lowered or unchanged request leaves KFLDHBN as the file has it`() {
        assertEquals(emptyList(), propose(load(3000.0 to 100.0)).ceiling!!.changed.toList())
        assertEquals(emptyList(), propose(LoadRequestEdits()).ceiling!!.changed.toList())
        // A typed entry reset to nothing is the file again.
        assertTrue(propose(LoadRequestEdits()).writes.isEmpty())
    }

    @Test
    fun `a KFLDHBN short of the file's own request is left alone at engine speeds where LDRXN is unchanged`() {
        // 1.25 is 80 counts at 1/64: 253 mbar of boost at 1013, far under what LDRXN's 137 % at 4000 rpm needs.
        val short = tables.map { (definition, map) ->
            if (definition.tableName != "KFLDHBN") return@map definition to map
            val across = map.xAxis.any { it == 4000.0 }
            definition to Map3d(map.xAxis, map.yAxis, Array(map.zAxis.size) { y ->
                Array(map.zAxis[y].size) { x -> if ((if (across) map.xAxis[x] else map.yAxis[y]) == 4000.0) 1.25 else map.zAxis[y][x] }
            })
        }
        val using = LoadRequestFile.resolve(EcuPlatform.ME7, short, emptyMap(), false)

        val untouched = propose(LoadRequestEdits(), using)
        assertEquals(setOf(1.25), ceilingColumn(untouched, 4000.0).toSet())
        assertEquals(emptyList(), untouched.writes)

        // LDRXN has its own point at 3500 rpm, so what KFLDHBN reads at 4000 rpm stays.
        val raised = propose(load(3000.0 to 150.0), using)
        assertEquals(setOf(1.25), ceilingColumn(raised, 4000.0).toSet())
        assertEquals(listOf("LDRXN_1_A", "LDRXNZK"), names(raised))
    }

    @Test
    fun `KFLDHBN names the engine speeds where a ratio set by hand holds the request back`() {
        val held = mapOf((0.0 to 4000.0) to 1.75, (20.25 to 4000.0) to 1.75)
        assertEquals(listOf(4000.0), propose(boost(4000.0, 987.0).copy(ceiling = held)).cappedRpm)
    }

    @Test
    fun `a request a fraction of a millibar above the ceiling is named`() {
        // A ratio of 2.0 at 950 mbar allows 1900 absolute: 950 mbar of boost.
        val ceiling = mapOf((0.0 to 3000.0) to 2.0, (20.25 to 3000.0) to 2.0)
        fun capped(mbar: Double) = LoadRequestCalculator.propose(
            file, boost(3000.0, mbar).copy(ceiling = ceiling), conditions.copy(baroMbar = 950.0), writerStorage
        ).cappedRpm

        assertEquals(false, 3000.0 in capped(950.0))
        assertEquals(true, 3000.0 in capped(950.4))
    }

    @Test
    fun `a ceiling entry writes only KFLDHBN and lifts the warning`() {
        val ceiling = mapOf((0.0 to 4000.0) to 2.0, (20.25 to 4000.0) to 2.0)
        val alone = propose(LoadRequestEdits(ceiling = ceiling))
        assertEquals(listOf("KFLDHBN"), alone.writes.map { it.first.tableName })

        val raised = propose(boost(4000.0, 987.0).copy(ceiling = ceiling))
        assertEquals(emptyList(), raised.cappedRpm)
    }

    @Test
    fun `a ratio the map cannot store is refused with what it stores`() {
        val proposal = propose(LoadRequestEdits(ceiling = mapOf((20.25 to 4000.0) to 4.5)))

        // Eight bits at 1/64: 255 is 3.98.
        val reason = assertNotNull(proposal.refusal)
        assertTrue("4000 rpm" in reason && "3.98" in reason, reason)
    }

    @Test
    fun `a KFLDHBN in bar over bar is still the ceiling`() {
        val barOverBar = tables.map { (definition, map) ->
            if (definition.tableName != "KFLDHBN") definition to map
            else definition.copy(zAxis = definition.zAxis.copy(unit = "bar/bar")) to map
        }

        val resolved = LoadRequestFile.resolve(EcuPlatform.ME7, barOverBar, emptyMap(), false)

        assertEquals("KFLDHBN", assertNotNull(resolved.ceiling.valueOrNull()).definition.tableName)
    }

    @Test
    fun `beside a 16-bit KFLDHBN the page writes the table the app reads and names the other`() {
        val both = readTables(PrivateTestData.file("example/me7/s4/8D0907551M-20190711-kfldhbn16.xdf"), bin)

        val ceiling = assertNotNull(LoadRequestFile.resolve(EcuPlatform.ME7, both, emptyMap(), false).ceiling.valueOrNull())

        assertEquals("KFLDHBN", ceiling.definition.tableName)
        assertEquals(listOf("KFLDHBN (16bit)"), ceiling.others)
    }

    @Test
    fun `without LDRXN the page has nothing to write`() {
        val bare = LoadRequestFile.resolve(
            EcuPlatform.ME7, tables.filterNot { it.first.tableName.startsWith("LDRXN") }, emptyMap(), false
        )

        assertEquals(Resolved.Absent, bare.ldrxn)
        assertTrue(propose(boost(3000.0, 987.0), bare).writes.isEmpty())
    }

    @Test
    fun `MED9 reads LDXRN and its KFLDHBN stored with engine speed across, and has no knock companion`() {
        val med9 = File("binaries/med9/1K0907115S_STOCK.bin")
        val resolved = LoadRequestFile.resolve(
            EcuPlatform.MED9, readTables(File("binaries/med9/1K0907115S.xdf"), med9), emptyMap(), false
        )
        assertEquals(Resolved.Absent, resolved.knock)
        val ceiling = assertNotNull(resolved.ceiling.valueOrNull())
        // Raw 160, 151, 141 ... at the coldest temperature, falling along engine speed.
        assertEquals(1520.0, ceiling.rpm.first(), 0.01)
        assertEquals(2.5, ceiling.ratios[0][0], 0.001)
        assertEquals(2.359, ceiling.ratios[0][1], 0.001)

        val proposal = propose(load(3000.0 to 150.0).copy(ceiling = mapOf((-20.25 to 2000.0) to 2.0)), resolved)
        val written = File.createTempFile("mxt-boost-med9-", ".bin").apply { deleteOnExit() }
        med9.copyTo(written, overwrite = true)
        BinWriter.writeBatch(written, proposal.writes)
        val bytes = written.readBytes()
        // 150 % is raw 6400, most significant byte first, in the eighth cell of LDXRN.
        assertContentEquals(byteArrayOf(0x19, 0x00), bytes.copyOfRange(0x1CF338, 0x1CF33A))
        // 2.0 is raw 128: coldest row, second engine speed.
        assertEquals(128.toByte(), bytes[0x1CF2C9])
    }
}

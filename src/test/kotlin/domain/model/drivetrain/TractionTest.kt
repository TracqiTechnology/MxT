package domain.model.drivetrain

import data.model.EcuPlatform
import data.parser.xdf.AxisDefinition
import data.parser.xdf.XdfParser
import domain.math.map.Map3d
import domain.model.me7settings.Me7Settings
import domain.model.me7settings.Me7SettingsFixture
import domain.port.BinWriteGateway
import ecu.api.EcuWorkflowDescriptor.CalibrationStepId
import ecu.registry.EcuModules
import java.io.File
import org.junit.jupiter.api.io.TempDir
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class TractionTest {

    @TempDir
    lateinit var temp: File

    private val page = EcuModules.forPlatform(EcuPlatform.ME7).workflow.settingsPages
        .first { it.step == CalibrationStepId.TRACTION }

    @Test
    fun `stock file reads ASR On, MSR On, left-foot braking Off, and isolated or combined edits preserve bit 1 and high bits`() {
        val before = Me7SettingsFixture.STOCK.readBytes()
        val gw = Me7SettingsFixture.gateway(Me7SettingsFixture.xdf2017)

        // 1. Stock untouched is a no-op.
        val bin0 = Me7SettingsFixture.copy(before)
        val snap0 = Me7Settings.read(Me7SettingsFixture.state(Me7SettingsFixture.xdf2017, bin0), page)
        val file0 = Traction.state(snap0, gw)
        assertEquals(0x02, file0.cwmsrcan)
        assertEquals(AsrMode.ON, file0.asr)
        assertTrue(file0.msrOn)
        assertFalse(file0.leftFootBraking)
        assertTrue(snap0.prepare(Traction.plan(snap0, TractionEdits(), TractionRestore(), gw).values, bin0, gw).getOrThrow().isEmpty())

        // 2. MSR Off alone: CWMSRCAN 0x02 -> 0x03 (only bit 0 set, bit 1 preserved).
        val binMsr = Me7SettingsFixture.copy(before)
        val snapMsr = Me7Settings.read(Me7SettingsFixture.state(Me7SettingsFixture.xdf2017, binMsr), page)
        val msrBatch = snapMsr.prepare(Traction.plan(snapMsr, TractionEdits(msrOn = false), TractionRestore(), gw).values, binMsr, gw).getOrThrow()
        assertEquals(listOf("CWMSRCAN"), msrBatch.map { it.first.tableName })
        gw.writeBatchToFile(binMsr, msrBatch)
        assertEquals(Me7SettingsFixture.expect(before, 0x11585 to "03"), Me7SettingsFixture.changes(before, binMsr.readBytes()))

        // 3. ASR Ignition only: CWMSRCAN 0x02 -> 0x06 and KLDMASRL topped to FF FF FF FF FF; NASNOTKL untouched.
        val binIgn = Me7SettingsFixture.copy(before)
        val snapIgn = Me7Settings.read(Me7SettingsFixture.state(Me7SettingsFixture.xdf2017, binIgn), page)
        val ignBatch = snapIgn.prepare(Traction.plan(snapIgn, TractionEdits(asr = AsrMode.IGNITION_ONLY), TractionRestore(), gw).values, binIgn, gw).getOrThrow()
        assertEquals(listOf("CWMSRCAN", "KLDMASRL"), ignBatch.map { it.first.tableName })
        gw.writeBatchToFile(binIgn, ignBatch)
        assertEquals(
            Me7SettingsFixture.expect(before, 0x11585 to "06", 0x1158E to "FF FF FF FF FF"),
            Me7SettingsFixture.changes(before, binIgn.readBytes()),
        )

        // 4. Both bit-1 states (0x00 and 0x02) and unrelated high bits (0xA8) are preserved!
        for ((startByte, expectedByte) in listOf(0x00 to "05", 0x02 to "07", 0xA8 to "AD", 0xAA to "AF")) {
            val custom = before.copyOf().apply { this[0x11585] = startByte.toByte() }
            val binCustom = Me7SettingsFixture.copy(custom)
            val snapCustom = Me7Settings.read(Me7SettingsFixture.state(Me7SettingsFixture.xdf2017, binCustom), page)
            val planCustom = Traction.plan(snapCustom, TractionEdits(asr = AsrMode.IGNITION_ONLY, msrOn = false), TractionRestore(), gw)
            assertEquals(expectedByte.toInt(16), planCustom.proposedCwmsrcan)
            val batch = snapCustom.prepare(planCustom.values, binCustom, gw).getOrThrow()
            gw.writeBatchToFile(binCustom, batch)
            assertEquals(
                Me7SettingsFixture.expect(custom, 0x11585 to expectedByte, 0x1158E to "FF FF FF FF FF"),
                Me7SettingsFixture.changes(custom, binCustom.readBytes()),
            )
        }

        // 5. Left-foot braking alone writes NWPMBBR (0x109D3) and VWPMBBR (0x109EB) to FF.
        val binLfb = Me7SettingsFixture.copy(before)
        val snapLfb = Me7Settings.read(Me7SettingsFixture.state(Me7SettingsFixture.xdf2017, binLfb), page)
        val lfbBatch = snapLfb.prepare(Traction.plan(snapLfb, TractionEdits(leftFootBraking = true), TractionRestore(), gw).values, binLfb, gw).getOrThrow()
        assertEquals(listOf("NWPMBBR", "VWPMBBR"), lfbBatch.map { it.first.tableName })
        gw.writeBatchToFile(binLfb, lfbBatch)
        assertEquals(
            Me7SettingsFixture.expect(before, 0x109D3 to "FF", 0x109EB to "FF"),
            Me7SettingsFixture.changes(before, binLfb.readBytes()),
        )
    }

    @Test
    fun `ASR Off writes only the three expected maps and On restores stock on all three 551M definitions`() {
        val stock = Me7SettingsFixture.STOCK.readBytes()
        val guide = File("example/me7/xdf/8D0907551M-20190711.xdf").inputStream().use { XdfParser.parseToList(it).second }
        for (xdf in listOf(Me7SettingsFixture.xdf, Me7SettingsFixture.xdf2017, guide)) {
            val bin = Me7SettingsFixture.copy(stock)
            val gateway = Me7SettingsFixture.gateway(xdf)
            val initial = Me7Settings.read(Me7SettingsFixture.state(xdf, bin), page)
            val off = Traction.plan(initial, TractionEdits(asr = AsrMode.OFF), TractionRestore(), gateway)
            assertNull(off.refusal)
            val offBatch = initial.prepare(off.values, bin, gateway).getOrThrow()
            assertEquals(listOf("CWMSRCAN", "KLDMASRL", "NASNOTKL"), offBatch.map { it.first.tableName })
            for (name in listOf("KLDMASRL", "NASNOTKL")) {
                val before = initial.tables.getValue(name).second
                val after = off.values.getValue(name)
                assertContentEquals(before.xAxis, after.xAxis)
                assertContentEquals(before.yAxis, after.yAxis)
                assertEquals(before.zAxis.map { it.size }, after.zAxis.map { it.size })
            }
            gateway.writeBatchToFile(bin, offBatch)
            val offBytes = bin.readBytes()
            assertEquals(
                Me7SettingsFixture.expect(stock, 0x11585 to "06", 0x1158E to "FF FF FF FF FF", 0x19C14 to "FF FF FF FF"),
                Me7SettingsFixture.changes(stock, offBytes),
            )

            val reread = Me7Settings.read(Me7SettingsFixture.state(xdf, bin), page)
            assertEquals(AsrMode.OFF, Traction.state(reread, gateway).asr)
            assertEquals(List(4) { 10200.0 }, Traction.curveCells(reread.tables.getValue("NASNOTKL").second))
            val repeated = Traction.plan(reread, TractionEdits(asr = AsrMode.OFF), TractionRestore(), gateway)
            assertNull(repeated.refusal)
            assertTrue(reread.prepare(repeated.values, bin, gateway).getOrThrow().isEmpty())

            val restore = TractionRestore(
                kldmasrl = initial.tables.getValue("KLDMASRL").second,
                nasnotkl = initial.tables.getValue("NASNOTKL").second,
            )
            val ignition = Traction.plan(reread, TractionEdits(asr = AsrMode.IGNITION_ONLY), restore, gateway)
            assertNull(ignition.refusal)
            val ignitionBatch = reread.prepare(ignition.values, bin, gateway).getOrThrow()
            assertEquals(listOf("NASNOTKL"), ignitionBatch.map { it.first.tableName })
            val ignitionBin = Me7SettingsFixture.copy(offBytes)
            gateway.writeBatchToFile(ignitionBin, ignitionBatch)
            assertEquals(
                Me7SettingsFixture.expect(offBytes, 0x19C14 to "1C 1A 18 17"),
                Me7SettingsFixture.changes(offBytes, ignitionBin.readBytes()),
            )
            val ignitionFile = Me7Settings.read(Me7SettingsFixture.state(xdf, ignitionBin), page)
            assertEquals(AsrMode.IGNITION_ONLY, Traction.state(ignitionFile, gateway).asr)

            val on = Traction.plan(reread, TractionEdits(asr = AsrMode.ON), restore, gateway)
            assertNull(on.refusal)
            val onBatch = reread.prepare(on.values, bin, gateway).getOrThrow()
            assertEquals(listOf("CWMSRCAN", "KLDMASRL", "NASNOTKL"), onBatch.map { it.first.tableName })
            gateway.writeBatchToFile(bin, onBatch)
            assertContentEquals(stock, bin.readBytes())
        }
    }

    @Test
    fun `Off tops NASNOTKL using the active XDF scaling`() {
        val definition = File("example/me7/xdf/8D0907551M-20170411-16bit-kfzw.xdf")
        val text = definition.readText(Charsets.ISO_8859_1)
        val tableStart = text.lastIndexOf("<XDFTABLE", text.indexOf("<title>NASNOTKL</title>"))
        val math = """<MATH equation="40.000000 * X">"""
        val zStart = text.indexOf("id=\"z\"", tableStart)
        val zEnd = text.indexOf("</XDFAXIS>", zStart)
        val axisText = text.substring(zStart, zEnd)
        assertEquals(2, axisText.split(math).size, "NASNOTKL Z must have the stock 40 rpm/count equation")
        val scaled = File(temp, "twenty-rpm.xdf").apply {
            val newAxis = axisText.replace(math, """<MATH equation="20.000000 * X">""")
            writeText(text.replaceRange(zStart, zEnd, newAxis), Charsets.ISO_8859_1)
        }
        val xdf = scaled.inputStream().use { XdfParser.parseToList(it).second }
        val bin = Me7SettingsFixture.copy()
        val gateway = Me7SettingsFixture.gateway(xdf)
        val stock = Me7Settings.read(Me7SettingsFixture.state(xdf, bin), page)
        val axis = stock.definition("NASNOTKL")!!.zAxis
        assertNull(Traction.validateNasnotklCells(listOf(5100.0), axis, gateway))
        assertEquals("NASNOTKL: 5120 is outside 0 to 5100", Traction.validateNasnotklCells(listOf(5120.0), axis, gateway))
        assertEquals("NASNOTKL: enter a finite number", Traction.validateNasnotklCells(listOf(Double.NaN), axis, gateway))
        val off = Traction.plan(stock, TractionEdits(asr = AsrMode.OFF), TractionRestore(), gateway)
        assertNull(off.refusal)
        gateway.writeBatchToFile(bin, stock.prepare(off.values, bin, gateway).getOrThrow())
        assertContentEquals(ByteArray(4) { 0xFF.toByte() }, bin.readBytes().copyOfRange(0x19C14, 0x19C18))
        val reread = Me7Settings.read(Me7SettingsFixture.state(xdf, bin), page)
        assertEquals(List(4) { 5100.0 }, Traction.curveCells(reread.tables.getValue("NASNOTKL").second))
        assertEquals(AsrMode.OFF, Traction.state(reread, gateway).asr)
    }

    @Test
    fun `external Off depends on the whole NASNOTKL curve and an MSR edit leaves it as imported`() {
        val xdf = Me7SettingsFixture.xdf2017
        val gateway = Me7SettingsFixture.gateway(xdf)
        for ((code, runningMode) in listOf(0xAA to AsrMode.ON, 0xAC to AsrMode.IGNITION_ONLY)) {
            val external = Me7SettingsFixture.STOCK.readBytes().apply {
                this[0x11585] = code.toByte()
                fill(0xFF.toByte(), 0x19C14, 0x19C18)
            }
            val bin = Me7SettingsFixture.copy(external)
            val snapshot = Me7Settings.read(Me7SettingsFixture.state(xdf, bin), page)
            assertEquals(AsrMode.OFF, Traction.state(snapshot, gateway).asr)
            val msr = Traction.plan(snapshot, TractionEdits(msrOn = false), TractionRestore(), gateway)
            assertNull(msr.refusal)
            val batch = snapshot.prepare(msr.values, bin, gateway).getOrThrow()
            assertEquals(listOf("CWMSRCAN"), batch.map { it.first.tableName })
            gateway.writeBatchToFile(bin, batch)
            assertEquals(
                mapOf(0x11585 to if (code == 0xAA) "AB" else "AD"),
                Me7SettingsFixture.changes(external, bin.readBytes()),
            )

            val mixed = external.copyOf().apply { this[0x19C16] = 0xFE.toByte() }
            val mixedBin = Me7SettingsFixture.copy(mixed)
            val mixedSnapshot = Me7Settings.read(Me7SettingsFixture.state(xdf, mixedBin), page)
            assertEquals(runningMode, Traction.state(mixedSnapshot, gateway).asr)
            val off = Traction.plan(mixedSnapshot, TractionEdits(asr = AsrMode.OFF), TractionRestore(), gateway)
            assertNull(off.refusal)
            gateway.writeBatchToFile(mixedBin, mixedSnapshot.prepare(off.values, mixedBin, gateway).getOrThrow())
            val changed = Me7SettingsFixture.changes(mixed, mixedBin.readBytes())
            assertEquals(
                Me7SettingsFixture.expect(mixed, 0x11585 to if (code == 0xAA) "AE" else "AC",
                    0x1158E to "FF FF FF FF FF", 0x19C16 to "FF"),
                changed,
            )
        }
    }

    @Test
    fun `reselecting imported Off without KLDMASRL allows an MSR-only write`() {
        val xdf = Me7SettingsFixture.xdf2017.filterNot { it.tableName == "KLDMASRL" }
        val gateway = Me7SettingsFixture.gateway(xdf)
        val imported = Me7SettingsFixture.STOCK.readBytes().apply {
            this[0x11585] = 0xAA.toByte()
            fill(0xFF.toByte(), 0x19C14, 0x19C18)
        }
        val bin = Me7SettingsFixture.copy(imported)
        val snapshot = Me7Settings.read(Me7SettingsFixture.state(xdf, bin), page)
        assertEquals(AsrMode.OFF, Traction.state(snapshot, gateway).asr)

        // Choosing On and then Off again leaves an explicit Off selection pending.
        val on = TractionEdits(asr = AsrMode.ON)
        val plan = Traction.plan(snapshot, on.copy(asr = AsrMode.OFF, msrOn = false), TractionRestore(), gateway)
        assertNull(plan.refusal)
        val batch = snapshot.prepare(plan.values, bin, gateway).getOrThrow()
        assertEquals(listOf("CWMSRCAN"), batch.map { it.first.tableName })
        gateway.writeBatchToFile(bin, batch)
        assertEquals(mapOf(0x11585 to "AB"), Me7SettingsFixture.changes(imported, bin.readBytes()))

        val reread = Me7Settings.read(Me7SettingsFixture.state(xdf, bin), page)
        val file = Traction.state(reread, gateway)
        assertEquals(AsrMode.OFF, file.asr)
        assertFalse(file.msrOn)
    }

    @Test
    fun `Off refuses each missing map or unknown curve maximum by name without proposing a partial write`() {
        val xdf = Me7SettingsFixture.xdf2017
        val bin = Me7SettingsFixture.copy()
        val off = TractionEdits(asr = AsrMode.OFF, leftFootBraking = true)
        for (name in listOf("CWMSRCAN", "KLDMASRL", "NASNOTKL")) {
            val partial = xdf.filterNot { it.tableName == name }
            val gateway = Me7SettingsFixture.gateway(partial)
            val snapshot = Me7Settings.read(Me7SettingsFixture.state(partial, bin), page)
            assertTrue(AsrMode.OFF !in Traction.offeredAsr(AsrMode.ON, snapshot.tables.keys))
            assertTrue(AsrMode.OFF in Traction.offeredAsr(AsrMode.OFF, snapshot.tables.keys))
            val plan = Traction.plan(snapshot, off, TractionRestore(), gateway)
            assertEquals("$name is not in this definition", plan.refusal)
            assertTrue(plan.values.isEmpty())
        }
        val snapshot = Me7Settings.read(Me7SettingsFixture.state(xdf, bin), page)
        val real = Me7SettingsFixture.gateway(xdf)
        for (name in listOf("KLDMASRL", "NASNOTKL")) {
            val unreadableAxis = snapshot.definition(name)!!.zAxis
            val gateway = object : BinWriteGateway by real {
                override fun encodableRange(axis: AxisDefinition) =
                    if (axis == unreadableAxis) null else real.encodableRange(axis)
            }
            val plan = Traction.plan(snapshot, off, TractionRestore(), gateway)
            assertEquals("$name: cannot determine maximum encodable value", plan.refusal)
            assertTrue(plan.values.isEmpty())
        }
        assertContentEquals(Me7SettingsFixture.STOCK.readBytes(), bin.readBytes())
    }

    @Test
    fun `undoing left-foot braking rejects partial restoration and restores cleanly with ancestor or manual entry`() {
        val stockBytes = Me7SettingsFixture.STOCK.readBytes()
        val lfbBytes = stockBytes.copyOf().apply {
            this[0x109D3] = 0xFF.toByte()
            this[0x109EB] = 0xFF.toByte()
        }
        val gw = Me7SettingsFixture.gateway(Me7SettingsFixture.xdf2017)
        val bin = Me7SettingsFixture.copy(lfbBytes)
        val snap = Me7Settings.read(Me7SettingsFixture.state(Me7SettingsFixture.xdf2017, bin), page)
        assertTrue(Traction.state(snap, gw).leftFootBraking)

        // Only NWPMBBR provided, VWPMBBR missing -> refused, no partial write!
        val partial = Traction.plan(snap, TractionEdits(leftFootBraking = false, nwpmbbr = 1200.0), TractionRestore(), gw)
        assertNotNull(partial.refusal)
        assertEquals(listOf("VWPMBBR"), partial.missingRestores)
        assertTrue(partial.values.isEmpty())

        // Both provided via manual entry -> writes both cleanly!
        val manual = Traction.plan(
            snap,
            TractionEdits(leftFootBraking = false, nwpmbbr = 1200.0, vwpmbbr = 3.75),
            TractionRestore(),
            gw,
        )
        assertNull(manual.refusal)
        val batch = snap.prepare(manual.values, bin, gw).getOrThrow()
        gw.writeBatchToFile(bin, batch)
        assertEquals(
            Me7SettingsFixture.expect(lfbBytes, 0x109D3 to "1E", 0x109EB to "03"),
            Me7SettingsFixture.changes(lfbBytes, bin.readBytes()),
        )
    }

    @Test
    fun `partial definitions allow remaining controls without blocking`() {
        val before = Me7SettingsFixture.STOCK.readBytes()
        val bin = Me7SettingsFixture.copy(before)
        val withoutCwmsrcan = Me7SettingsFixture.xdf2017.filterNot { it.tableName == "CWMSRCAN" }
        val gw = Me7SettingsFixture.gateway(withoutCwmsrcan)
        val snap = Me7Settings.read(Me7SettingsFixture.state(withoutCwmsrcan, bin), page)

        assertTrue("CWMSRCAN" in snap.missing)
        val lfbPlan = Traction.plan(snap, TractionEdits(leftFootBraking = true), TractionRestore(), gw)
        assertNull(lfbPlan.refusal)
        val batch = snap.prepare(lfbPlan.values, bin, gw).getOrThrow()
        assertEquals(listOf("NWPMBBR", "VWPMBBR"), batch.map { it.first.tableName })
    }
}

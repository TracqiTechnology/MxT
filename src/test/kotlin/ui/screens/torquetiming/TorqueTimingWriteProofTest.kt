package ui.screens.torquetiming

import kotlinx.coroutines.test.TestScope
import data.parser.xdf.TableDefinition
import data.adapter.FileBinWriteGateway
import data.model.EcuPlatform
import data.parser.bin.BinParser
import data.parser.xdf.XdfParser
import data.project.CarContext
import data.project.draft.Draft
import data.project.draft.WriteTarget
import di.FakeCalibrationRepository
import di.FakeSharedAxisWorkspace
import di.MxTKoin
import di.TestDispatcherProvider
import di.fakeMxTModule
import domain.math.map.Map3d
import domain.port.BinWriteOutcome
import domain.port.CalibrationMapSlot
import domain.port.CalibrationState
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.koin.core.parameter.parametersOf
import org.koin.dsl.module
import replay.RawXdf
import replay.SweepOracles
import support.PrivateTestData
import support.RequiresPrivateTestData
import java.io.File
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.time.Instant
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * 4-family byte-level write proofs driving [TorqueTimingViewModel] against real [FileBinWriteGateway]. The expected
 * bytes come from [TorqueTimingOracle] or are worked out by hand, never from MxT's own reader, calculators or plan.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class TorqueTimingWriteProofTest {

    private fun openRealWriterApp(
        platform: EcuPlatform,
        xdfFile: File,
        draftBin: File,
        dispatcher: kotlinx.coroutines.test.TestDispatcher,
    ): Pair<org.koin.core.KoinApplication, Pair<TorqueTimingViewModel, FakeCalibrationRepository>> {
        val (_, defs) = FileInputStream(xdfFile).use { XdfParser.parseToList(it) }
        val tables = FileInputStream(draftBin).use { BinParser.parseToList(it, defs) }
        val cal = FakeCalibrationRepository(
            CalibrationState(
                tables = tables,
                tableDefinitions = defs,
                binFile = draftBin,
                mapSource = draftBin,
            )
        )
        val draft = Draft(carId = "proof", number = 1, parent = 0, binFile = draftBin, createdAt = Instant.EPOCH)
        val realWriter = FileBinWriteGateway(
            writeTargetFlow = kotlinx.coroutines.flow.MutableStateFlow(WriteTarget.ToDraft(draft)),
            knownDefinitionsProvider = { defs },
        )
        val koinApp = MxTKoin.createApplication(
            listOf(
                fakeMxTModule(
                    dispatchers = TestDispatcherProvider(dispatcher),
                    calibration = cal,
                    binWriter = di.FakeBinWriteGateway(WriteTarget.ToDraft(draft)),
                    sharedAxes = FakeSharedAxisWorkspace(),
                ),
                module {
                    single<domain.port.BinWriteGateway> { realWriter }
                    scope<di.CarScopeOwner> {
                        scoped<domain.port.BinWriteGateway> { realWriter }
                    }
                },
            )
        )
        val ctx = CarContext.forPlatform(platform)
        val (scope, _) = MxTKoin.openCarScope(koinApp.koin, ctx, "proof-${platform.name.lowercase()}")
        val ttVm = scope.get<TorqueTimingViewModel> { parametersOf(ctx) }
        return koinApp to (ttVm to cal)
    }

    /** The file read again, as the app reads it after a write: no pill offers another. */
    private fun TestScope.nothingLeftToWrite(ttVm: TorqueTimingViewModel, cal: FakeCalibrationRepository, xdf: File, bin: File) {
        val (_, defs) = FileInputStream(xdf).use { XdfParser.parseToList(it) }
        val tables = FileInputStream(bin).use { BinParser.parseToList(it, defs) }
        fun read(map: Pair<TableDefinition, Map3d>) = tables.first { it.first == map.first }
        cal.slotMaps.entries.forEach { it.setValue(read(it.value)) }
        cal.updateState { it.copy(tables = tables, tableDefinitions = defs, mapSelectionVersion = it.mapSelectionVersion + 1) }
        advanceUntilIdle()
        for (pill in TorqueTimingPill.entries) {
            ttVm.selectPill(pill)
            advanceUntilIdle()
            ttVm.requestWrite()
            advanceUntilIdle()
            assertNull(ttVm.uiState.value.pendingWrite, "after the write, $pill offers another")
        }
    }

    @Test
    fun `me7 single-cell KFZW edit changes only that 1 byte plus checksums`(@TempDir tmp: File) = runTest {
        val xdf = File("example/me7/xdf/8D0907551M-20190711.xdf")
        val stockBin = File("example/me7/bin/8D0907551M-0002.bin")
        assertTrue(xdf.isFile && stockBin.isFile)
        val draftBin = File(tmp, "me7_kfzw_cell.bin").apply { stockBin.copyTo(this, overwrite = true) }
        val before = draftBin.readBytes()
        val rawXdf = RawXdf(xdf)
        val kfzwRaw = rawXdf.tables.first { it.name == "KFZW" }
        val kfzwAddr = kfzwRaw.z.address!!
        val targetRow = 11
        val targetCol = 8
        val cellOffset = kfzwAddr + targetRow * kfzwRaw.z.cols + targetCol
        val origRaw = before[cellOffset].toInt() and 0xFF
        val origDeg = origRaw * 0.75

        val (koinApp, pair) = openRealWriterApp(EcuPlatform.ME7, xdf, draftBin, StandardTestDispatcher(testScheduler))
        val (ttVm, cal) = pair
        try {
            val tables = cal.state.value.tables
            cal.assignSlot(CalibrationMapSlot.KFMIOP, tables.first { it.first.tableName.trim() == "KFMIOP" })
            cal.assignSlot(CalibrationMapSlot.KFMIRL, tables.first { it.first.tableName.trim() == "KFMIRL" })
            cal.assignSlot(CalibrationMapSlot.KFZWOP, tables.first { it.first.tableName.trim() == "KFZWOP" })
            cal.assignSlot(CalibrationMapSlot.KFZW, tables.first { it.first.tableName.trim() == "KFZW" })
            advanceUntilIdle()

            // Verify zero pending changes on open
            assertEquals(0, ttVm.uiState.value.batchSummary.logicalCount)

            val edited = Map3d(ttVm.kfzw!!.uiState.value.outputKfzw!!).also {
                it.zAxis[targetRow][targetCol] = origDeg - 1.5
            }
            ttVm.kfzw!!.updateSingleCalculated(edited)
            assertEquals(1, ttVm.uiState.value.batchSummary.logicalCount)
            assertEquals("KFZW", ttVm.uiState.value.batchSummary.title)

            ttVm.requestWrite()
            assertEquals(BinWriteOutcome.Success, ttVm.confirmWrite())

            val after = draftBin.readBytes()
            val nonCs = SweepOracles.nonChecksumChangedOffsets(before, after)
            assertEquals(listOf(cellOffset), nonCs, "Only KFZW[$targetRow][$targetCol] byte may change")
            val expectedRaw = (origRaw - 2) and 0xFF // 1.5 deg / 0.75 deg per count = 2 counts
            assertEquals(expectedRaw, after[cellOffset].toInt() and 0xFF)
            nothingLeftToWrite(ttVm, cal, xdf, draftBin)
        } finally {
            koinApp.close()
        }
    }

    @Test
    fun `me7 full target write proof updates KFMIOP KFMIRL TorqueReference monitors and timing atomically`(@TempDir tmp: File) = runTest {
        val xdf = File("example/me7/xdf/8D0907551M-20190711.xdf")
        val stockBin = File("example/me7/bin/8D0907551M-0002.bin")
        assertTrue(xdf.isFile && stockBin.isFile)
        val draftBin = File(tmp, "me7_full.bin").apply { stockBin.copyTo(this, overwrite = true) }
        val before = draftBin.readBytes()

        val (koinApp, pair) = openRealWriterApp(EcuPlatform.ME7, xdf, draftBin, StandardTestDispatcher(testScheduler))
        val (ttVm, cal) = pair
        try {
            val tables = cal.state.value.tables
            cal.assignSlot(CalibrationMapSlot.KFMIOP, tables.first { it.first.tableName.trim() == "KFMIOP" })
            cal.assignSlot(CalibrationMapSlot.KFMIRL, tables.first { it.first.tableName.trim() == "KFMIRL" })
            cal.assignSlot(CalibrationMapSlot.KFZWOP, tables.first { it.first.tableName.trim() == "KFZWOP" })
            cal.assignSlot(CalibrationMapSlot.KFZW, tables.first { it.first.tableName.trim() == "KFZW" })
            advanceUntilIdle()

            ttVm.updateDesiredMaxMapPressure("3500")
            // Below the file's: every timing map's load axis can hold the load this asks for.
            ttVm.updateDesiredMaxBoostPressure("1800")
            ttVm.requestWrite()
            assertNotNull(ttVm.uiState.value.pendingWrite)
            assertEquals(BinWriteOutcome.Success, ttVm.confirmWrite())

            val oracle = TorqueTimingOracle(xdf, before)
            val iop = oracle.table("KFMIOP")
            val torque = oracle.torque(iop, sensor = 3500.0, boost = 1800.0)
            oracle.inverse(oracle.table("KFMIRL"), iop)
            // KFZW has its own load axis, which ends where KFMIOP's does once that is stored; KFZW2 reads the same one.
            val top = oracle.now(iop).load.last()
            val zwLoad = oracle.follows(listOf(oracle.table("KFZW"), oracle.table("KFZW2")), top)
            oracle.sharers(oracle.table("KFZW").otherAxis(before).address!!, zwLoad)
            // The maps on KFMIOP's load axis, KFZWOP, KFZWOP2 and KFMDS among them; KFMDS is in percent of MDNORM.
            oracle.sharers(iop.otherAxis(before).address!!, oracle.now(iop).load, scaledBy = mapOf("KFMDS" to torque.factor))
            for (name in listOf("KFMRES", "KFMRESK", "KFDMDARO", "KFDMDADP")) oracle.scaled(oracle.table(name), torque.factor)
            val mdnorm = oracle.table("MDNORM")
            oracle.scalar(mdnorm, minOf(mdnorm.z.values(before)[0][0] / torque.factor, 1270.0)) { kotlin.math.floor(it + 0.5).toLong() }
            oracle.torqueMonitor(oracle.table("KFMI_UM"), iop)
            oracle.timingMonitor(oracle.table("KFZW_UM"), listOf(oracle.table("KFZWOP"), oracle.table("KFZWOP2")))

            val changed = oracle.assertWritten(draftBin.readBytes(), "ME7 full target write")
            val named = listOf("KFMIOP", "KFMIRL", "KFZWOP", "KFZWOP2", "KFZW", "KFZW2", "KFMDS", "KFMRES", "KFMRESK", "KFDMDARO", "KFDMDADP", "MDNORM", "KFMI_UM")
            assertEquals(emptyList(), named - changed.toSet(), "maps the target left as they were")
            nothingLeftToWrite(ttVm, cal, xdf, draftBin)
        } finally {
            koinApp.close()
        }
    }

    @Test
    fun `me7 KFZW given KFMIOP's load axis by hand is no longer said to keep its own`(@TempDir tmp: File) = runTest {
        val xdf = File("example/me7/xdf/8D0907551M-20190711.xdf")
        val draftBin = File(tmp, "me7_apply.bin").apply { File("example/me7/bin/8D0907551M-0002.bin").copyTo(this, overwrite = true) }

        val (koinApp, pair) = openRealWriterApp(EcuPlatform.ME7, xdf, draftBin, StandardTestDispatcher(testScheduler))
        val (ttVm, cal) = pair
        try {
            val tables = cal.state.value.tables
            listOf(
                CalibrationMapSlot.KFMIOP to "KFMIOP", CalibrationMapSlot.KFMIRL to "KFMIRL",
                CalibrationMapSlot.KFZWOP to "KFZWOP", CalibrationMapSlot.KFZW to "KFZW",
            ).forEach { (slot, name) -> cal.assignSlot(slot, tables.first { it.first.tableName.trim() == name }) }
            advanceUntilIdle()

            ttVm.updateDesiredMaxMapPressure("3500")
            ttVm.updateDesiredMaxBoostPressure("2550")
            val kfzw = assertNotNull(ttVm.kfzw)
            assertTrue("KFZW keeps its load axis" in kfzw.uiState.value.loadAxisNote.orEmpty())

            kfzw.applySyncXAxisToSingle(assertNotNull(kfzw.uiState.value.kfmiopSyncXAxis))
            assertEquals(null, kfzw.uiState.value.loadAxisNote)
        } finally {
            koinApp.close()
        }
    }

    @Test
    fun `me7 target past KFZW's 8-bit load axis writes the rest and leaves KFZW as it is`(@TempDir tmp: File) = runTest {
        val xdf = File("example/me7/xdf/8D0907551M-20190711.xdf")
        val draftBin = File(tmp, "me7_raise.bin").apply { File("example/me7/bin/8D0907551M-0002.bin").copyTo(this, overwrite = true) }
        val before = draftBin.readBytes()

        val (koinApp, pair) = openRealWriterApp(EcuPlatform.ME7, xdf, draftBin, StandardTestDispatcher(testScheduler))
        val (ttVm, cal) = pair
        try {
            val tables = cal.state.value.tables
            listOf(
                CalibrationMapSlot.KFMIOP to "KFMIOP", CalibrationMapSlot.KFMIRL to "KFMIRL",
                CalibrationMapSlot.KFZWOP to "KFZWOP", CalibrationMapSlot.KFZW to "KFZW",
            ).forEach { (slot, name) -> cal.assignSlot(slot, tables.first { it.first.tableName.trim() == name }) }
            advanceUntilIdle()

            ttVm.updateDesiredMaxMapPressure("3500")
            ttVm.updateDesiredMaxBoostPressure("2550")
            ttVm.requestWrite()
            val pending = assertNotNull(ttVm.uiState.value.pendingWrite)
            assertTrue("KFZW keeps its load axis: it ends at 191.25 %" in pending.untouchedNote.orEmpty(), "${pending.untouchedNote}")
            assertEquals(BinWriteOutcome.Success, ttVm.confirmWrite())

            val after = draftBin.readBytes()
            val raw = RawXdf(xdf).tables
            val kfzw = raw.first { it.name == "KFZW" }
            val changed = SweepOracles.nonChecksumChangedOffsets(before, after).toSet()
            val kfzwOwn = kfzw.z.bytes!!.toSet() + kfzw.otherAxis(before).bytes!!.toSet()
            assertEquals(emptyList(), changed.filter { it in kfzwOwn }, "KFZW and its load axis stay byte-identical")
            val iop = raw.first { it.name == "KFMIOP" }
            assertTrue(iop.otherAxis(after).values(after).flatten().last() > iop.otherAxis(before).values(before).flatten().last())
            nothingLeftToWrite(ttVm, cal, xdf, draftBin)
        } finally {
            koinApp.close()
        }
    }

    @Test
    fun `med9 write proof updates transposed KFMIOP KFMIRL and KFZWOP with zero stray bytes`(@TempDir tmp: File) = runTest {
        val xdf = File("example/med9/1K090711S.xdf")
        val stockBin = File("example/med9/MED9_STOCK.bin")
        assertTrue(xdf.isFile && stockBin.isFile)
        val draftBin = File(tmp, "med9_full.bin").apply { stockBin.copyTo(this, overwrite = true) }
        val before = draftBin.readBytes()

        val (koinApp, pair) = openRealWriterApp(EcuPlatform.MED9, xdf, draftBin, StandardTestDispatcher(testScheduler))
        val (ttVm, cal) = pair
        try {
            val tables = cal.state.value.tables
            cal.assignSlot(CalibrationMapSlot.KFMIOP, tables.first { it.first.tableName.contains("KFMIOP") })
            cal.assignSlot(CalibrationMapSlot.KFMIRL, tables.first { it.first.tableName.contains("KFMIRL") })
            cal.assignSlot(CalibrationMapSlot.KFZWOP, tables.first { it.first.tableName.contains("KFZWOP") })
            cal.assignSlot(CalibrationMapSlot.KFZW, tables.first { it.first.tableName.contains("KFZW") && !it.first.tableName.contains("KFZWOP") && !it.first.tableName.contains("KFZW2") })
            advanceUntilIdle()

            ttVm.updateDesiredMaxMapPressure("2600")
            ttVm.updateDesiredMaxBoostPressure("2328")
            ttVm.requestWrite()
            assertNotNull(ttVm.uiState.value.pendingWrite)
            assertEquals(BinWriteOutcome.Success, ttVm.confirmWrite())

            val oracle = TorqueTimingOracle(xdf, before)
            // This definition names the DAMOS map at the end of a description of it.
            fun one(name: String) = oracle.tables { Regex("""(^|[ (])$name([ )]|$)""").containsMatchIn(it.name) }.single()
            val iop = one("KFMIOP")
            val torque = oracle.torque(iop, sensor = 2600.0, boost = 2328.0)
            oracle.inverse(one("KFMIRL"), iop)
            // The maps picked for the page follow the target; the other variants on their axis hold its edge.
            val zw = one("KFZW_0_A")
            val zwLoad = oracle.follows(listOf(zw), oracle.now(iop).load.last())
            oracle.sharers(zw.otherAxis(before).address!!, zwLoad)
            // KFZWOP has a load axis of its own here, so it is calculated onto it too; KFZWOP2 stands on the same one.
            val op = one("KFZWOP")
            oracle.sharers(op.otherAxis(before).address!!, oracle.follows(listOf(op), oracle.now(iop).load.last()))
            oracle.sharers(iop.otherAxis(before).address!!, torque.after.load)

            val changed = oracle.assertWritten(draftBin.readBytes(), "MED9 full target write")
            val named = listOf("KFMIOP", "KFMIRL", "KFZWOP", "KFZWOP2", "KFZW_0_A", "KFZW_1_A", "KFZW_2_A").map { one(it).name }
            assertEquals(emptyList(), named - changed.toSet(), "maps the target left as they were")
            nothingLeftToWrite(ttVm, cal, xdf, draftBin)
        } finally {
            koinApp.close()
        }
    }

    @Test
    @RequiresPrivateTestData
    fun `med17 twenty seven maps write proof updates all synchronized targets atomically`(@TempDir tmp: File) = runTest {
        val xdf = PrivateTestData.file("example/med17/404E/404E_normal.xdf")
        val stockBin = PrivateTestData.file("example/med17/404E/MED17_1_62_STOCK.bin")
        val draftBin = File(tmp, "med17_27.bin").apply { stockBin.copyTo(this, overwrite = true) }
        val before = draftBin.readBytes()

        val (koinApp, pair) = openRealWriterApp(EcuPlatform.MED17, xdf, draftBin, StandardTestDispatcher(testScheduler))
        val (ttVm, cal) = pair
        try {
            val tables = cal.state.value.tables
            // By exact title: the definition also lists each map's two axis records under titles that start the same.
            cal.assignSlot(CalibrationMapSlot.KFMIOP, tables.single { it.first.tableName == "Opt eng tq" })
            cal.assignSlot(CalibrationMapSlot.KFMIRL, tables.single { it.first.tableName == "Tgt filling" })
            cal.assignSlot(CalibrationMapSlot.KFZWOP, tables.first { it.first.tableDescription.contains("TrqMod_agOpt_GM", true) })
            advanceUntilIdle()
            ttVm.discoverAllKfzwSwitchMaps()
            advanceUntilIdle()
            ttVm.setKfzwMultiSwitch(true)
            advanceUntilIdle()

            // Rescale target + MDNORM
            val main = "Ignition GDI ex cam control/std valve lift (MAIN)"
            val oracle = TorqueTimingOracle(xdf, before)
            fun titled(title: String) = oracle.tables { it.name == title }.single()
            val iop = titled("Opt eng tq")
            val mdnorms = oracle.tables { it.name == "Max indexed eng tq for tq normalization" }
            assertEquals(3, mdnorms.size, "MDNORM and its two copies")
            val mdnorm = mdnorms.first { "MDNORM" in it.description }.z.values(before)[0][0]
            val target = (mdnorm + 150.0).toInt()
            ttVm.updateDesiredMaxMapPressure("3500")
            ttVm.updateDesiredMaxBoostPressure("3000")
            ttVm.updateTargetMdnormText(target.toString())
            ttVm.requestWrite()
            assertNotNull(ttVm.uiState.value.pendingWrite)
            assertEquals(BinWriteOutcome.Success, ttVm.confirmWrite())

            val torque = oracle.torque(iop, sensor = 3500.0, boost = 3000.0, mdnormScale = mdnorm / target)
            mdnorms.forEach { oracle.scalar(it, target.toDouble()) }
            oracle.inverse(titled("Tgt filling"), iop)
            val switchMaps = listOf("Gasoline", "Ethanol").flatMap { fuel -> (0..9).map { titled("$main $fuel $it") } }
            val zwAxis = switchMaps.first().otherAxis(before).address!!
            assertTrue(switchMaps.all { it.otherAxis(before).address == zwAxis }, "one load axis for all 20")
            val modes = listOf("", " BDE must be able to SRE", " BDE op", " SRE op").map { titled("Opt model ref ignition$it") }
            val zwLoad = oracle.follows(switchMaps, oracle.now(iop).load.last())
            oracle.sharers(zwAxis, zwLoad, extendLoad = true)
            // The reference ignition map on the page has a load axis of its own, so it is calculated onto it too; the three
            // other modes stand on the same one.
            val op = modes.first()
            oracle.sharers(op.otherAxis(before).address!!, oracle.follows(listOf(op), oracle.now(iop).load.last()))
            oracle.sharers(iop.otherAxis(before).address!!, torque.after.load)

            val changed = oracle.assertWritten(draftBin.readBytes(), "MED17 full target write")
            val named = listOf("Opt eng tq", "Tgt filling", "Max indexed eng tq for tq normalization") +
                modes.map { it.name } + switchMaps.map { it.name }
            assertEquals(27, named.size)
            assertEquals(emptyList(), named - changed.toSet(), "maps the target left as they were")
            nothingLeftToWrite(ttVm, cal, xdf, draftBin)
        } finally {
            koinApp.close()
        }
    }

    @Test
    fun `motronic refuses KFMDOPT pressure write and writes KFZWOPT and KFZW cleanly`(@TempDir tmp: File) = runTest {
        val baseBin = File("example/motronic/06A906018CG.bin")
        assertTrue(baseBin.isFile)
        val draftBin = File(tmp, "motronic_proof.bin").apply { baseBin.copyTo(this, overwrite = true) }
        val xdf = File(tmp, "motronic_m383.xdf").apply {
            writeText(
                """
                <XDFFORMAT version="1.60">
                  <XDFHEADER>
                    <BASEOFFSET offset="0" subtract="0"/>
                  </XDFHEADER>
                  <XDFTABLE uniqueid="0x1">
                    <title>KFMDOPT</title>
                    <XDFAXIS id="x" uniqueid="0x10">
                      <units>ms/rev</units>
                      <indexcount>2</indexcount>
                      <EMBEDDEDDATA mmedaddress="0x100" mmedelementsizebits="8" mmedcolcount="2" mmedrowcount="1"/>
                      <MATH equation="X*0.05"><VAR id="X"/></MATH>
                    </XDFAXIS>
                    <XDFAXIS id="y" uniqueid="0x11">
                      <units>rpm</units>
                      <indexcount>2</indexcount>
                      <EMBEDDEDDATA mmedaddress="0x104" mmedelementsizebits="8" mmedcolcount="2" mmedrowcount="1"/>
                      <MATH equation="X*40"><VAR id="X"/></MATH>
                    </XDFAXIS>
                    <XDFAXIS id="z">
                      <units>%</units>
                      <EMBEDDEDDATA mmedaddress="0x110" mmedelementsizebits="8" mmedcolcount="2" mmedrowcount="2"/>
                      <MATH equation="X*0.5"><VAR id="X"/></MATH>
                    </XDFAXIS>
                  </XDFTABLE>
                  <XDFTABLE uniqueid="0x2">
                    <title>KFZWOPT</title>
                    <XDFAXIS id="x" uniqueid="0x20">
                      <units>ms/rev</units>
                      <indexcount>2</indexcount>
                      <EMBEDDEDDATA mmedaddress="0x120" mmedelementsizebits="8" mmedcolcount="2" mmedrowcount="1"/>
                      <MATH equation="X*0.05"><VAR id="X"/></MATH>
                    </XDFAXIS>
                    <XDFAXIS id="y" uniqueid="0x21">
                      <units>rpm</units>
                      <indexcount>2</indexcount>
                      <EMBEDDEDDATA mmedaddress="0x124" mmedelementsizebits="8" mmedcolcount="2" mmedrowcount="1"/>
                      <MATH equation="X*40"><VAR id="X"/></MATH>
                    </XDFAXIS>
                    <XDFAXIS id="z">
                      <units>deg</units>
                      <EMBEDDEDDATA mmedaddress="0x130" mmedelementsizebits="8" mmedcolcount="2" mmedrowcount="2"/>
                      <MATH equation="0.75*X-22.5"><VAR id="X"/></MATH>
                    </XDFAXIS>
                  </XDFTABLE>
                  <XDFTABLE uniqueid="0x3">
                    <title>KFZW</title>
                    <XDFAXIS id="x" uniqueid="0x30">
                      <units>ms/rev</units>
                      <indexcount>2</indexcount>
                      <EMBEDDEDDATA mmedaddress="0x140" mmedelementsizebits="8" mmedcolcount="2" mmedrowcount="1"/>
                      <MATH equation="X*0.05"><VAR id="X"/></MATH>
                    </XDFAXIS>
                    <XDFAXIS id="y" uniqueid="0x31">
                      <units>rpm</units>
                      <indexcount>2</indexcount>
                      <EMBEDDEDDATA mmedaddress="0x144" mmedelementsizebits="8" mmedcolcount="2" mmedrowcount="1"/>
                      <MATH equation="X*40"><VAR id="X"/></MATH>
                    </XDFAXIS>
                    <XDFAXIS id="z">
                      <units>deg</units>
                      <EMBEDDEDDATA mmedaddress="0x150" mmedelementsizebits="8" mmedcolcount="2" mmedrowcount="2"/>
                      <MATH equation="0.75*X-22.5"><VAR id="X"/></MATH>
                    </XDFAXIS>
                  </XDFTABLE>
                </XDFFORMAT>
                """.trimIndent()
            )
        }
        // Seed strictly increasing axes in the temp BIN copy
        val bytes = draftBin.readBytes()
        for (base in listOf(0x100, 0x120, 0x140)) {
            bytes[base] = 20; bytes[base + 1] = 80
            bytes[base + 4] = 25; bytes[base + 5] = 100
        }
        for (base in listOf(0x130, 0x150)) {
            bytes[base] = 60; bytes[base + 1] = 56
            bytes[base + 2] = 54; bytes[base + 3] = 50
        }
        draftBin.writeBytes(bytes)
        val before = draftBin.readBytes()

        val (koinApp, pair) = openRealWriterApp(EcuPlatform.MOTRONIC, xdf, draftBin, StandardTestDispatcher(testScheduler))
        val (ttVm, cal) = pair
        try {
            val tables = cal.state.value.tables
            cal.assignSlot(CalibrationMapSlot.KFMIOP, tables.first { it.first.tableName == "KFMDOPT" })
            cal.assignSlot(CalibrationMapSlot.KFZWOP, tables.first { it.first.tableName == "KFZWOPT" })
            cal.assignSlot(CalibrationMapSlot.KFZW, tables.first { it.first.tableName == "KFZW" })
            advanceUntilIdle()

            // (a) Pressure rescaling on KFMDOPT must be refused with 0 bytes written
            ttVm.updateDesiredMaxMapPressure("2500")
            ttVm.updateDesiredMaxBoostPressure("2000")
            assertFalse(ttVm.uiState.value.batchSummary.canWrite)
            assertNotNull(ttVm.uiState.value.batchSummary.refusal)
            ttVm.requestWrite()
            assertNull(ttVm.uiState.value.pendingWrite)
            assertEquals(before.toList(), draftBin.readBytes().toList(), "Refused KFMDOPT must change 0 bytes")

            // (b) Reset the pressure target, then write only the timing maps with exact hand-derived bytes
            ttVm.resetTargetToCurrent()
            ttVm.kfzwop!!.updateCalculated(Map3d(ttVm.kfzwop!!.uiState.value.outputKfzwop!!).also { it.zAxis[0][0] = 21.0 }) // (21+22.5)/0.75 = 58
            ttVm.kfzw!!.updateSingleCalculated(Map3d(ttVm.kfzw!!.uiState.value.outputKfzw!!).also { it.zAxis[1][1] = 13.5 }) // (13.5+22.5)/0.75 = 48
            ttVm.requestWrite()
            assertEquals(BinWriteOutcome.Success, ttVm.confirmWrite())

            val after = draftBin.readBytes()
            assertEquals(58, after[0x130].toInt() and 0xFF, "KFZWOPT[0][0] must encode 21.0 deg as 58")
            assertEquals(48, after[0x153].toInt() and 0xFF, "KFZW[1][1] must encode 13.5 deg as 48")
            val changedOffsets = before.indices.filter { before[it] != after[it] }
            assertEquals(listOf(0x130, 0x153), changedOffsets, "Only the 2 edited bytes may differ in Motronic BIN")
            nothingLeftToWrite(ttVm, cal, xdf, draftBin)
        } finally {
            koinApp.close()
        }
    }
}

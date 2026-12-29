package ui.screens.vemodel

import data.contract.Me7LogFileContract.Header
import ui.screens.ldrpid.LdrpidViewModel
import ui.screens.signalchain.ChainStep
import ui.screens.signalchain.SignalChainBand
import ui.screens.signalchain.StepWrite
import kotlin.test.assertFalse
import kotlin.test.assertIs
import ui.screens.torquetiming.TorqueTimingViewModel
import data.model.EcuPlatform
import data.parser.bin.BinParser
import data.parser.xdf.TableDefinition
import data.parser.xdf.XdfParser
import data.writer.BinWriter
import data.project.CarContext
import data.project.draft.Draft
import data.project.draft.FirstDraftWrite
import data.project.draft.WriteTarget
import di.FakeBinWriteGateway
import di.FakeCalibrationRepository
import di.FakeCarSettingsRepository
import di.FakeLogSessionRepository
import di.MxTKoin
import di.TestDispatcherProvider
import di.fakeMxTModule
import domain.math.map.Map3d
import domain.model.platform.CalibrationPlatform
import domain.model.platform.PlatformPair
import domain.port.CalibrationMapSlot
import domain.port.CalibrationState
import ecu.api.EcuLogAdapter
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.koin.core.parameter.parametersOf
import java.io.File
import java.time.Instant
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

private typealias Table = Pair<TableDefinition, Map3d>

/** What VE Model takes from the open file, and what it offers to write, on the 551M's maps. */
@OptIn(ExperimentalCoroutinesApi::class)
class VeModelViewModelTest {

    @Test
    fun `after another BIN is opened the file's line and values are the new file's`(@TempDir tmp: File) = model(tmp) {
        val first = state()
        open(tables.scaled("KFURL", 1.3), File(tmp, "B.bin"))
        val second = state()

        val before = first.kfurlOriginal!!.zAxis[0][4]
        assertEquals(before * 1.3, second.kfurlOriginal!!.zAxis[0][4], 1e-9)
        val ratio = second.loadCurve!!.inFileLine.last().second / first.loadCurve!!.inFileLine.last().second
        assertEquals(1.3, ratio, 0.03, "the line 'in the file' is drawn from the new file's KFURL")
    }

    /** #324: the saved PLSOL KFURL survives Open Bin, so it must never stand in for the file's. */
    @Test
    fun `a file whose KFURL holds nothing gives the reason, no fit and no line`(@TempDir tmp: File) = model(tmp) {
        open(tables.scaled("KFURL", 0.0), File(tmp, "B.bin"))
        val state = state()

        assertEquals("KFURL holds no value in this file", state.kfurlRefusal)
        assertEquals("KFURL holds no value in this file", state.writeBandReason)
        assertNull(state.kfurlCalculated)
        assertNull(state.kfprgCalculated)
        assertNull(state.kfpbrkCalculated)
        assertTrue(state.loadCurve!!.inFileLine.isEmpty() && state.loadCurve!!.fittedLine.isEmpty())
        assertTrue(state.loadCurve!!.measuredPoints.isNotEmpty(), "the samples are still drawn")
        assertTrue(state.writeBatch.isEmpty())
    }

    @Test
    fun `KFURL defined twice puts no line on the chart`(@TempDir tmp: File) = model(tmp, bothKfurl = true) {
        calibration.assignSlot(CalibrationMapSlot.KFURL, null)
        val state = state()

        assertEquals(VeModelViewModel.KFURL_TWICE_REASON, state.writeBandReason)
        assertTrue(state.loadCurve!!.inFileLine.isEmpty() && state.loadCurve!!.fittedLine.isEmpty())
    }

    @Test
    fun `a missing KFPBRK has its own reason`(@TempDir tmp: File) = model(tmp) {
        calibration.assignSlot(CalibrationMapSlot.KFPBRK, null)
        assertEquals("KFPBRK is not in this definition", state().kfpbrkRefusal)
        assertNull(state().kfurlRefusal)

        open(tables.scaled("KFURL", 0.0), File(tmp, "B.bin"))
        calibration.assignSlot(CalibrationMapSlot.KFPBRK, null)
        assertEquals("KFPBRK is not in this definition", state().kfpbrkRefusal)
    }

    /**
     * The file's second cam row stands 299 hPa below its first, and the fit for the first is under 299 hPa, so that
     * row would be below 0. KFPRG is refused and the other maps are still offered.
     */
    @Test
    fun `a KFPRG cam row that would be below 0 hPa keeps KFPRG out of the batch`(@TempDir tmp: File) =
        model(tmp, engineKfprg = 0.0) {
            val camRows = tables.map { (def, map) ->
                if (def.tableName != "KFPRG") def to map else def to Map3d(
                    map.xAxis, map.yAxis,
                    Array(map.zAxis.size) { r -> Array(map.zAxis[r].size) { if (r == 0) 300.0 else if (r == 1) 1.0 else 0.0 } }
                )
            }
            open(camRows, File(tmp, "B.bin"))
            val state = state()

            assertTrue("below 0 hPa" in state.kfprgRefusal.orEmpty(), "refusal: ${state.kfprgRefusal}")
            assertNull(state.kfprgCalculated)
            val names = state.writeBatch.map { it.first }
            assertTrue("KFURL" in names && "KFPRG" !in names, "batch: $names")
        }

    /**
     * The engine's KFURL climbs from 0.095 to 0.115 over the rev range and everything else is as the file has it.
     * KFURL follows that rise, so KFPBRK, written in the same batch, has nothing left to correct.
     */
    @Test
    fun `KFPBRK does not correct again what the new KFURL already corrects`(@TempDir tmp: File) =
        model(tmp, pull = pull(kfurlAt = { 0.095 + 0.020 * (it - 1000.0) / 5000.0 })) {
            val state = state()
            val file = state.kfpbrkOriginal!!
            val suggested = state.kfpbrkCalculated ?: file
            for (r in file.zAxis.indices) for (c in file.zAxis[r].indices) {
                assertEquals(file.zAxis[r][c], suggested.zAxis[r][c], 0.02 * file.zAxis[r][c] + 1e-9, "KFPBRK cell $r,$c")
            }
            val kfurl = state.kfurlCalculated!!.zAxis[0].filter { it > 0.0 }
            assertTrue(kfurl.last() - kfurl.first() > 0.010, "premise: KFURL follows the engine, $kfurl")
        }

    /**
     * A 5120 car logs half the pressure, and its file holds twice the KFURL and half the KFPRG. The logs say so
     * even when the car's 5120 setting is off: KFPRG is then 70 hPa of the engine, stored as 35.
     */
    @Test
    fun `a stock BIN keeps stock KFURL writes and drops edits when the fallback scale changes`(@TempDir tmp: File) =
        model(tmp, pull = pull(sensor = 0.5)) {
            calibration.updateState { it.copy(platformPair = PlatformPair(CalibrationPlatform.STOCK, CalibrationPlatform.STOCK)) }
            val stock = state()
            assertFalse(stock.hack5120)
            val measured = stock.loadCurve!!.measuredPoints
            assertTrue(measured.isNotEmpty() && measured.all { it.first in 1000.0..2000.0 }, "the log is in physical hPa")
            val kfurl = stock.writeBatch.single { it.first == "KFURL" }.second
            val draft = File(tmp, "written.bin")
            calibration.state.value.binFile!!.copyTo(draft)
            BinWriter.writeBatch(draft, listOf(kfurl), knownDefinitions = tables.map { it.first })
            val bytes = draft.readBytes()
            val address = kfurl.first.zAxis.address
            // A real 0.105 %/hPa at 0.3/65536 per count is 22937.6 counts; allow the existing fit tolerance.
            val firstWord = (bytes[address].toInt() and 0xff) or ((bytes[address + 1].toInt() and 0xff) shl 8)
            assertTrue(firstWord in 22100..23800, "KFURL used stock counts, got $firstWord")

            vm.editKfurl(kfurl.second)
            assertTrue(state().hasKfurlEdits)
            calibration.updateState { it.copy(platformPair = PlatformPair(CalibrationPlatform.STOCK, CalibrationPlatform.CANNOT_TELL)) }
            val fallback = state()
            assertTrue(fallback.hack5120, "a half-scale log can decide when the BIN cannot tell")
            assertFalse(fallback.hasKfurlEdits, "edits are reset on a scale change even with the same open file")
        }

    @Test
    fun `5120 logs make KFPRG half the pressure the engine has, with the car's setting off`(@TempDir tmp: File) =
        model(tmp, pull = pull(sensor = 0.5)) {
            open(tables.scaled("KFURL", 2.0).scaled("KFPRG", 0.5), File(tmp, "B.bin"))
            val state = state()

            assertTrue(state.hack5120, "the page is in 5120 mode")
            val kfprg = state.kfprgCalculated!!.zAxis[0].first { it != 0.0 }
            assertEquals(35.0, kfprg, 8.0, "KFPRG in the file's half-pressure hPa")
        }

    @Test
    fun `part-throttle rows do not change the fit of a log with enough full-throttle ones`(@TempDir tmp: File) {
        var clean: Pair<List<Double>, List<Double>>? = null
        fun VeModelUiState.fit() = kfurlCalculated!!.zAxis[0].toList() to kfprgCalculated!!.zAxis.map { it[0] }
        model(File(tmp, "clean").apply { mkdirs() }) { clean = state().fit() }

        val full = pull()
        val partThrottle = full.mapValues { (header, values) ->
            values + when (header) {
                Header.THROTTLE_PLATE_ANGLE_HEADER -> values.map { 30.0 }
                Header.ENGINE_LOAD_HEADER -> values.map { it * 0.5 }
                else -> values
            }
        }
        model(File(tmp, "mixed").apply { mkdirs() }, pull = partThrottle) {
            assertEquals(clean, state().fit())
        }
    }

    @Test
    fun `a hand edit does not survive Open BIN`(@TempDir tmp: File) = model(tmp) {
        val calculated = state().kfurlCalculated!!
        vm.editKfurl(Map3d(calculated.xAxis, calculated.yAxis, Array(calculated.zAxis.size) { r ->
            DoubleArray(calculated.zAxis[r].size) { calculated.zAxis[r][it] * 1.5 }.toTypedArray()
        }))
        assertNotNull(state().kfurlEdited, "premise: the edit is held")

        open(tables.scaled("KFURL", 1.3), File(tmp, "B.bin"))

        assertNull(state().kfurlEdited)
        val offered = state().writeBatch.single { it.first == "KFURL" }.second.second
        assertTrue(offered.zAxis[0].contentEquals(state().kfurlCalculated!!.zAxis[0]))
    }

    @Test
    fun `KFURL seven tenths of a count above the file has nothing to write`(@TempDir tmp: File) =
        model(tmp, encodeWrites = true) {
            vm.editKfurl(kfurlWithCountOffset(0.7))
            assertFalse(state().writeBatch.any { it.first == "KFURL" })
        }

    @Test
    fun `KFURL three tenths of a count below the file offers the lower stored count`(@TempDir tmp: File) =
        model(tmp, encodeWrites = true) {
            vm.editKfurl(kfurlWithCountOffset(-0.3))
            assertTrue(state().writeBatch.any { it.first == "KFURL" })
        }

    /** The fake's file does not change on a write, as the logs do not: offering the same maps again would repeat it. */
    @Test
    fun `maps written from these logs are not offered again`(@TempDir tmp: File) = model(tmp) {
        state()
        vm.requestWrite()
        assertNotNull(state().pendingWrite, "premise: there is something to write")
        vm.confirmWrite()

        assertTrue(state().writeBatch.isEmpty(), "offered again: ${state().writeBatch.map { it.first }}")
        assertEquals("Written from these logs. Log the car again for a further correction", state().writeBandReason)
        for ((shown, file) in listOf(
            state().kfurlCalculated to state().kfurlOriginal, state().kfprgCalculated to state().kfprgOriginal
        )) {
            assertTrue(shown!!.zAxis.indices.all { shown.zAxis[it].contentEquals(file!!.zAxis[it]) }, "a hand edit starts from the file")
        }
    }

    @Test
    fun `leaving the page and coming back does not offer the written maps again`(@TempDir tmp: File) = model(tmp) {
        state()
        vm.requestWrite()
        vm.confirmWrite()
        vm.close()

        val again = reopen()
        again.onToolLogsChanged("sig", listOf(File(tmp, "pull.csv")), "1 log", hasLogs = true)
        state()
        assertTrue(again.uiState.value.writeBatch.isEmpty(), "offered again: ${again.uiState.value.writeBatch.map { it.first }}")
    }

    /** #506: setting a map back to the file's values keeps it unwritten across writing another map and re-reading the BIN. */
    @Test
    fun `a map set back to the file's values is not offered again after another map is written`(@TempDir tmp: File) =
        model(tmp) {
            val initial = state()
            assertTrue("KFURL" in initial.writeBatch.map { it.first }, "premise: KFURL is offered")
            assertTrue("KFPRG" in initial.writeBatch.map { it.first }, "premise: KFPRG is offered")

            vm.editKfprg(initial.kfprgOriginal!!)
            if ("KFPBRK" in state().writeBatch.map { it.first }) {
                vm.editKfpbrk(state().kfpbrkOriginal!!)
            }
            assertEquals(listOf("KFURL"), state().writeBatch.map { it.first }, "premise: only KFURL is in the write")

            val writtenKfurl = state().writeBatch.single().second.second
            vm.requestWrite()
            vm.confirmWrite()

            // Re-read the written BIN (bumping readCommit and replacing only KFURL, leaving KFPRG unchanged).
            val updatedTables = tables.map { (def, map) ->
                if (def.tableName == "KFURL") def to writtenKfurl else def to map
            }
            reread(updatedTables)

            val afterReread = state()
            assertTrue(
                "KFPRG" !in afterReread.writeBatch.map { it.first },
                "declined KFPRG was offered again after writing KFURL: ${afterReread.writeBatch.map { it.first }}"
            )
            assertTrue(afterReread.writeBatch.isEmpty(), "expected empty writeBatch, got ${afterReread.writeBatch.map { it.first }}")
            assertEquals(VeModelViewModel.WRITTEN_REASON, afterReread.writeBandReason)
        }

    /** #506: first write to a new draft moves mapSource via FirstDraftWrite and still keeps declined maps unwritten. */
    @Test
    fun `a declined map stays unwritten across the first draft write and wakes on reset or new logs`(@TempDir tmp: File) =
        model(tmp) {
            val initial = state()
            assertTrue("KFURL" in initial.writeBatch.map { it.first } && "KFPRG" in initial.writeBatch.map { it.first })

            vm.editKfprg(initial.kfprgOriginal!!)
            if ("KFPBRK" in state().writeBatch.map { it.first }) {
                vm.editKfpbrk(state().kfpbrkOriginal!!)
            }
            val writtenKfurl = state().writeBatch.single().second.second
            val origFile = calibration.state.value.binFile!!
            val draftFile = File(tmp, "R1.bin").also { origFile.copyTo(it) }
            val updatedTables = tables.map { (def, map) ->
                if (def.tableName == "KFURL") def to writtenKfurl else def to map
            }

            // Simulate first draft write: calibration switches to draftFile with FirstDraftWrite before recordWrite.
            vm.requestWrite()
            reread(updatedTables, draftFile, FirstDraftWrite(origFile, Draft("s4", 1, 0, draftFile, Instant.EPOCH)))
            vm.confirmWrite()

            val afterFirstWrite = state()
            assertTrue(afterFirstWrite.writeBatch.isEmpty(), "declined maps re-offered: ${afterFirstWrite.writeBatch.map { it.first }}")

            // Resetting KFPRG explicitly offers it again.
            vm.resetKfprgEdits()
            assertTrue("KFPRG" in state().writeBatch.map { it.first }, "reset should re-offer KFPRG")

            // Declining KFPRG again, then choosing other logs, clears the decline and offers KFPRG again.
            vm.editKfprg(state().kfprgOriginal!!)
            calibration.updateState { it.copy(readCommit = it.readCommit + 1) }
            assertTrue("KFPRG" !in state().writeBatch.map { it.first }, "premise: KFPRG declined across re-read")

            vm.onToolLogsChanged("sig-2", listOf(File(tmp, "pull2.csv")), "1 log", hasLogs = true)
            assertTrue("KFPRG" in state().writeBatch.map { it.first }, "new logs should re-offer KFPRG")
        }

    /** #506: a declined KFPBRK is offered again when a changed KFURL changes KFPBRK's suggestion. */
    @Test
    fun `a declined KFPBRK is offered again when its suggestion changes`(@TempDir tmp: File) =
        model(tmp, pull = setpointPull(engineKfurl = 0.122)) {
            open(tables.flat(), File(tmp, "B.bin"))
            // Decline KFURL by setting it back to the file, which makes KFPBRK take the 15% correction.
            vm.editKfurl(state().kfurlOriginal!!)
            assertTrue("KFPBRK" in state().writeBatch.map { it.first }, "premise: KFPBRK is suggested")

            // Now also set KFPBRK back to the file and re-read (carrying both declines across the re-read).
            vm.editKfpbrk(state().kfpbrkOriginal!!)
            calibration.updateState { it.copy(readCommit = it.readCommit + 1) }
            assertTrue("KFURL" !in state().writeBatch.map { it.first }, "premise: KFURL stays declined on re-read")
            assertTrue("KFPBRK" !in state().writeBatch.map { it.first }, "premise: KFPBRK stays declined on re-read")

            // Hand-edit KFURL to a very different value so KFPBRK's residual suggestion changes.
            val fileKfurl = state().kfurlOriginal!!
            vm.editKfurl(Map3d(fileKfurl.xAxis, fileKfurl.yAxis, Array(fileKfurl.zAxis.size) { r ->
                Array(fileKfurl.zAxis[r].size) { if (fileKfurl.zAxis[r][it] == 0.0) 0.0 else 0.150 }
            }))
            assertTrue(
                "KFPBRK" in state().writeBatch.map { it.first },
                "KFPBRK should be re-offered when its suggestion changes"
            )
        }

    /**
     * A log with setpoints (pssol_w, rlsol_w, ldtvm). The file's maps are flat: KFURL 0.106, KFPRG 70, KFPBRK
     * 1.016. The ECU asked for the load those predict at the pressure it ran, and the engine, with a KFURL of
     * 0.122, made 0.122 / 0.106 = 1.151 times that. KFURL 0.122 explains all of it, so KFPBRK has nothing left.
     */
    @Test
    fun `with setpoints logged, KFURL takes the whole correction and KFPBRK stays as the file has it`(
        @TempDir tmp: File
    ) = model(tmp, pull = setpointPull(engineKfurl = 0.122)) {
        open(tables.flat(), File(tmp, "B.bin"))
        val state = state()

        assertEquals(listOf("KFURL"), state.writeBatch.map { it.first })
        for (value in state.kfurlCalculated!!.zAxis[0].filter { it > 0.0 }) assertEquals(0.122, value, 0.0015)
        for (row in state.kfpbrkCalculated!!.zAxis) for (value in row) assertEquals(1.016, value, 1e-9)
    }

    /**
     * The same log shape, with the file's KFURL, and a chamber that fills 10 % better from 2800 to 3200 rpm.
     * KFURL is fitted in bins 500 rpm wide, of which that range is 40 %, so it takes about 4 %. About
     * 1.10 / 1.04 = 1.06 is left at 3000 rpm, and that is KFPBRK's: up, though the load asked for was below the
     * load made.
     */
    @Test
    fun `with setpoints logged, a KFPBRK error left at one rpm after KFURL raises that row`(@TempDir tmp: File) =
        model(tmp, pull = setpointPull(engineFpbrk = { if (it in 2800.0..3200.0) 1.016 * 1.10 else 1.016 })) {
            open(tables.flat(), File(tmp, "B.bin"))
            val state = state()

            val suggested = state.kfpbrkCalculated!!
            fun row(rpm: Double) = suggested.zAxis[suggested.yAxis.indexOfFirst { it == rpm }]
            for (value in row(3000.0)) assertEquals(1.016 * 1.06, value, 1.016 * 0.02, "KFPBRK at 3000 rpm")
            for (rpm in listOf(1520.0, 5000.0, 6000.0)) {
                for (value in row(rpm)) assertEquals(1.016, value, 1e-9, "KFPBRK at $rpm rpm has no error")
            }
            assertTrue("KFPBRK" in state.writeBatch.map { it.first })
        }

    /** A KFURL typed back to the file's is what the write holds, so the 15 % is KFPBRK's to correct. */
    @Test
    fun `KFPBRK corrects what is left after the KFURL the write holds, a typed one too`(@TempDir tmp: File) =
        model(tmp, pull = setpointPull(engineKfurl = 0.122)) {
            open(tables.flat(), File(tmp, "B.bin"))
            vm.editKfurl(state().kfurlOriginal!!)
            val state = state()

            val suggested = state.kfpbrkCalculated!!
            val at3000 = suggested.zAxis[suggested.yAxis.indexOfFirst { it == 3000.0 }]
            for (value in at3000) assertEquals(1.016 * 0.122 / 0.106, value, 0.01, "KFPBRK at 3000 rpm")
            assertEquals(listOf("KFPBRK"), state.writeBatch.map { it.first }.filter { it != "KFPRG" })
        }

    /**
     * The engine is the file's, so KFPBRK has nothing to correct until a KFPRG of 200 hPa is typed. The write then
     * holds 130 hPa more offset than the engine has, and KFPBRK makes it up: 1 + 130 / (ps * 1.016), about 1.09
     * between 1000 and 2000 hPa.
     */
    @Test
    fun `without setpoints, KFPBRK corrects what is left after the KFPRG the write holds`(@TempDir tmp: File) =
        model(tmp, pull = pull(kfurlAt = { 0.106 })) {
            open(tables.flat(), File(tmp, "B.bin"))
            assertTrue("KFPBRK" !in state().writeBatch.map { it.first }, "premise: the engine is the file's")

            val file = state().kfprgOriginal!!
            vm.editKfprg(Map3d(file.xAxis, file.yAxis, Array(file.zAxis.size) { r ->
                Array(file.zAxis[r].size) { if (file.zAxis[r][it] == 0.0) 0.0 else 200.0 }
            }))
            val suggested = state().kfpbrkCalculated!!

            val at3000 = suggested.zAxis[suggested.yAxis.indexOfFirst { it == 3000.0 }]
            for (value in at3000) assertEquals(1.016 * 1.09, value, 1.016 * 0.02, "KFPBRK at 3000 rpm")
        }

    @Test
    fun `too few samples to fit say how many there are and are needed`(@TempDir tmp: File) =
        model(tmp, pull = pull().mapValues { it.value.take(12) }) {
            assertEquals("12 usable samples in these logs, 20 are needed", state().writeBandReason)
        }

    /** #300/#315: the engine's slope is below what the KFPRG fit can reach, KFURL and KFPBRK are still offered. */
    @Test
    fun `Signal Chain offers the maps that fit and says why KFPRG is left out, whatever view is open`(@TempDir tmp: File) =
        model(tmp, pull = pull(kfurlAt = { 0.030 })) {
            for (view in VeModelView.entries) {
                vm.selectView(view)
                state()
                val band = band()
                band.offer(kfmiop = null, offersVeModel = true, hasRows = true, asked = setOf(ChainStep.VE))

                val row = band.state.value.steps.single()
                assertNull(row.reason, "with the $view view open")
                assertTrue("KFURL" in row.maps && "KFPRG" !in row.maps, "with the $view view open: ${row.maps}")
                assertEquals(listOf(VeModelViewModel.KFPRG_LIMIT_REASON), row.notes, "with the $view view open")
                val ready = assertIs<StepWrite.Ready>(vm.stepWrite(), "with the $view view open")
                assertEquals(row.maps, ready.names)
            }
        }

    @Test
    fun `Signal Chain keeps the row of a VE Model with nothing to write when the chain asks for it`(@TempDir tmp: File) =
        model(tmp, pull = pull().mapValues { it.value.take(12) }) {
            state()
            val band = band()
            band.offer(kfmiop = null, offersVeModel = true, hasRows = true, asked = setOf(ChainStep.VE))

            val row = band.state.value.steps.single()
            assertEquals("12 usable samples in these logs, 20 are needed", row.reason)
            assertEquals(emptyList(), row.maps)
            assertFalse(row.writable)

            band.offer(kfmiop = null, offersVeModel = true, hasRows = true, asked = emptySet())
            assertEquals(emptyList(), band.state.value.steps, "a step the chain finds OK has no row")
        }

    // ── harness ───────────────────────────────────────────────────────────

    private class Model(
        val vm: VeModelViewModel,
        val calibration: FakeCalibrationRepository,
        val tables: List<Table>,
        private val dispatcher: kotlinx.coroutines.test.TestDispatcher,
        /** The page's ViewModel as the app makes it again after the page was left. */
        val reopen: () -> VeModelViewModel,
        /** Signal Chain's write band over this page and the car's other two. */
        val band: () -> SignalChainBand
    ) {
        fun state(): VeModelUiState {
            dispatcher.scheduler.advanceUntilIdle()
            return vm.uiState.value
        }

        /** The 551M KFURL counts store 0.3/65536 %/hPa, truncated by the writer. */
        fun kfurlWithCountOffset(counts: Double): Map3d {
            val kfurl = tables.single { it.first.tableName == "KFURL" }.second
            val z = Array(kfurl.zAxis.size) { kfurl.zAxis[it].copyOf() }
            z[0][4] += counts * (0.3 / 65536)
            return Map3d(kfurl.xAxis, kfurl.yAxis, z)
        }

        /** Opens [file] holding [newTables], with the car's setup naming the same maps in them. */
        fun open(newTables: List<Table>, file: File) {
            calibration.state.value.binFile!!.copyTo(file)
            assignMaps(calibration, newTables)
            calibration.updateState { it.copy(tables = newTables, binFile = file, mapSource = file) }
        }

        /** Simulates a BIN re-read after a write (updating tables and readCommit without changing Setup selections). */
        fun reread(
            newTables: List<Table>,
            newFile: File? = null,
            firstDraftWrite: FirstDraftWrite? = null,
        ) {
            for (slot in listOf(CalibrationMapSlot.KFURL, CalibrationMapSlot.KFPRG, CalibrationMapSlot.KFPBRK)) {
                calibration.slotMaps[slot] = newTables.first { it.first.tableName == slot.name }
            }
            calibration.updateState {
                it.copy(
                    tables = newTables,
                    binFile = newFile ?: it.binFile,
                    mapSource = newFile ?: it.mapSource,
                    firstDraftWrite = firstDraftWrite ?: it.firstDraftWrite,
                    readCommit = it.readCommit + 1
                )
            }
        }
    }

    private fun List<Table>.scaled(name: String, factor: Double): List<Table> = map { (def, map) ->
        if (def.tableName != name) def to map else def to Map3d(
            map.xAxis, map.yAxis, Array(map.zAxis.size) { r -> Array(map.zAxis[r].size) { map.zAxis[r][it] * factor } }
        )
    }

    /** The maps of [setpointPull]'s file, each one value wherever the 551M's holds one. */
    private fun List<Table>.flat(): List<Table> = map { (def, map) ->
        val value = mapOf("KFURL" to 0.106, "KFPRG" to 70.0, "KFPBRK" to 1.016).getValue(def.tableName)
        def to Map3d(
            map.xAxis, map.yAxis,
            Array(map.zAxis.size) { r -> Array(map.zAxis[r].size) { if (map.zAxis[r][it] == 0.0) 0.0 else value } }
        )
    }

    private fun model(
        tmp: File,
        engineKfprg: Double = 70.0,
        bothKfurl: Boolean = false,
        pull: Map<Header, List<Double>> = pull({ engineKfprg }),
        encodeWrites: Boolean = false,
        test: Model.() -> Unit
    ) {
        val bin = File("example/me7/bin/8D0907551M-0002.bin").copyTo(File(tmp, "A.bin"))
        val defs = File("example/me7/xdf/8D0907551M-20190711.xdf").inputStream().use { XdfParser.parseToList(it) }.second
        // The file lists KFURL and KFPRG twice: the plain ones are what a stock sensor's car has set up.
        val used = defs.filter {
            it.tableName in setOf("KFURL", "KFPRG", "KFPBRK") && "1/2 value" !in it.tableDescription &&
                ("2x value" !in it.tableDescription || bothKfurl)
        }
        val tables = bin.inputStream().use { BinParser.parseToList(it, used) }
        val calibration = FakeCalibrationRepository(
            CalibrationState(tables = tables, tableDefinitions = used, binFile = bin, mapSource = bin)
        )
        assignMaps(calibration, tables)

        val logs = FakeLogSessionRepository().apply {
            nextAlphaNLogs = pull
            if (Header.REQUESTED_PRESSURE_HEADER in pull) {
                nextOptimizerLogs = EcuLogAdapter.ParsedOptimizerLogs(me7FormatValues = pull)
            }
        }
        val dispatcher = StandardTestDispatcher()
        val writer = FakeBinWriteGateway(WriteTarget.ToDraft(Draft("s4", 1, 0, bin, Instant.EPOCH))).apply {
            if (encodeWrites) storedValueResolver = BinWriter::storedValue
        }
        val koinApp = MxTKoin.createApplication(
            listOf(
                fakeMxTModule(
                    TestDispatcherProvider(dispatcher), calibration,
                    writer,
                    FakeCarSettingsRepository(),
                    logsFactory = { logs }
                )
            )
        )
        val car = CarContext.forPlatform(EcuPlatform.ME7)
        val (scope, session) = MxTKoin.openCarScope(koinApp.koin, car, "vemodel-vm")
        val vm = scope.get<VeModelViewModel> { parametersOf(car) }
        try {
            vm.onToolLogsChanged("sig", listOf(File(tmp, "pull.csv")), "1 log", hasLogs = true)
            val model = Model(vm, calibration, tables, dispatcher, { scope.get { parametersOf(car) } }) {
                SignalChainBand(
                    session, scope.get<TorqueTimingViewModel> { parametersOf(car) }, vm,
                    scope.get<LdrpidViewModel> { parametersOf(car) }
                )
            }
            assertNotNull(model.state().loadCurve, "the logs are read")
            model.test()
        } finally {
            scope.close()
            koinApp.close()
        }
    }

    /**
     * 120 full-throttle samples of an engine with [kfurlAt] and [kfprgAt] each rpm, from 1000 to 6000 rpm and 1000 to
     * 2000 hPa, as a [sensor] that reads that part of the pressure logs them.
     */
    private fun pull(
        kfprgAt: (Double) -> Double = { 70.0 },
        kfurlAt: (Double) -> Double = { 0.105 },
        sensor: Double = 1.0
    ): Map<Header, List<Double>> {
        val rows = 0 until 120
        val pressures = rows.map { 1000.0 + 1000.0 * (it * 7 % 120) / 119 }
        val rpms = rows.map { 1000.0 + 5000.0 * it / 119 }
        return mapOf(
            Header.RPM_COLUMN_HEADER to rpms,
            Header.THROTTLE_PLATE_ANGLE_HEADER to rows.map { 90.0 },
            Header.ABSOLUTE_BOOST_PRESSURE_ACTUAL_HEADER to pressures.map { it * sensor },
            Header.BAROMETRIC_PRESSURE_HEADER to rows.map { 1013.0 * sensor },
            Header.ENGINE_LOAD_HEADER to rows.map { (pressures[it] * 1.016 - kfprgAt(rpms[it])) * kfurlAt(rpms[it]) * ftbr },
            Header.INTAKE_TEMPERATURE_HEADER to rows.map { 20.0 },
        )
    }

    /** [pull] with the setpoints a WOT log holds: the load a file of 0.106 / 70 / 1.016 asks for at that pressure. */
    private fun setpointPull(
        engineKfurl: Double = 0.106,
        engineFpbrk: (Double) -> Double = { 1.016 }
    ): Map<Header, List<Double>> {
        val base = pull()
        val rpms = base.getValue(Header.RPM_COLUMN_HEADER)
        val pressures = base.getValue(Header.ABSOLUTE_BOOST_PRESSURE_ACTUAL_HEADER)
        return base + mapOf(
            Header.ENGINE_LOAD_HEADER to pressures.indices.map {
                (pressures[it] * engineFpbrk(rpms[it]) - 70.0) * engineKfurl * ftbr
            },
            Header.REQUESTED_PRESSURE_HEADER to pressures,
            Header.REQUESTED_LOAD_HEADER to pressures.map { (it * 1.016 - 70.0) * 0.106 * ftbr },
            Header.WASTEGATE_DUTY_CYCLE_HEADER to pressures.map { 60.0 },
        )
    }

    private companion object {
        /** ftbr at the 20 °C these logs are at, with 96 °C coolant. */
        val ftbr = 273.0 / (20.0 + 76.0 * 0.02 + 273.0) * (20.0 + 673.425) / 731.334

        fun assignMaps(calibration: FakeCalibrationRepository, tables: List<Pair<TableDefinition, Map3d>>) {
            for (slot in listOf(CalibrationMapSlot.KFURL, CalibrationMapSlot.KFPRG, CalibrationMapSlot.KFPBRK)) {
                calibration.assignSlot(slot, tables.first { it.first.tableName == slot.name })
            }
        }
    }
}

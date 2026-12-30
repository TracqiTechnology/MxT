package replay

import androidx.compose.runtime.SideEffect
import androidx.compose.ui.test.ExperimentalTestApi
import data.logs.ImportResult
import data.model.EcuPlatform
import data.project.draft.Draft
import di.rememberLdrpidViewModel
import domain.port.BinWriteOutcome
import domain.port.CalibrationMapSlot
import support.PrivateTestData
import support.RequiresPrivateTestData
import support.runReplayUiTest
import ui.screens.ldrpid.LdrpidViewModel
import ui.screens.signalchain.StepWrite
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class)
@RequiresPrivateTestData
class Med17FixedDutyReplayTest : ReplayTestBase() {
    /**
     * The 404E and 404H XDFs subtract 0x980000 from the embedded table addresses below.
     * Duty words are little-endian at 0.005% per count; KLDLUL pressure words are little-endian at 0.078125 hPa per count.
     */
    private data class Layout(
        val box: String,
        val duty: IntRange,
        val cut: IntRange,
        val nonPositiveCutColumns: Int,
        val lowLift: IntRange? = null,
        val imx: IntRange? = null,
        val imxLowLift: IntRange? = null
    )

    @Test
    fun `404E batches the held duty and raised cut then finishes with all four maps`() =
        sweep(Layout("404E", 0x4D7B8 until 0x4D8F8, 0x3E24A until 0x3E25A, 6))

    @Test
    fun `404H runs with both lift tables and copies both low lift twins when it finishes`() =
        sweep(
            Layout(
                "404H",
                duty = 0x550A4 until 0x55224,
                cut = 0x45E12 until 0x45E22,
                nonPositiveCutColumns = 4,
                lowLift = 0x55224 until 0x553A4,
                imx = 0x54C4E until 0x54DCE,
                imxLowLift = 0x5499A until 0x54B1A
            )
        )

    private fun sweep(layout: Layout) {
        val stock = PrivateTestData.file("example/med17/${layout.box}/MED17_1_62_STOCK.bin")
        val tune = loadTune(
            platform = EcuPlatform.MED17,
            xdfSource = PrivateTestData.file("example/med17/${layout.box}/${layout.box}_normal.xdf"),
            binSource = stock,
            profileResource = "/profiles/MED17_162_RS3_TTRS_2_5T.mxtprofile.json",
            xdfReady = { it.isNotEmpty() },
            mapsReady = { it.isNotEmpty() }
        )
        val original = tune.binFile.readBytes()
        val fixture = tune.fixture
        val originalDrl = assertNotNull(fixture.calibration.findMap(CalibrationMapSlot.KFLDRL))
        val car = requireNotNull(draftCar).car
        lateinit var vm: LdrpidViewModel
        runReplayUiTest {
            setFixtureContent {
                val scoped = rememberLdrpidViewModel()
                SideEffect { vm = scoped }
            }

            fun awaitReady(revision: Int, reach: Int, inDraft: Boolean = true) {
                waitUntil(timeoutMillis = REPARSE_TIMEOUT_MS) {
                    val state = vm.uiState.value
                    !state.showProgress && !state.fixedDutyLoading && state.fixedDuty?.revision == revision &&
                        state.fixedDuty?.draft == inDraft && state.sweep.reach == reach
                }
            }

            fun importHeld(revision: Int, boost: Int, duty: Double): File {
                val log = File(fixture.root, "held-$revision.csv").apply {
                    writeText(buildString {
                        appendLine("DS1 firmware:test,MED17")
                        appendLine("Time(s),Engine speed(nmot_w) (1/min),Throttle(wdkba) (%),Baro(pu_w) (hPa),WGDC(tvldste_w) (%),Manifold abs press(psrg_w) (hPa),Requested pressure(pvds_w) (hPa)")
                        listOf(2000, 3000, 4000).forEachIndexed { row, rpm ->
                            repeat(4) { line -> appendLine("${row * 4 + line},$rpm,95,1000,$duty,$boost,1000") }
                        }
                    })
                }
                val imported = fixture.logLibrary.import(requireNotNull(fixture.openCar), revision, listOf(log)).single()
                return assertIs<ImportResult.Imported>(imported).log.file
            }

            fun writeRun(duty: Int) {
                runOnIdle {
                    val target = fixture.binWriter.resolveWriteTarget()
                    vm.requestRunWrite(target, duty)
                    assertNotNull(vm.uiState.value.pendingSweepWrite, vm.uiState.value.writeOutcome.toString())
                    assertEquals(BinWriteOutcome.Success, vm.confirmSweepWrite(target))
                }
            }

            awaitReady(requireNotNull(fixture.drafts.draftOf(car)).number, -1)
            writeRun(0)
            assertRun(layout, original, tune.binFile.readBytes(), 0, 0)
            fixture.drafts.finish(car, "Baseline")
            val baseline = importHeld(1, 1800, 1.2)
            val second = fixture.drafts.create(car, fromParent = 1)
            runOnIdle { vm.onToolLogsChanged("baseline", listOf(baseline), "Baseline", true, mapOf(baseline to 1), setOf(1)) }
            awaitReady(second.number, 0)
            writeRun(10)
            // One measured duty: predicted 800 hPa above ambient. The request is ambient, so
            // 800 + 150 = 950 hPa, exactly 12160 counts. 10% at 0.005%/count is 2000.
            assertRun(layout, original, second.binFile.readBytes(), 2000, 12160)
            fixture.drafts.finish(car, "Ten percent")
            val ten = importHeld(2, 1850, 10.0)
            // The 404E native duty axis jumps from 0% to 30%. Supply actual older rows at 30% so
            // completing from these logs can propose KFLDIMX without extrapolating from the 10% run.
            val older = if (layout.lowLift == null) importHeld(0, 1950, 30.0) else null
            val files = listOfNotNull(baseline, ten, older)
            val revisions = mapOf(baseline to 1, ten to 2) + listOfNotNull(older?.let { it to 0 })
            var final = fixture.drafts.create(car, fromParent = 2)
            val beforeFinish = final.binFile.readBytes()
            runOnIdle {
                vm.onToolLogsChanged("sweep", files, "Sweep", true, revisions, revisions.values.toSet())
            }
            awaitReady(final.number, 10)

            val parentBin = fixture.store.revisionBin(car.id, 1)
            val savedParent = parentBin.readBytes()
            try {
                assertTrue(parentBin.delete(), "Cannot remove the test copy of Rev. 1")
                runOnIdle {
                    val target = fixture.binWriter.resolveWriteTarget()
                    vm.requestRunWrite(target, 20)
                    val run = assertIs<BinWriteOutcome.Error>(vm.uiState.value.writeOutcome)
                    assertTrue(run.message.contains("Rev. 1"), run.message)
                    vm.requestFinishingWrite(target)
                    val finish = assertIs<BinWriteOutcome.Error>(vm.uiState.value.writeOutcome)
                    assertTrue(finish.message.contains("Rev. 1"), finish.message)
                }
                assertIdentical(beforeFinish, final.binFile.readBytes(), "Draft after refusal or discard")
            } finally {
                parentBin.writeBytes(savedParent)
            }

            fun finishAndVerify(existingDraft: Draft?, restoresOriginalDrl: Boolean = false) {
                runOnIdle {
                    vm.useTheseLogs()
                    val target = fixture.binWriter.resolveWriteTarget()
                    vm.requestFinishingWrite(target)
                    val question = assertNotNull(vm.uiState.value.pendingSweepWrite, vm.uiState.value.writeOutcome.toString())
                    val names = if (layout.lowLift == null) listOf("KFDPVDPU", "KFLDRL", "KFLDIMX", "KLDLUL")
                        else listOf("KFDPVDPU", "KFLDRL", "KFLDRLAVS", "KFLDIMX", "KFLDIAVSMX", "KLDLUL")
                    // These pulls never hold their request, so the steady-duty option cannot propose KFLDIMX.
                    assertEquals(if (restoresOriginalDrl) names - listOf("KFLDIMX", "KFLDIAVSMX") else names, question.names)
                    assertEquals(BinWriteOutcome.Success, vm.confirmSweepWrite(target))
                }
                val actualDraft = assertNotNull(fixture.drafts.draftOf(car))
                if (existingDraft != null) assertEquals(existingDraft, actualDraft)
                else {
                    assertEquals(3, actualDraft.number)
                    assertEquals(2, actualDraft.parent)
                }
                val finalBytes = actualDraft.binFile.readBytes()
                if (restoresOriginalDrl) {
                    val cells = layout.duty
                    assertIdentical(original.copyOfRange(cells.first, cells.last + 1), finalBytes.copyOfRange(cells.first, cells.last + 1), "KFLDRL")
                }
                // At 1800 hPa base the cut is 1300 hPa up to zero on the deviation axis and 350 hPa above.
                // X axes at 0x3E23A (404E) and 0x45E02 (404H) have six and four non-positive breakpoints.
                val expectedCut = ByteArray(16) { offset ->
                    val word = if (offset / 2 < layout.nonPositiveCutColumns) 16640 else 4480
                    (word shr (offset % 2 * 8)).toByte()
                }
                assertIdentical(expectedCut, finalBytes.copyOfRange(layout.cut.first, layout.cut.last + 1), "KLDLUL")
                layout.lowLift?.let { cells ->
                    assertIdentical(
                        finalBytes.copyOfRange(layout.duty.first, layout.duty.last + 1),
                        finalBytes.copyOfRange(cells.first, cells.last + 1),
                        "KFLDRLAVS matches KFLDRL"
                    )
                }
                if (layout.imx != null && layout.imxLowLift != null) {
                    val expectedImxLowLift = if (restoresOriginalDrl) {
                        original.copyOfRange(layout.imxLowLift.first, layout.imxLowLift.last + 1)
                    } else {
                        finalBytes.copyOfRange(layout.imx.first, layout.imx.last + 1)
                    }
                    assertIdentical(
                        expectedImxLowLift,
                        finalBytes.copyOfRange(layout.imxLowLift.first, layout.imxLowLift.last + 1),
                        "KFLDIAVSMX"
                    )
                }
            }

            // Write a third run, so the draft has a higher cut than its 10% parent.
            writeRun(20)
            val third = final.binFile.readBytes()
            // 850 hPa measured at 10%, predicting 900 hPa at 20%, gives 1050 hPa, code 13440.
            assertRun(layout, original, third, 4000, 13440)
            if (layout.lowLift == null) {
                fixture.drafts.discard(car)
                final = fixture.drafts.create(car, fromParent = 2)
                assertIdentical(beforeFinish, final.binFile.readBytes(), "Draft after refusal or discard")
                awaitReady(final.number, 10)
                finishAndVerify(final)
            } else {
                runOnIdle {
                    assertEquals(BinWriteOutcome.Success, fixture.binWriter.writeToDraft(originalDrl.first, originalDrl.second))
                }
                waitUntil(timeoutMillis = REPARSE_TIMEOUT_MS) {
                    vm.uiState.value.fixedDuty?.warning == "Rev. 3 still has a run's overboost cut." &&
                        !vm.uiState.value.showProgress
                }
                runOnIdle { assertIs<StepWrite.Refused>(vm.stepWrite()) }
                finishAndVerify(final)

                fixture.drafts.discard(car)
                final = fixture.drafts.create(car, fromParent = 2)
                awaitReady(final.number, 10)
                runOnIdle {
                    assertEquals(BinWriteOutcome.Success, fixture.binWriter.writeToDraft(originalDrl.first, originalDrl.second))
                }
                waitUntil(timeoutMillis = REPARSE_TIMEOUT_MS) {
                    vm.uiState.value.fixedDuty?.warning == "Rev. 3 still has the 10 % run's overboost cut." &&
                        !vm.uiState.value.showProgress
                }
                runOnIdle { assertIs<StepWrite.Refused>(vm.stepWrite()) }
                finishAndVerify(final)

                fixture.drafts.discard(car)
                val tenPercentParent = fixture.store.revisionBin(car.id, 2)
                val parentBytes = tenPercentParent.readBytes()
                awaitReady(2, 10, inDraft = false)
                runOnIdle { vm.setKfldimxFromSteadyDuty(true) }
                waitUntil(timeoutMillis = REPARSE_TIMEOUT_MS) {
                    val state = vm.uiState.value
                    !state.showProgress && state.proposal?.proposesKfldrl == false
                }
                finishAndVerify(existingDraft = null, restoresOriginalDrl = true)
                assertIdentical(parentBytes, tenPercentParent.readBytes(), "Finished run parent")
            }
        }
        assertIdentical(stock.readBytes(), requireNotNull(draftCar).r0.readBytes(), "Stock BIN")
    }

    @Test
    fun `writing KFLDRL without a 0 percent run stores word 0 at 0 percent in every computed row of main map and twin`() {
        val stock = PrivateTestData.file("example/med17/404H/MED17_1_62_STOCK.bin")
        val tune = loadTune(
            platform = EcuPlatform.MED17,
            xdfSource = PrivateTestData.file("example/med17/404H/404H_normal.xdf"),
            binSource = stock,
            profileResource = "/profiles/MED17_162_RS3_TTRS_2_5T.mxtprofile.json",
            xdfReady = { it.isNotEmpty() },
            mapsReady = { it.isNotEmpty() }
        )
        val fixture = tune.fixture
        val car = requireNotNull(draftCar).car
        lateinit var vm: LdrpidViewModel
        runReplayUiTest {
            setFixtureContent {
                val scoped = rememberLdrpidViewModel()
                SideEffect { vm = scoped }
            }

            // Two logged duties well above 0% (72.5% and 85.0%), with no 0% run.
            val log = File(fixture.root, "high-duty-only.csv").apply {
                writeText(buildString {
                    appendLine("DS1 firmware:test,MED17")
                    appendLine("Time(s),Engine speed(nmot_w) (1/min),Throttle(wdkba) (%),Baro(pu_w) (hPa),WGDC(tvldste_w) (%),Manifold abs press(psrg_w) (hPa),Requested pressure(pvds_w) (hPa)")
                    var t = 0
                    for ((rpm, lowBoost, highBoost) in listOf(
                        Triple(3000, 1900, 2250),
                        Triple(4000, 2000, 2400),
                        Triple(5000, 2050, 2500),
                    )) {
                        repeat(3) { appendLine("${t++},$rpm,95,1000,72.5,$lowBoost,$lowBoost") }
                        repeat(3) { appendLine("${t++},$rpm,95,1000,85.0,$highBoost,$highBoost") }
                    }
                })
            }
            val imported = assertIs<ImportResult.Imported>(
                fixture.logLibrary.import(requireNotNull(fixture.openCar), 0, listOf(log)).single()
            ).log.file

            runOnIdle {
                vm.onToolLogsChanged("high-duty", listOf(imported), "R0", true, mapOf(imported to 0), setOf(0))
            }
            waitUntil(timeoutMillis = REPARSE_TIMEOUT_MS) {
                val state = vm.uiState.value
                !state.showProgress && state.proposal?.proposesKfldrl == true
            }

            val outcomes = requireNotNull(vm.uiState.value.proposal).measured.rowOutcomes
            val computedRows = outcomes.indices.filter { !outcomes[it].isKept }
            assertTrue(computedRows.size >= 3, "expected at least 3 computed rows, got $computedRows")

            runOnIdle {
                val target = fixture.binWriter.resolveWriteTarget()
                vm.requestWrite(target)
                assertNotNull(vm.uiState.value.pendingWrite, vm.uiState.value.writeOutcome.toString())
                assertEquals(BinWriteOutcome.Success, vm.confirmWrite())
            }
            waitUntil(timeoutMillis = REPARSE_TIMEOUT_MS) {
                vm.uiState.value.writeOutcome is BinWriteOutcome.Success
            }

            val written = requireNotNull(fixture.drafts.draftOf(car)).binFile.readBytes()
            val cols = 12
            val mainBase = 0x550A4
            val twinBase = 0x55224
            fun u16(at: Int) = (written[at].toInt() and 0xFF) or ((written[at + 1].toInt() and 0xFF) shl 8)
            for (row in computedRows) {
                val mainWord = u16(mainBase + row * cols * 2)
                val twinWord = u16(twinBase + row * cols * 2)
                assertEquals(0, mainWord, "KFLDRL row $row col 0 (0% duty) must store word 0")
                assertEquals(0, twinWord, "KFLDRLAVS row $row col 0 (0% duty) must store word 0")
            }
        }
    }

    private fun assertRun(layout: Layout, original: ByteArray, actual: ByteArray, dutyWord: Int, minCutWord: Int) {
        val expected = original.copyOf()
        for (range in listOfNotNull(layout.duty, layout.lowLift)) {
            for (offset in range) expected[offset] = (dutyWord shr ((offset - range.first) % 2 * 8)).toByte()
        }
        for (offset in layout.cut step 2) {
            val word = (original[offset].toInt() and 255) or ((original[offset + 1].toInt() and 255) shl 8)
            val raised = maxOf(minCutWord, word)
            expected[offset] = raised.toByte()
            expected[offset + 1] = (raised shr 8).toByte()
        }
        assertIdentical(expected, actual, "${layout.box} run BIN")
    }

    private fun assertIdentical(expected: ByteArray, actual: ByteArray, label: String) {
        assertEquals(expected.size, actual.size, "$label size")
        val mismatch = expected.indices.firstOrNull { expected[it] != actual[it] }
        assertTrue(mismatch == null, "$label differs at offset ${mismatch?.toString(16)}")
    }
}

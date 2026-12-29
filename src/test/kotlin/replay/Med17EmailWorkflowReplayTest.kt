package replay

import androidx.compose.ui.test.assertIsNotEnabled
import domain.model.platform.CalibrationPlatform
import ecu.api.EcuWorkflowDescriptor.CalibrationStepId

import androidx.compose.ui.geometry.Size
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SkikoComposeUiTest
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import data.parser.xdf.TableDefinition
import data.parser.xdf.XdfParser
import data.project.ProjectStore
import domain.math.map.Map3d
import domain.model.fueltrim.FuelTrimBulkApply
import domain.model.pfi.PfiShareCalculator
import domain.port.CalibrationMapSlot
import org.junit.jupiter.api.Tag
import replay.AxisRescalerKfzwSession.tagText
import replay.ComposeInteractions.editCell
import replay.RevisionLogsInteractions.importOnTool
import replay.TunerSession404e.allTexts
import replay.TunerSession404e.clickWrite
import replay.TunerSession404e.confirm
import replay.TunerSession404e.textUnder
import support.PackagedReplay
import support.PrivateTestData
import support.RequiresPrivateTestData
import java.io.File
import java.io.FileInputStream
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Full real-wiring Compose UI replay coverage of the MED17.1.62 DS1 tuner
 * email-chain paths on real definitions, real OTS BINs, and real DS1 logs,
 * with on-disk byte-range verification on every write:
 *
 * 1. DNWA (404H OTS Stage 2X 980cc): auto-detected DNWA profile -> KRKATE Dual
 *    Fuel E0+E100 20-slot DS1 write -> Dual Injection Port 3.0 bar preset/scaling
 *    (145@3bar -> 980@3bar exact flow ratio, no 4-bar mismatch!) + 21-slot write +
 *    Reverse PFI Auto-Tuner on real 2025-01-21 E83% log writing active DS1 Ethanol 2
 *    Z-only -> Fuel Trim on real 2026-03-22 + 2025-01-21 DS1 logs writing 3/3 native
 *    DNWA rk_w tables -> KFLMIOP 3500/5200 with MDNORM auto-fit atomic write (verifying
 *    raw MDNORM byte + success banner + post-write edit clearing) -> KFLMIRL transfer &
 *    write -> DNWA GDI+-PFI MAIN KFZW write -> Finish & restart.
 * 2. DAZA (404E OTS Stage 4 ALPHA): Dual Injection 3.0 bar preset + Split 4.0 bar
 *    rail separation -> Fuel Trim 63/63 atomic bulk apply using real 2026-03-22 +
 *    2025-01-21 DS1 logs (verifying Z-only bytes on disk) -> KFLMIOP Native MED17
 *    PLSOL applied from loaded revision logs (`kfmiop-apply-log-plsol`) reading
 *    actual `kfmiop-output_cell_*` Boost grid cells to confirm 5200 mbar without 5186 offset.
 */
@OptIn(ExperimentalTestApi::class)
@Tag("replay")
@RequiresPrivateTestData
class Med17EmailWorkflowReplayTest : ProjectReplayTest() {

    private companion object {
        val WINDOW = Size(1800f, 2400f)

        const val XDF_404H = "example/med17/404H/404H_normal.xdf"
        const val BIN_404H_ST2X = "example/med17/404H/ots/ots-stage-2x-980cc.bin"

        const val XDF_404E = "example/med17/404E/404E_normal.xdf"
        const val BIN_404E_ST4 = "example/med17/404E/ots/ots-stage-4-alpha.bin"

        const val LOG_2025 = "example/med17/logs/2025-01-21_16.24.32_log(1).csv"
        const val LOG_2026 = "example/med17/logs/2026-03-22_18.13.11_log.csv"
    }

    private fun draftBin(store: ProjectStore, carId: String, number: Int): File =
        File(File(store.carDir(carId), "draft"), "R$number.bin")

    private fun prepareCarFiles(xdfRel: String, binRel: String, dir: File): File {
        val xdf = PrivateTestData.file(xdfRel)
        val bin = PrivateTestData.file(binRel)
        xdf.copyTo(File(dir, xdf.name))
        return bin.copyTo(File(dir, bin.name))
    }

    private fun SkikoComposeUiTest.awaitMapParsed(predicate: (List<Pair<TableDefinition, Map3d>>) -> Boolean) {
        waitUntil(timeoutMillis = WAIT_MS) { predicate(projectFixture!!.tables) }
        waitForIdle()
    }

    private fun zByteRange(def: TableDefinition): IntRange {
        val z = def.zAxis
        val bytes = maxOf(z.rowCount, 1) * maxOf(z.columnCount, 1) * (z.sizeBits / 8)
        return z.address until (z.address + bytes)
    }

    private fun assertChangedInside(
        label: String,
        before: ByteArray,
        after: ByteArray,
        allowedRanges: List<IntRange>,
        requireAllRangesChanged: Boolean = false
    ) {
        val changedOffsets = after.indices.filter { after[it] != before[it] }
        assertTrue(changedOffsets.isNotEmpty(), "$label: expected BIN bytes to change on disk")
        val stray = changedOffsets.filter { off -> allowedRanges.none { off in it } }
        assertTrue(
            stray.isEmpty(),
            "$label: modified ${stray.size} byte(s) outside expected ranges (first at 0x${stray.firstOrNull()?.toString(16)})"
        )
        if (requireAllRangesChanged) {
            assertTrue(
                allowedRanges.all { r -> r.any { after[it] != before[it] } },
                "$label: every target table range must receive updated bytes on disk"
            )
        }
    }

    @Test
    fun `DNWA 404H OTS Stage 2X full UI workflow runs KRKATE E0-E100, Dual Injection 3 bar plus Reverse PFI, Fuel Trim real logs, KFLMIOP plus MDNORM, KFLMIRL, and KFZW`() {
        val packagedStore = PackagedReplay.storeFor("DNWA")
        val inputs = packagedStore?.resolve("inputs") ?: tempDir("mxt-dnwa-404h-car")
        val stockBin = prepareCarFiles(XDF_404H, BIN_404H_ST2X, inputs)
        val stockBytes = stockBin.readBytes()
        val defs404h = XdfParser.parseToList(FileInputStream(PrivateTestData.file(XDF_404H))).second
        val mdnormDef = defs404h.first { it.tableDescription.contains("MDNORM", ignoreCase = true) }
        val storeRoot = packagedStore ?: tempDir("mxt-dnwa-404h-store")
        val store = firstStart(storeRoot)
        val chooser = FakeFileChooser()
        val log2025 = PrivateTestData.file(LOG_2025)
        val log2026 = PrivateTestData.file(LOG_2026)

        lateinit var carId: String
        lateinit var finishedBytes: ByteArray

        app(chooser, window = WINDOW) {
            addCustomer("DNWA RS3 Tuner")
            val car = createCar(chooser, stockBin, "2020 RS3 DNWA Stage 2X", chooseProfileOption = null)
            waitUntil(timeoutMillis = WAIT_MS) {
                projectFixture!!.calibration.state.value.platformPair.binary == CalibrationPlatform.MED17_DS1
            }
            assertEquals("Audi RS3 / TTRS 2.5T DNWA (OPF) — MED17.1.62 (DS1)", car.profileName)
            carId = car.id

            openStep(CalibrationStepId.INJECTORS)
            awaitMapParsed {
                projectFixture!!.findMap(CalibrationMapSlot.KFMIOP) != null &&
                    projectFixture!!.findMap(CalibrationMapSlot.KFMIRL) != null &&
                    projectFixture!!.findMap(CalibrationMapSlot.KFZW) != null &&
                    FuelTrimBulkApply.enumerateRkwTables(it).size == 3
            }
            assertEquals(
                "Ignition GDI+-PFI ex cam control/std valve lift (MAIN) Gasoline 0",
                projectFixture!!.findMap(CalibrationMapSlot.KFZW)?.first?.tableName,
                "404H must auto-resolve DNWA GDI+-PFI MAIN KFZW"
            )

            click("draft-create")
            waitForTag("draft-banner")
            val r1 = draftBin(store, carId, 1)
            val r0 = store.revisionBin(carId, 0)
            waitUntil(timeoutMillis = WAIT_MS) { ReplayHarness.mapSource()?.value?.canonicalFile == r1.canonicalFile }

            // 1. KRKATE: both fuels at the profile's 145 cc/min, written to all ten map switches, never the native word
            openStep(CalibrationStepId.INJECTORS)
            showInjectorsView("port")
            typeInjectorField("med17-e0-density", "0.755")
            typeInjectorField("med17-e100-density", "0.785")
            assertEquals(2, writeBandAfter("med17-port-write-band").size, "the band shows E0 and E100")
            fun shownE0() = writeBandAfter("med17-port-write-band").first().toDouble()
            val shownAt145 = shownE0()
            val beforeStep1 = r1.readBytes()
            writeInjectorBand("KRKATE_PFI × 20")
            // 1.2929 x 0.496 / (100 x (1/60000) x AFR x 145 x density) x 96000, nearest count stored:
            // gasoline (14.7 / 0.755) 22952.86 -> 22952; ethanol (9.0 / 0.785, typed) 36056.95 -> 36056.
            Med17Injectors.assertAllSwitchesWritten(beforeStep1, r1.readBytes(), Med17Injectors.PORT_404H, 22952, 36056)

            // 2. A 980 cc/min port injector, rated at the 3.0 bar the constant is calibrated at (NOT 4.0!)
            onNodeWithTag("med17-injector-flow").assertTextContains("145.0")
            onNodeWithTag("med17-injector-rated-pressure").assertTextContains("3.0")
            typeInjectorField("med17-injector-flow", "980")
            assertEquals(145.0 / 980.0, shownE0() / shownAt145, 1e-4, "KRKATE_PFI falls by 145/980")
            val beforeStep2 = r1.readBytes()
            writeInjectorBand("KRKATE_PFI × 20")
            // As above at 980 cc/min: 3396.09 -> 3396; 5334.95 -> 5335 (#452). No 4-bar mismatch.
            Med17Injectors.assertAllSwitchesWritten(beforeStep2, r1.readBytes(), Med17Injectors.PORT_404H, 3396, 5335)

            // 2b. PFI Share: the operating rail stayed 4.0 bar; load the real 2025-01-21 E83% log, run the
            //     log-driven reverse calculation and write both fuels of all ten map switches, Z only
            openStep(CalibrationStepId.PFI_SHARE)
            val impPfi = importOnTool(chooser, listOf(log2025))
            assertTrue(impPfi.any { it.startsWith("Imported ") }, "Real 2025-01-21 DS1 log must import: $impPfi")
            onNodeWithTag("pfi-on-time-open").performScrollTo().performClick()
            waitForIdle()
            InjectionW7.run { field("PFI reference ΔP (bar)", 0) }.assertTextContains("3.0")
            InjectionW7.run { field("PFI rail gauge (bar)", 0) }.assertTextContains("4.0")
            awaitTag("pfi-log-status", 60_000L) { it.startsWith("✓ Loaded ") }
            onNodeWithTag("pfi-reverse-toggle").performScrollTo().performClick()
            waitForIdle()
            onNodeWithTag("pfi-reverse-preset-dnwa").performScrollTo().performClick()
            waitForIdle()
            onNodeWithTag("pfi-reverse-calculate").performScrollTo().performClick()
            waitForTag("pfi-reverse-log-summary")
            onNodeWithTag("pfi-on-time-dialog-done").performClick()
            waitForIdle()
            val pfiWarmCat = PfiShareCalculator.enumerateDs1PfiShareTables(projectFixture!!.tables)
            val warmDefs = (pfiWarmCat.warmGasoline + pfiWarmCat.warmEthanol).map { it.definition }
            val beforeStep2b = r1.readBytes()
            writeInjectorBand("PFI share × 20")
            assertChangedInside("Step 2b DS1 all map switches PFI warm Z-only", beforeStep2b, r1.readBytes(), warmDefs.map(::zByteRange), requireAllRangesChanged = true)

            // 3. Fuel Trim: import REAL 2026-03-22 alongside 2025-01-21 -> bulk apply all 3 native DNWA rk_w tables Z-only
            openStep(CalibrationStepId.FUEL_TRIM)
            val imp = importOnTool(chooser, listOf(log2026))
            assertTrue(imp.any { it.startsWith("Imported ") }, "Real 2026-03-22 DS1 log must import: $imp")
            awaitTag("fuel-trim-status", 60_000L) { it.startsWith("✓ Loaded 2 file(s)") }
            val trimTables = FuelTrimBulkApply.enumerateRkwTables(projectFixture!!.tables)
            keepFuelTrimFileAxes(trimTables)
            awaitFuelTrimWrite()
            onNode(fuelTrimWriteButton("Write 3 tables to Rev. 1")).assertExists()
            val dnwaRkwRanges = trimTables.map { zByteRange(it.tableDefinition) }
            val beforeStep3 = r1.readBytes()
            writeFuelTrim(3)
            val afterStep3 = r1.readBytes()
            assertChangedInside("Step 3 DNWA 3/3 rk_w bulk apply", beforeStep3, afterStep3, dnwaRkwRanges, requireAllRangesChanged = true)

            // 4. KFLMIOP 3500 MAP / 5200 Boost -> MDNORM auto-fit -> atomic KFLMIOP + MDNORM write
            openStep(CalibrationStepId.TORQUE_TIMING, "KFLMIOP")
            waitForTag("kfmiop-target-mdnorm")
            onNodeWithTag("kfmiop-target-map-pressure").performTextReplacement("3500")
            onNodeWithTag("kfmiop-target-boost-pressure").performTextReplacement("5200")
            waitForIdle()
            onNodeWithTag("kfmiop-mdnorm-autofit").performScrollTo().performClick()
            waitForIdle()
            val beforeStep4 = r1.readBytes()
            val mdAddr = mdnormDef.zAxis.address
            val rawMdBeforeNm = (beforeStep4[mdAddr].toInt() and 0xFF) * 10.0
            clickPageWrite()
            confirm("Write anyway")
            assertTrue(
                pageStatus().contains("Written successfully"),
                "DNWA KFLMIOP + MDNORM atomic write failed: ${pageStatus()}"
            )
            // Verify raw MDNORM byte at XDF address increased (independent of BinParser) and KFLMIOP Z bytes updated
            val afterStep4 = r1.readBytes()
            val rawMdAfterNm = (afterStep4[mdAddr].toInt() and 0xFF) * 10.0
            assertTrue(rawMdAfterNm > rawMdBeforeNm + 10.0, "Raw MDNORM byte at 0x${mdAddr.toString(16)} must increase: before=$rawMdBeforeNm after=$rawMdAfterNm")
            val kfmiopDef = projectFixture!!.findMap(CalibrationMapSlot.KFMIOP)!!.first
            assertTrue(zByteRange(kfmiopDef).any { afterStep4[it] != beforeStep4[it] }, "KFLMIOP Z bytes must update on disk")
            // Await the post-write re-parse. The written target is then no change to write, so there is nothing to refuse.
            awaitMapParsed {
                projectFixture!!.tables.find { it.first.zAxis.address == mdAddr }?.second?.zAxis?.get(0)?.get(0) == rawMdAfterNm
            }
            waitForIdle()
            pageWriteButton().assertDoesNotExist()
            assertEquals(null, pageOffReason(), "no refusal for a target that is already in the file")
            assertEquals("Written successfully", pageStatus(), "the success stays after the post-write re-parse")
            // Another target is a change again, and this one cannot be encoded.
            onNodeWithTag("kfmiop-target-boost-pressure").performTextReplacement("5250")
            waitForIdle()
            val postEditStatus = pageStatus()
            assertTrue("exceeds the maximum encodable" in postEditStatus, "Editing after write must clear Success and surface refusal: '$postEditStatus'")
            assertFalse("Write failed:" in postEditStatus, "Pre-write refusal must never show false 'Write failed:' prefix: '$postEditStatus'")
            pageWriteButton().assertIsNotEnabled()

            // The refused target blocks the page's one write until it is taken back.
            onNodeWithText("Reset Target").performScrollTo().performClick()
            waitForIdle()
            assertEquals(null, pageOffReason())

            // 5. KFLMIRL went into the file with KFLMIOP
            val kfmirlDef = projectFixture!!.findMap(CalibrationMapSlot.KFMIRL)!!.first
            assertTrue(zByteRange(kfmirlDef).any { afterStep4[it] != beforeStep4[it] }, "KFLMIRL Z bytes must update on disk")

            // 6. DNWA KFZW write with Z + edited X-axis (475) disk proof
            openStep(CalibrationStepId.TORQUE_TIMING, "KFZW")
            val beforeStep6 = r1.readBytes()
            val kfzwDef = projectFixture!!.findMap(CalibrationMapSlot.KFZW)!!.first
            editCell("kfzw-input-x_cell_0_15", "475")
            clickPageWrite()
            confirm("Write anyway")
            assertTrue(pageStatus().contains("Written successfully"), "DNWA KFZW write failed")
            val afterStep6 = r1.readBytes()
            assertTrue(zByteRange(kfzwDef).any { afterStep6[it] != beforeStep6[it] }, "DNWA KFZW Z bytes must update on disk")
            awaitMapParsed {
                val zw = projectFixture!!.findMap(CalibrationMapSlot.KFZW)?.second
                zw != null && abs(zw.xAxis.last() - 475.0) < 0.5
            }

            // Finish R1 and verify R0 untouched
            click("draft-finish")
            waitForTag("draft-finish-name")
            typeInto("draft-finish-name", "DNWA Stage 2X Full Tune")
            click("draft-finish-confirm")
            waitForTag("draft-bar")
            finishedBytes = store.revisionBin(carId, 1).readBytes()
            assertContentEquals(stockBytes, r0.readBytes(), "R0.bin must stay untouched")
        }

        val restarted = restart(storeRoot)
        assertContentEquals(finishedBytes, restarted.revisionBin(carId, 1).readBytes(), "Finished DNWA R1 must persist across restart")
        PackagedReplay.checkpoint("DNWA", storeRoot, stockBytes, finishedBytes)
    }

    @Test
    fun `DAZA 404E Stage 4 UI workflow verifies Dual Injection 3 bar preset, 63 of 63 Fuel Trim bulk apply bytes, and log-derived Native MED17 PLSOL 5200 mbar Boost grid`() {
        val stockBin = prepareCarFiles(XDF_404E, BIN_404E_ST4, tempDir("mxt-daza-st4-car"))
        val stockBytes = stockBin.readBytes()
        val storeRoot = tempDir("mxt-daza-st4-store")
        val store = firstStart(storeRoot)
        val chooser = FakeFileChooser()
        val log2025 = PrivateTestData.file(LOG_2025)
        val log2026 = PrivateTestData.file(LOG_2026)

        app(chooser, window = WINDOW) {
            addCustomer("DAZA Stage 4 Tuner")
            val car = createCar(chooser, stockBin, "2018 RS3 Stage 4", chooseProfileOption = 1)
            openStep(CalibrationStepId.INJECTORS)
            awaitMapParsed { FuelTrimBulkApply.enumerateRkwTables(it).size == 63 }

            click("draft-create")
            waitForTag("draft-banner")
            val r1 = draftBin(store, car.id, 1)
            val r0 = store.revisionBin(car.id, 0)
            waitUntil(timeoutMillis = WAIT_MS) { ReplayHarness.mapSource()?.value?.canonicalFile == r1.canonicalFile }

            // 1. Injectors: the stock DAZA port injector (145 @ 3.0 bar), then 980 -> KRKATE falls by 145/980
            openStep(CalibrationStepId.INJECTORS)
            showInjectorsView("port")
            onNodeWithTag("med17-injector-flow").assertTextContains("145.0")
            onNodeWithTag("med17-injector-rated-pressure").assertTextContains("3.0")
            typeInjectorField("med17-e0-density", "0.755")
            fun shownE0() = writeBandAfter("med17-port-write-band").first().toDouble()
            val shownAt145 = shownE0()
            typeInjectorField("med17-injector-flow", "980")
            // 1.2929 x 0.496 / (100 x (1/60000) x 14.7 x 980 x 0.755) = 0.035376 ms/%
            assertEquals(0.035376, shownE0(), 1e-4, "980 cc/min gasoline KRKATE_PFI")
            assertEquals(145.0 / 980.0, shownE0() / shownAt145, 1e-4, "KRKATE_PFI falls by 145/980")

            // 2. Fuel Trim: real 2026-03-22 + 2025-01-21 DS1 logs -> 63/63 atomic bulk apply verifying Z-only disk bytes
            openStep(CalibrationStepId.FUEL_TRIM)
            val imp = importOnTool(chooser, listOf(log2026, log2025))
            assertTrue(imp.any { it.startsWith("Imported ") })
            awaitTag("fuel-trim-status", 60_000L) { it.startsWith("✓ Loaded 2 file(s)") }
            val trimTables = FuelTrimBulkApply.enumerateRkwTables(projectFixture!!.tables)
            keepFuelTrimFileAxes(trimTables)
            tickAllFuelTrimTables()
            awaitFuelTrimWrite()
            onNode(fuelTrimWriteButton("Write 63 tables to Rev. 1")).assertExists()
            val rkw63Ranges = trimTables.map { zByteRange(it.tableDefinition) }
            val beforeFt = r1.readBytes()
            writeFuelTrim(63)
            val afterFt = r1.readBytes()
            assertChangedInside("DAZA 63/63 rk_w bulk apply", beforeFt, afterFt, rkw63Ranges, requireAllRangesChanged = true)

            // 3. KFLMIOP Native MED17 PLSOL applied from loaded revision logs (`kfmiop-apply-log-plsol`) ->
            //    verify actual `kfmiop-output_cell_*` Boost grid peaks at 5200 mbar without 5186 offset
            openStep(CalibrationStepId.TORQUE_TIMING, "KFLMIOP")
            waitForTag("kfmiop-apply-log-plsol")
            onNodeWithTag("kfmiop-apply-log-plsol").performScrollTo().performClick()
            waitForIdle()
            onNodeWithTag("kfmiop-target-map-pressure").performTextReplacement("5200")
            onNodeWithTag("kfmiop-target-boost-pressure").performTextReplacement("5200")
            waitForIdle()
            openView("Charts")
            onNode(hasText("mbar abs") and hasClickAction()).performClick()
            waitForIdle()

            val kfmiopMap = projectFixture!!.findMap(CalibrationMapSlot.KFMIOP)!!.second
            val outputCells = buildList {
                for (r in kfmiopMap.yAxis.indices) {
                    val v = tagText("kfmiop-output-cell-$r-${kfmiopMap.xAxis.lastIndex}").toDoubleOrNull()
                    if (v != null) add(v)
                }
            }
            assertTrue(outputCells.isNotEmpty(), "Must read kfmiop-output Boost grid top-column cells")
            val peakMbar = outputCells.max()
            assertTrue(
                abs(peakMbar - 5200.0) <= 0.5,
                "Log-derived Native MED17 PLSOL KFLMIOP Boost grid must peak at 5200 mbar, got $peakMbar"
            )
            assertFalse(
                outputCells.any { it in 5184.0..5188.0 },
                "Log-derived Native MED17 PLSOL KFLMIOP Boost grid must NOT show 5186 mbar offset: $outputCells"
            )
            assertContentEquals(stockBytes, r0.readBytes(), "R0 must remain untouched")
        }
    }
}

package replay

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.ClipboardManager
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.SkikoComposeUiTest
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.hasAnyDescendant
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isToggleable
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.text.AnnotatedString
import data.model.EcuPlatform
import data.parser.bin.BinParser
import data.parser.xdf.TableDefinition
import data.parser.xdf.XdfParser
import data.project.ProjectStore
import data.writer.BinWriter
import domain.math.map.Map3d
import domain.model.fueltrim.FuelTrimAnalyzer
import domain.model.fueltrim.FuelTrimBulkApply
import domain.model.fueltrim.FuelTrimSettings
import domain.model.fueltrim.RkwTableWithData
import domain.model.kfmiop.Kfmiop
import domain.model.rlsol.Rlsol
import domain.port.CalibrationMapSlot
import ecu.api.MapWriteTargetPolicy.CalibrationMapFamily
import ecu.registry.EcuModules
import org.junit.jupiter.api.Tag
import replay.AxisRescalerKfzwSession.tagText
import replay.ComposeInteractions.editCell
import replay.RevisionLogsInteractions.importOnTool
import replay.TunerSession404e.allTexts
import replay.TunerSession404e.clickWrite
import replay.TunerSession404e.confirm
import replay.TunerSession404e.textUnder
import support.PrivateTestData
import support.RequiresPrivateTestData
import support.TestCarFixture
import ui.screens.axisrescaler.AxisRescalerScreen
import ui.screens.axisrescaler.InMemoryClipboard
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileInputStream
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.Duration.Companion.minutes
import support.runReplayUiTest

/**
 * Dedicated end-to-end regression suite covering every scenario reported in Balazs's
 * MED17 RS3 tuning feedback:
 *
 *  1. Fuel Trim Bulk Apply across ALL rk_w tables (63/63 on 404A/404E/404G/404J, 3/3 on
 *     404H/404L) and ALL 22 real MED17 stock + OTS Stage 1 / 2 / 2X / 3 / 4 BINs — zero
 *     round-trip validation failures, atomic all-or-nothing commit, exact byte verification,
 *     idempotent re-apply, and zero half-written BIN on out-of-range overflow.
 *  2. Fuel Trim "Outlier tolerance (±%)" (formerly "Max std deviation"): default 5% MUST
 *     deliver full 15–20% pulls even with realistic ±6–8% sample scatter (never capping at 5%
 *     or dropping cells to 0%), and raising to 25% must remain consistent without crashing.
 *  3. KFLMIOP 5200 mbar scaling: must scale to 5200 mbar (NEVER 5186 mbar offset!) on the
 *     Boost tab AND read back 5200 / 5200 in Current (Analyzed) after writing.
 *  4. KFLMIOP → KFLMIRL transfer: calculated KFLMIOP transfers to KFLMIRL BOTH before writing
 *     KFLMIOP (including edited RPM 9000) AND after writing KFLMIOP; KFLMIOP, KFLMIRL, and
 *     KFZW all write cleanly across every MED17 variant & OTS tune (zero "Write failed").
 *  5. Axis Rescaler stepping beyond original axis values: multi-column extension on real
 *     404E MAIN ignition map (320, 400, 475% load) AND monotonically increasing KFLMIRL-style
 *     table where default CLAMP holds edges, bounded extrapolation steps interior rows while
 *     protecting global bounds, and unchecked "Cap to source min/max" steps every column
 *     monotonically past the original axis instead of repeating the last value on all squares.
 */
@OptIn(ExperimentalTestApi::class)
@Tag("replay")
@RequiresPrivateTestData
class Med17BalazsFeedbackReplayTest : ProjectReplayTest() {

    private companion object {
        val WINDOW = Size(1800f, 2400f)

        const val XDF_404E = "example/med17/404E/404E_normal.xdf"
        const val BIN_404E_STOCK = "example/med17/404E/MED17_1_62_STOCK.bin"
        const val BIN_404E_STAGE1 = "example/med17/404E/ots/ots-stage-1.bin"
        const val BIN_404E_STAGE2 = "example/med17/404E/ots/ots-stage-2-980cc.bin"
        const val BIN_404E_STAGE3 = "example/med17/404E/ots/ots-stage-3-alpha.bin"
        const val BIN_404E_STAGE4 = "example/med17/404E/ots/ots-stage-4-alpha.bin"

        val ALL_MED17_CORPUS: List<Triple<String, String, Int>> = listOf(
            // (xdfRelPath, binRelPath, expectedRkwTableCount)
            Triple("example/med17/404A/404A_normal.xdf", "example/med17/404A/MED17_1_62_STOCK.bin", 63),
            Triple("example/med17/404A/404A_normal.xdf", "example/med17/404A/ots/ots-stage-2-850cc.bin", 63),
            Triple("example/med17/404A/404A_normal.xdf", "example/med17/404A/ots/ots-stage-2-980cc.bin", 63),
            Triple("example/med17/404A/404A_normal.xdf", "example/med17/404A/ots/ots-stage-2x-980cc.bin", 63),
            Triple(XDF_404E, BIN_404E_STOCK, 63),
            Triple(XDF_404E, BIN_404E_STAGE1, 63),
            Triple(XDF_404E, "example/med17/404E/ots/ots-stage-2.bin", 63),
            Triple(XDF_404E, "example/med17/404E/ots/ots-stage-2-850cc.bin", 63),
            Triple(XDF_404E, BIN_404E_STAGE2, 63),
            Triple(XDF_404E, "example/med17/404E/ots/ots-stage-2x-850cc.bin", 63),
            Triple(XDF_404E, "example/med17/404E/ots/ots-stage-2x-980cc.bin", 63),
            Triple(XDF_404E, BIN_404E_STAGE3, 63),
            Triple(XDF_404E, BIN_404E_STAGE4, 63),
            Triple("example/med17/404G/404G_normal.xdf", "example/med17/404G/MED17_1_62_STOCK.bin", 63),
            Triple("example/med17/404H/404H_normal.xdf", "example/med17/404H/MED17_1_62_STOCK.bin", 3),
            Triple("example/med17/404H/404H_normal.xdf", "example/med17/404H/ots/ots-stage-2x-980cc.bin", 3),
            Triple("example/med17/404J/404J_normal.xdf", "example/med17/404J/MED17_1_62_STOCK.bin", 63),
            Triple("example/med17/404J/404J_normal.xdf", "example/med17/404J/ots/ots-stage-2-980cc.bin", 63),
            Triple("example/med17/404J/404J_normal.xdf", "example/med17/404J/ots/ots-stage-2x-980cc.bin", 63),
            Triple("example/med17/404L/404L_normal.xdf", "example/med17/404L/MED17_1_62_8S0907404L__0001_STOCK.bin", 3),
            Triple("example/med17/404L/404L_normal.xdf", "example/med17/404L/ots/ots-stage-2.bin", 3),
            Triple("example/med17/404L/404L_normal.xdf", "example/med17/404L/ots/ots-stage-2x-980cc.bin", 3),
        )
    }

    private fun draftBin(store: ProjectStore, carId: String, number: Int): File =
        File(File(store.carDir(carId), "draft"), "R$number.bin")

    private fun u16(bytes: ByteArray, offset: Int): Int =
        (bytes[offset].toInt() and 0xFF) or ((bytes[offset + 1].toInt() and 0xFF) shl 8)

    private fun prepareCarFiles(xdfRel: String, binRel: String, prefix: String): File {
        val dir = tempDir(prefix)
        val xdf = PrivateTestData.file(xdfRel)
        val bin = PrivateTestData.file(binRel)
        xdf.copyTo(File(dir, xdf.name))
        return bin.copyTo(File(dir, bin.name))
    }

    private fun SkikoComposeUiTest.awaitMapParsed(predicate: (List<Pair<TableDefinition, Map3d>>) -> Boolean) {
        waitUntil(timeoutMillis = WAIT_MS) { predicate(projectFixture!!.tables) }
        waitForIdle()
    }

    // ── 1. Fuel Trim: default 5% outlier tolerance pulls full 15-20% (not capped at 5%) +
    //       63/63 atomic bulk apply with zero round-trip failures + overflow refusal atomicity ──

    private fun highPullLog(): File {
        // Build a realistic warm closed-loop DS1 log with large rich pulls (-18% at 2400 rpm / 60% load,
        // -15% at 3200 rpm / 80% load) AND realistic sample scatter (sigma ~6.7% > 5.0%!).
        // Under the old "Max std deviation = 5%" reject rule, these cells were dropped to 0% until
        // the user raised Max std deviation to 25%. Under Huber weighted-median (Bug #6), default 5%
        // MUST still deliver the full -15%..-18% correction!
        val logDir = tempDir("mxt-balazs-ft-logs")
        val highPullSamples = listOf(
            // (rpm, load, list of STFT factors centered around 0.82 -> -18% with wide scatter sigma ~6.5%)
            Triple(2400.0, 60.0, listOf(0.73, 0.76, 0.79, 0.81, 0.82, 0.82, 0.83, 0.85, 0.88, 0.91)),
            // (rpm, load, centered around 0.85 -> -15% with scatter + 1 wild 1.05 transient outlier)
            Triple(3200.0, 80.0, listOf(0.80, 0.82, 0.84, 0.85, 0.85, 0.86, 0.88, 0.90, 1.05)),
            // (rpm, load, lean +16% pull at 4000 rpm / 100% load with scatter)
            Triple(4000.0, 100.0, listOf(1.08, 1.11, 1.14, 1.16, 1.16, 1.17, 1.19, 1.22, 1.25)),
        )
        return File(logDir, "high_pull_noisy.csv").apply {
            val sb = StringBuilder()
            sb.appendLine("DS1 firmware:test,MED17")
            sb.appendLine("Time(s),Eng spd(nmot_w) (1/min),Load rel(rl_w) (%),Lambda STFT(frm_w) (-),FT LT(fra_w) (-),Temp coolant(tmot) (C),Lambda ctrl(B_lr) (-),Lambda setpoint(lamsbg_w) (-),Rel fuel mass(rk_w) (%),Add adap(rka_w) (%)")
            var t = 0.0
            for ((rpm, load, stfts) in highPullSamples) {
                // 3 seconds of warm closed-loop settle before each cluster (B_lr rising edge settles in 2 s)
                for (s in 0 until 4) {
                    sb.appendLine("${"%.1f".format(java.util.Locale.ROOT, t)},$rpm,$load,${stfts[0]},1.00,90.0,1,1.00,40.0,0.0")
                    t += 1.0
                }
                for (stft in stfts) {
                    sb.appendLine("${"%.1f".format(java.util.Locale.ROOT, t)},$rpm,$load,$stft,1.00,90.0,1,1.00,40.0,0.0")
                    t += 0.2
                }
                t += 5.0
            }
            writeText(sb.toString())
        }
    }

    private val nativeNames = (1..3).map { "Rel fuel mass fac inj type corr HO$it" }.toSet()

    private fun switchNames(index: Int) = nativeNames.flatMap {
        listOf("$it Gasoline $index", "$it Ethanol $index")
    }.toSet()

    @Test
    fun quickSelectMatchesExactNativeAndSwitchedTargetsAcrossAllSixDefinitions() {
        val policy = EcuModules.forPlatform(EcuPlatform.MED17).writeTargetPolicy
        val variants = ALL_MED17_CORPUS.distinctBy { it.first }
        assertEquals(6, variants.size)
        for ((xdf, bin, count) in variants) {
            val definitions = PrivateTestData.file(xdf).inputStream().use { XdfParser.parseToList(it).second }
            val maps = PrivateTestData.file(bin).inputStream().use { BinParser.parseToList(it, definitions) }
            val tables = FuelTrimBulkApply.enumerateRkwTables(maps)
            val expectedSlots = if (count == 63) (0..9).flatMap(::switchNames).toSet() else emptySet()
            val catalog = policy.discoverTargets(CalibrationMapFamily.RKW_TRIM, maps)
            assertEquals(count, tables.size, xdf)
            assertEquals(nativeNames, catalog.nativeTables.map { it.first.tableName }.toSet(), xdf)
            assertEquals(expectedSlots, (catalog.gasolineSlots + catalog.ethanolSlots).map { it.definition.tableName }.toSet(), xdf)
            assertEquals(nativeNames, FuelTrimBulkApply.selectByMapSwitch(tables, false), xdf)
            assertEquals(expectedSlots, FuelTrimBulkApply.selectByMapSwitch(tables, true), xdf)
            for (index in 0..9) {
                val expected = if (count == 63) switchNames(index) else emptySet()
                assertEquals(expected, FuelTrimBulkApply.selectByMapSwitchIndex(tables, index), "$xdf switch $index")
            }
        }
    }

    private fun withBulkDraft(
        xdf: String = XDF_404E,
        bin: String = BIN_404E_STAGE2,
        seedOverflow: Boolean = false,
        checkDraft: SkikoComposeUiTest.(File, List<RkwTableWithData>) -> Unit
    ) {
        val stock = prepareCarFiles(xdf, bin, "mxt-bulk-car")
        val definitions = PrivateTestData.file(xdf).inputStream().use { XdfParser.parseToList(it).second }
        val tables = stock.inputStream().use { FuelTrimBulkApply.enumerateRkwTables(BinParser.parseToList(it, definitions)) }
        if (seedOverflow) {
            // One non-primary 16x16 table near the u16 limit. The positive correction overflows it.
            val z = tables.last().tableDefinition.zAxis
            assertEquals(16, z.sizeBits)
            val bytes = stock.readBytes()
            for (offset in z.address until z.address + 512 step 2) {
                bytes[offset] = 0
                bytes[offset + 1] = 0xfa.toByte()
            }
            stock.writeBytes(bytes)
        }
        val original = stock.readBytes()
        val log = highPullLog()
        val store = firstStart(tempDir("mxt-bulk-store"))
        val chooser = FakeFileChooser()
        app(chooser, window = WINDOW) {
            addCustomer("Bulk corrections")
            val car = createCar(chooser, stock, "RS3", chooseProfileOption = if (xdf == XDF_404E) 0 else null)
            openSection("Calibration")
            awaitMapParsed { FuelTrimBulkApply.enumerateRkwTables(it).size == tables.size }
            click("draft-create")
            waitForTag("draft-banner")
            val draft = draftBin(store, car.id, 1)
            waitUntil(timeoutMillis = WAIT_MS) { ReplayHarness.mapSource()?.value?.canonicalFile == draft.canonicalFile }
            openTab("Fuel Trim")
            val imported = importOnTool(chooser, listOf(log))
            assertTrue(imported.any { it.startsWith("Imported ") }, imported.toString())
            awaitTag("fuel-trim-status", 60_000L) { it.startsWith("✓ Loaded 1 file(s)") }
            onNodeWithText("Show (", substring = true).performScrollTo().performClick()
            waitForIdle()
            assertTrue(original.contentEquals(draft.readBytes()), "Initial draft differs from input")
            checkDraft(draft, tables)
            assertTrue(original.contentEquals(store.revisionBin(car.id, 0).readBytes()), "R0 must stay immutable")
        }
    }

    @Test
    fun quickSelectMapSwitchChangesOnlyTheSixtySwitchedTables() = withBulkDraft { draft, tables ->
        val before = draft.readBytes()
        onNodeWithText("Select All").performScrollTo().performClick()
        onNodeWithTag("fuel-trim-bulk-apply").assertTextEquals("Apply to Selected (0) to R1 draft")
        onNodeWithText("All MAP Switch").performScrollTo().performClick()
        onNodeWithTag("fuel-trim-bulk-apply").performScrollTo().performClick()
        awaitTag("fuel-trim-bulk-status", 120_000L) { it.startsWith("✓") || it.startsWith("⚠") }
        val after = draft.readBytes()
        val switched = (0..9).flatMap(::switchNames).toSet()
        val selected = tables.filter { it.tableDefinition.tableName in switched }
        assertEquals(60, selected.size)
        // Restore only the expected Z blocks in memory. Every other byte must still match.
        for (table in selected) {
            val start = table.tableDefinition.zAxis.address
            assertTrue((start until start + 512).any { after[it] != before[it] }, table.tableDefinition.tableName)
            before.copyInto(after, start, start, start + 512)
        }
        assertTrue(before.contentEquals(after), "A native table or unrelated byte changed")
        assertEquals("✓ Applied corrections to 60 table(s)", tagText("fuel-trim-bulk-status"))
    }

    @Test
    fun nativeOnlyDraftDoesNotOfferMapSwitchTargets() {
        val (xdf, bin) = ALL_MED17_CORPUS.first { it.first.contains("/404H/") }
        withBulkDraft(xdf, bin) { _, _ ->
            onNodeWithText("All MAP Switch").assertDoesNotExist()
            onNodeWithTag("fuel-trim-select-mode-active-switch").assertDoesNotExist()
            onNodeWithText("All Native").performScrollTo().performClick()
            onNodeWithTag("fuel-trim-bulk-apply").assertTextEquals("Apply to Selected (0) to R1 draft")
        }
    }

    @Test
    fun rejectedBulkApplyLeavesAllSixtyThreeTablesUntouched() = withBulkDraft(seedOverflow = true) { draft, tables ->
        val before = draft.readBytes()
        onNodeWithTag("fuel-trim-bulk-apply").performScrollTo()
            .assertTextEquals("Apply to Selected (63) to R1 draft").performClick()
        awaitTag("fuel-trim-bulk-status", 120_000L) { it.startsWith("✓") || it.startsWith("⚠") }
        val status = tagText("fuel-trim-bulk-status")
        assertTrue(status.startsWith("⚠ 0 succeeded, 1 failed"), status)
        assertTrue(tables.last().metadata.displayLabel in status, status)
        assertTrue(before.contentEquals(draft.readBytes()), "Diagnosing one bad target must not write the other 62")
    }

    @Test
    fun `Fuel Trim pulls full 18 percent at default 5 percent outlier tolerance, bulk-applies all 63 tables atomically, and stays atomic on overflow`() {
        val highPullLog = highPullLog()
        val stockBin = prepareCarFiles(XDF_404E, BIN_404E_STAGE2, "mxt-balazs-ft-car")
        val stockBytes = stockBin.readBytes()
        val storeRoot = tempDir("mxt-balazs-ft-store")
        val store = firstStart(storeRoot)
        val chooser = FakeFileChooser()

        app(chooser, window = WINDOW) {
            addCustomer("Balazs FuelTrim")
            val car = createCar(chooser, stockBin, "RS3 Stage 2 980cc", chooseProfileOption = 0)
            openSection("Calibration")
            awaitMapParsed { FuelTrimBulkApply.enumerateRkwTables(it).size == 63 }
            click("draft-create")
            waitForTag("draft-banner")
            val r1 = draftBin(store, car.id, 1)
            val r0 = store.revisionBin(car.id, 0)
            waitUntil(timeoutMillis = WAIT_MS) { ReplayHarness.mapSource()?.value?.canonicalFile == r1.canonicalFile }

            openTab("Fuel Trim")
            val imp = importOnTool(chooser, listOf(highPullLog))
            assertTrue(imp.any { it.startsWith("Imported ") }, "High-pull DS1 log must import: $imp")
            awaitTag("fuel-trim-status", 60_000L) { it.startsWith("✓ Loaded 1 file(s)") }

            // Verify at DEFAULT outlier tolerance = 5.0% (NOT 25%!), large -18%, -15%, +16% corrections ARE produced!
            val statusAt5 = tagText("fuel-trim-status")
            assertTrue("bins with corrections" in statusAt5, "Default 5% outlier tolerance must produce corrections: '$statusAt5'")

            // Open Analysis Settings -> verify explicit non-cap hint is visible and test 5% vs 25%
            onNodeWithText("Analysis Settings").performScrollTo().performClick()
            waitForIdle()
            assertTrue(exists("fuel-trim-outlier-hint"), "Must show non-cap explanation under Outlier tolerance")
            assertTrue(
                "does not cap correction size" in tagText("fuel-trim-outlier-hint"),
                "Hint must clarify outlier tolerance is not a correction cap"
            )

            // Read corrections from the displayed Change grid at default 5%: must see full ~-20% pull & ~+13.5% add
            // (UI renders Unicode minus '−' U+2212; NEVER capped at 5% and NEVER dropped to 0%!)
            click("fuel-trim-view-change")
            waitForIdle()
            val textsAt5 = allTexts()
            val pctValues = textsAt5.mapNotNull { t ->
                val cleaned = t.replace("\u2212", "-").replace("%", "").trim()
                cleaned.toDoubleOrNull()
            }
            assertTrue(
                pctValues.any { it <= -14.0 },
                "Default 5% outlier tolerance must deliver full -15%..-20% pull (NOT capped at 5%!): $pctValues"
            )
            assertTrue(
                pctValues.any { it >= 12.0 },
                "Default 5% outlier tolerance must deliver full +13%..+16% add (NOT capped at 5%!): $pctValues"
            )

            // Raise Outlier tolerance to 25% and Apply Settings -> must succeed cleanly too
            onNodeWithTag("fuel-trim-max-stddev").performScrollTo().performTextReplacement("25.0")
            onNodeWithTag("fuel-trim-apply-settings").performScrollTo().performClick()
            waitForIdle()
            awaitTag("fuel-trim-status", 30_000L) { it.startsWith("Reanalyzed") && "bins with corrections" in it }

            // Reset back to default 5.0% and Bulk Apply to ALL 63 rk_w tables!
            onNodeWithTag("fuel-trim-max-stddev").performScrollTo().performTextReplacement("5.0")
            onNodeWithTag("fuel-trim-apply-settings").performScrollTo().performClick()
            waitForIdle()
            awaitTag("fuel-trim-status", 30_000L) { it.startsWith("Reanalyzed") && "bins with corrections" in it }

            val rkwTables = FuelTrimBulkApply.enumerateRkwTables(projectFixture!!.tables)
            assertEquals(63, rkwTables.size, "404E Stage 2 must enumerate all 63 rk_w tables")

            onNodeWithText("Show (", substring = true).performScrollTo().performClick()
            waitForIdle()
            onNodeWithTag("fuel-trim-bulk-apply").performScrollTo()
                .assertTextEquals("Apply to Selected (63) to R1 draft")
            onNodeWithTag("fuel-trim-bulk-apply").performClick()
            awaitTag("fuel-trim-bulk-status", 120_000L) { it.startsWith("✓") || it.startsWith("⚠") }
            assertEquals(
                "✓ Applied corrections to 63 table(s)",
                tagText("fuel-trim-bulk-status"),
                "ALL 63 rk_w tables must succeed with ZERO round-trip failures!"
            )

            val afterFirst = r1.readBytes()
            val rkwZRanges = rkwTables.map { it.tableDefinition.zAxis.address until it.tableDefinition.zAxis.address + 512 }
            val outsideChanges = afterFirst.indices.filter { off ->
                afterFirst[off] != stockBytes[off] && rkwZRanges.none { off in it }
            }
            assertTrue(outsideChanges.isEmpty(), "Bulk apply must ONLY touch the 63 rk_w z-tables, leaked at $outsideChanges")

            // Verify every single one of the 63 rk_w tables actually received non-zero byte changes!
            val changedTables = rkwTables.count { t ->
                val z = t.tableDefinition.zAxis.address
                (z until z + 512).any { afterFirst[it] != stockBytes[it] }
            }
            assertEquals(63, changedTables, "All 63 rk_w tables on disk must be updated")

            // Idempotency: applying the exact same logs a second time must produce byte-identical output!
            onNodeWithTag("fuel-trim-bulk-apply").performClick()
            awaitTag("fuel-trim-bulk-status", 120_000L) { it.startsWith("✓") || it.startsWith("⚠") }
            assertEquals("✓ Applied corrections to 63 table(s)", tagText("fuel-trim-bulk-status"))
            assertContentEquals(afterFirst, r1.readBytes(), "Second bulk apply must be byte-identical (no compounding)")
            assertContentEquals(stockBytes, r0.readBytes(), "R0.bin must stay completely untouched")
        }
    }

    // ── 2. Cross-Corpus Sweep: ALL 22 real MED17 Stock + OTS Stage 1/2/2X/3/4 BINs bulk-apply 100% cleanly ──

    @Test
    fun `atomic Fuel Trim bulk apply succeeds on 100 percent of rk_w tables across all 22 real MED17 stock and OTS Stage 1-4 BINs`() {
        val failures = mutableListOf<String>()
        val scratchDir = tempDir("mxt-balazs-22-bins")

        // Realistic large trims (-18% rich pull, +15% lean add) matching Balazs's 10-20% adjustments
        val rpmBins = doubleArrayOf(800.0, 1600.0, 2400.0, 3200.0, 4000.0, 5000.0)
        val loadBins = doubleArrayOf(20.0, 50.0, 80.0, 110.0, 140.0, 180.0)
        val corrections = Array(rpmBins.size) { r ->
            DoubleArray(loadBins.size) { c -> if ((r + c) % 2 == 0) -18.0 else +15.0 }
        }

        val xdfCache = mutableMapOf<String, List<TableDefinition>>()
        for ((idx, entry) in ALL_MED17_CORPUS.withIndex()) {
            val (xdfRel, binRel, expectedCount) = entry
            try {
                val xdf = PrivateTestData.file(xdfRel)
                val defs = xdfCache.getOrPut(xdfRel) { XdfParser.parseToList(FileInputStream(xdf)).second }
                val srcBin = PrivateTestData.file(binRel)
                val tmpBin = srcBin.copyTo(File(scratchDir, "${idx}_${srcBin.name}"))
                val before = tmpBin.readBytes()

                val parsed = BinParser.parseToList(ByteArrayInputStream(before), defs)
                val rkwTables = FuelTrimBulkApply.enumerateRkwTables(parsed)
                assertEquals(expectedCount, rkwTables.size, "$binRel: expected $expectedCount rk_w tables")

                val batch = rkwTables.map { t ->
                    val corrected = FuelTrimBulkApply.applyCorrections(t.map, corrections, rpmBins, loadBins)
                    t.tableDefinition to Map3d(emptyArray(), emptyArray(), corrected.zAxis)
                }
                BinWriter.writeBatch(tmpBin, batch)

                val after = tmpBin.readBytes()
                val zRanges = rkwTables.map { t ->
                    val z = t.tableDefinition.zAxis
                    val nBytes = maxOf(z.rowCount, 1) * maxOf(z.columnCount, 1) * (z.sizeBits / 8)
                    z.address until z.address + nBytes
                }
                val leaked = after.indices.firstOrNull { off -> after[off] != before[off] && zRanges.none { off in it } }
                if (leaked != null) error("modified byte outside rk_w z-regions at 0x${leaked.toString(16)}")

                // Verify EVERY table changed and round-tripped cleanly!
                for ((t, req) in rkwTables.zip(batch.map { it.second })) {
                    val z = t.tableDefinition.zAxis.address
                    val changed = (z until z + 512).any { after[it] != before[it] }
                    if (!changed) error("table '${t.tableDefinition.tableName}' had zero bytes changed")
                    // Spot check cell (0,0) independently against raw u16 scaling (1/32768)
                    val expectedWord = (req.zAxis[0][0] * 32768.0).roundToInt().coerceIn(0, 65535)
                    val actualWord = u16(after, z)
                    if (abs(actualWord - expectedWord) > 1) {
                        error("table '${t.tableDefinition.tableName}' z[0][0] raw $actualWord != $expectedWord")
                    }
                }
            } catch (e: Throwable) {
                failures += "$binRel ($xdfRel): ${e.message ?: e}"
            }
        }
        assertTrue(failures.isEmpty(), "${failures.size}/${ALL_MED17_CORPUS.size} MED17 BINs failed bulk apply:\n${failures.joinToString("\n")}")

        // Overflow atomicity check: corrupt 1 cell of 1 table to 1.95 -> +15% = 2.2425 (> 1.999969 max)!
        // Atomic writeBatch MUST refuse cleanly and leave ALL 63 tables in tmpBin byte-identical!
        val defs404e = xdfCache.getValue(XDF_404E)
        val overflowBin = PrivateTestData.file(BIN_404E_STOCK).copyTo(File(scratchDir, "overflow_check.bin"))
        val parsed = BinParser.parseToList(ByteArrayInputStream(overflowBin.readBytes()), defs404e)
        val rkw63 = FuelTrimBulkApply.enumerateRkwTables(parsed)
        val raw = overflowBin.readBytes()
        val highAddr = rkw63[10].tableDefinition.zAxis.address // put 0xFA00 (~1.953) in table #10 cell (0,0)
        raw[highAddr] = 0x00
        raw[highAddr + 1] = 0xFA.toByte()
        overflowBin.writeBytes(raw)
        val snapshotBeforeRefusal = overflowBin.readBytes()
        val reparsed = BinParser.parseToList(ByteArrayInputStream(snapshotBeforeRefusal), defs404e)
        val rkw63High = FuelTrimBulkApply.enumerateRkwTables(reparsed)
        val overflowBatch = rkw63High.map { t ->
            val posOnly = Array(rpmBins.size) { DoubleArray(loadBins.size) { +15.0 } }
            val corrected = FuelTrimBulkApply.applyCorrections(t.map, posOnly, rpmBins, loadBins)
            t.tableDefinition to Map3d(emptyArray(), emptyArray(), corrected.zAxis)
        }
        val err = runCatching { BinWriter.writeBatch(overflowBin, overflowBatch) }.exceptionOrNull()
        assertTrue(err != null, "Overflowing rk_w cell (> 1.999969) must be refused by BinWriter.writeBatch")
        assertTrue(
            rkw63High[10].tableDefinition.tableName in (err.message ?: ""),
            "Refusal must name the offending rk_w table: ${err.message}"
        )
        assertContentEquals(
            snapshotBeforeRefusal, overflowBin.readBytes(),
            "Atomic batch refusal must leave ALL 63 rk_w tables byte-identical on disk (no half-written BIN!)"
        )
    }

    // ── 3. KFLMIOP 5200 mbar (NO 5186 offset!) + KFLMIOP -> KFLMIRL transfer (pre-write & post-write) + KFZW write ──

    @Test
    fun `KFLMIOP scales accurately to 5200 mbar without 5186 offset, transfers to KFLMIRL both pre-write and post-write, and writes KFLMIOP, KFLMIRL, and KFZW cleanly`() {
        // Independent math invariant check: Rlsol(5200) -> Plsol must equal 5200.0 mbar (NEVER 5186!)
        val loadAt5200 = Rlsol.rlsol(Kfmiop.AMBIENT_PRESSURE_MBAR, 5200.0, 0.0, 96.0, 0.106, 5200.0)
        val pressureBack = Kfmiop.loadToPressure(loadAt5200)
        assertEquals(5200.0, pressureBack, 1e-6, "Rlsol -> Plsol round-trip at 5200 mbar must be exact 5200.0 (no 5186 offset!)")

        val stockBin = prepareCarFiles(XDF_404E, BIN_404E_STOCK, "mxt-balazs-5200-car")
        val stockBytes = stockBin.readBytes()
        val storeRoot = tempDir("mxt-balazs-5200-store")
        val store = firstStart(storeRoot)
        val chooser = FakeFileChooser()

        lateinit var carId: String
        lateinit var finishedBytes: ByteArray

        app(chooser, window = WINDOW) {
            addCustomer("Balazs 5200")
            val car = createCar(chooser, stockBin, "RS3 5200 mbar", chooseProfileOption = 0)
            carId = car.id
            openSection("Calibration")
            awaitMapParsed {
                projectFixture!!.findMap(CalibrationMapSlot.KFMIOP) != null &&
                    projectFixture!!.findMap(CalibrationMapSlot.KFMIRL) != null &&
                    projectFixture!!.findMap(CalibrationMapSlot.KFZW) != null
            }
            click("draft-create")
            waitForTag("draft-banner")
            val r1 = draftBin(store, carId, 1)
            val r0 = store.revisionBin(carId, 0)
            waitUntil(timeoutMillis = WAIT_MS) { ReplayHarness.mapSource()?.value?.canonicalFile == r1.canonicalFile }

            // A. KFLMIOP: input 5200 MAP / 5200 Boost + RPM 9000 (BEFORE writing!)
            openTab("KFLMIOP")
            waitForTag("kfmiop-output-y_cell_0_15")
            onNodeWithTag("kfmiop-target-map-pressure").performTextReplacement("5200")
            onNodeWithTag("kfmiop-target-boost-pressure").performTextReplacement("5200")
            waitForIdle()

            // Verify Boost tab in mbar abs scales to 5200 mbar (NOT 5186!)
            onNode(hasText("Boost") and hasClickAction()).performClick()
            waitForIdle()
            onNode(hasText("mbar abs") and hasClickAction()).performClick()
            waitForIdle()
            val boostTexts = allTexts()
            assertTrue(
                boostTexts.any { it.toDoubleOrNull()?.let { v -> abs(v - 5200.0) <= 0.5 } == true },
                "KFLMIOP Boost tab (mbar abs) must reach 5200 mbar, NOT 5186: max=${boostTexts.mapNotNull { it.toDoubleOrNull() }.maxOrNull()}"
            )
            assertFalse(
                boostTexts.any { it.toDoubleOrNull()?.let { v -> v in 5184.0..5188.0 } == true },
                "KFLMIOP Boost tab must NOT show the old 5186 mbar offset!"
            )

            // Back to Torque tab, edit RPM 7000 -> 9000 (DO NOT write KFLMIOP yet!)
            onNode(hasText("Torque") and hasClickAction()).performClick()
            waitForIdle()
            editCell("kfmiop-output-y_cell_0_15", "9000")

            // B. Pre-write KFLMIOP -> KFLMIRL transfer: must work EVEN BEFORE KFLMIOP is written!
            openTab("KFLMIRL")
            waitForTag("kfmirl-use-kfmiop")
            assertEquals(
                "A calculated KFLMIOP result is available from the KFLMIOP tab.",
                textUnder("kfmirl-workspace-status")
            )
            onNodeWithTag("kfmirl-use-kfmiop").performClick()
            waitForIdle()
            assertEquals("Using calculated KFLMIOP output", textUnder("kfmirl-workspace-status"))
            // Verify BOTH the 5200-mbar load (~513.37% on 404E's 14th column, index 13) AND the edited 9000 RPM row transferred!
            val transferredXLast = tagText("kfmirl-input-x_cell_0_13").toDouble()
            assertEquals(loadAt5200, transferredXLast, 0.1, "Calculated 5200 mbar load axis must transfer to KFLMIRL")
            assertEquals(9000.0, tagText("kfmirl-output-y_cell_0_15").toDouble(), 0.5, "Edited 9000 RPM axis must transfer on Use in KFLMIRL")

            // Write KFLMIRL (pre-KFLMIOP-write) -> MUST succeed (zero "Write failed"!)
            clickWrite("kfmirl-write-button")
            confirm("Yes")
            assertTrue(textUnder("kfmirl-write-status").contains("Written successfully"), "Pre-write KFLMIRL write must succeed")

            // C. Now write KFLMIOP 5200/5200 + 9000 RPM -> wait for re-read -> Current (Analyzed) MUST read back 5200/5200!
            openTab("KFLMIOP")
            waitForTag("kfmiop-output-y_cell_0_15")
            onNodeWithTag("kfmiop-target-map-pressure").performTextReplacement("5200")
            onNodeWithTag("kfmiop-target-boost-pressure").performTextReplacement("5200")
            waitForIdle()
            editCell("kfmiop-output-y_cell_0_15", "9000")
            clickWrite("kfmiop-write-button")
            confirm("Yes")
            assertTrue(textUnder("kfmiop-write-status").contains("Written successfully"), "KFLMIOP 5200/5200 write must succeed")

            waitUntil(timeoutMillis = WAIT_MS) {
                onAllNodes(hasTestTag("kfmiop-current-map-pressure") and hasText("5200")).fetchSemanticsNodes().isNotEmpty() &&
                    onAllNodes(hasTestTag("kfmiop-current-boost-pressure") and hasText("5200")).fetchSemanticsNodes().isNotEmpty()
            }
            onNode(hasTestTag("kfmiop-current-map-pressure") and hasText("5200")).assertExists()
            onNode(hasTestTag("kfmiop-current-boost-pressure") and hasText("5200")).assertExists()

            // D. Post-write KFLMIOP -> KFLMIRL hand-off still works + KFLMIRL write succeeds
            openTab("KFLMIRL")
            waitForTag("kfmirl-use-kfmiop")
            onNodeWithTag("kfmirl-use-kfmiop").performClick()
            waitForIdle()
            clickWrite("kfmirl-write-button")
            confirm("Yes")
            assertTrue(textUnder("kfmirl-write-status").contains("Written successfully"), "Post-write KFLMIRL write must succeed")

            // E. KFZW write succeeds cleanly (with 475% load + 9000 RPM)
            openTab("KFZW")
            editCell("kfzw-input-x_cell_0_15", "475")
            editCell("kfzw-output-y_cell_0_19", "9000")
            clickWrite("kfzw-write-button")
            confirm("Write anyway")
            assertTrue(textUnder("kfzw-write-status").contains("Written successfully"), "KFZW write must succeed")

            // Finish R1 and verify R0 untouched
            click("draft-finish")
            waitForTag("draft-finish-name")
            typeInto("draft-finish-name", "Balazs 5200 Tune")
            click("draft-finish-confirm")
            waitForTag("draft-bar")
            finishedBytes = store.revisionBin(carId, 1).readBytes()
            assertContentEquals(stockBytes, r0.readBytes(), "R0 must stay byte-identical")
        }

        val restarted = restart(storeRoot)
        assertContentEquals(finishedBytes, restarted.revisionBin(carId, 1).readBytes(), "Finished R1 must persist across restart")
    }

    // ── 4. KFLMIOP / KFLMIRL / KFZW write sweep on OTS Stage 2 / Stage 3 / Stage 4 tunes ──

    @Test
    fun `KFLMIOP, KFLMIRL, and KFZW all write cleanly on 404E OTS Stage 2, Stage 3, and Stage 4 tunes with 5200 mbar readback`() {
        val otsBins = listOf(
            "Stage 2 980cc" to BIN_404E_STAGE2,
            "Stage 3 ALPHA" to BIN_404E_STAGE3,
            "Stage 4 ALPHA" to BIN_404E_STAGE4,
        )
        for ((label, binRel) in otsBins) {
            val stockBin = prepareCarFiles(XDF_404E, binRel, "mxt-balazs-${label.replace(' ', '-')}")
            val storeRoot = tempDir("mxt-balazs-ots-store-${label.replace(' ', '-')}")
            val store = firstStart(storeRoot)
            val chooser = FakeFileChooser()

            app(chooser, window = WINDOW) {
                addCustomer("Balazs $label")
                val car = createCar(chooser, stockBin, "RS3 $label", chooseProfileOption = 0)
                openSection("Calibration")
                awaitMapParsed {
                    projectFixture!!.findMap(CalibrationMapSlot.KFMIOP) != null &&
                        projectFixture!!.findMap(CalibrationMapSlot.KFMIRL) != null &&
                        projectFixture!!.findMap(CalibrationMapSlot.KFZW) != null
                }
                click("draft-create")
                waitForTag("draft-banner")
                val r1 = draftBin(store, car.id, 1)
                waitUntil(timeoutMillis = WAIT_MS) { ReplayHarness.mapSource()?.value?.canonicalFile == r1.canonicalFile }

                openTab("KFLMIOP")
                onNodeWithTag("kfmiop-target-map-pressure").performTextReplacement("5200")
                onNodeWithTag("kfmiop-target-boost-pressure").performTextReplacement("5200")
                waitForIdle()
                clickWrite("kfmiop-write-button")
                confirm("Yes")
                assertTrue(textUnder("kfmiop-write-status").contains("Written successfully"), "$label: KFLMIOP write failed: ${textUnder("kfmiop-write-status")}")
                waitUntil(timeoutMillis = WAIT_MS) {
                    onAllNodes(hasTestTag("kfmiop-current-map-pressure") and hasText("5200")).fetchSemanticsNodes().isNotEmpty() &&
                        onAllNodes(hasTestTag("kfmiop-current-boost-pressure") and hasText("5200")).fetchSemanticsNodes().isNotEmpty()
                }

                openTab("KFLMIRL")
                waitForTag("kfmirl-use-kfmiop")
                onNodeWithTag("kfmirl-use-kfmiop").performClick()
                waitForIdle()
                clickWrite("kfmirl-write-button")
                confirm("Yes")
                assertTrue(textUnder("kfmirl-write-status").contains("Written successfully"), "$label: KFLMIRL write failed: ${textUnder("kfmirl-write-status")}")

                openTab("KFZW")
                editCell("kfzw-input-x_cell_0_15", "475")
                editCell("kfzw-output-y_cell_0_19", "9000")
                clickWrite("kfzw-write-button")
                confirm("Write anyway")
                assertTrue(textUnder("kfzw-write-status").contains("Written successfully"), "$label: KFZW write failed: ${textUnder("kfzw-write-status")}")
            }
        }
    }

    // ── 5. Axis Rescaler: multi-column stepping beyond original axis (404E KFZW + monotonic load/torque map) ──

    @Test
    fun `Axis Rescaler steps cleanly across multiple beyond-range columns on 404E KFZW and monotonically increasing maps without repeating one flat value`() =
        TestCarFixture().use { fx ->
            runReplayUiTest(size = Size(1600f, 6000f), testTimeout = 5.minutes) {
                val clipboard = InMemoryClipboard()
                setContent {
                    fx.ProvideKoin {
                        CompositionLocalProvider(LocalClipboardManager provides clipboard) { AxisRescalerScreen() }
                    }
                }

            // Part A: Real 404E MAIN KFZW map extended across THREE columns beyond stock max 259.99%: 320, 400, 475!
            // Hand-derived from raw BIN bytes (x14=240.0, x15=259.9921875, slope=-0.03751465 deg/%):
            //   row 10 (4500 rpm): z[14]=5.25, z[15]=4.5  -> 320: 2.25,  400: -0.75,  475: -3.57
            //   row 19 (7000 rpm): z[14]=11.25, z[15]=10.5 -> 320: 8.25,  400: 5.25,   475: 2.43
            //   row 0  (600 rpm):  z[14]=-6.75, z[15]=-7.5 -> bounded: -7.5/-7.5/-7.5; unbounded: -9.75/-12.75/-15.57
            val xdf = PrivateTestData.file(XDF_404E)
            val bin = PrivateTestData.file(BIN_404E_STOCK)
            val defs = XdfParser.parseToList(FileInputStream(xdf)).second
            val zwDef = defs.single { it.tableName == "Ignition GDI ex cam control/std valve lift (MAIN)" }
            val zwMap = BinParser.parseToList(FileInputStream(bin), listOf(zwDef)).single().second

            val targetX = zwMap.xAxis.copyOf().also {
                it[13] = 320.0
                it[14] = 400.0
                it[15] = 475.0
            }
            pasteAndConfigureRescaler(clipboard, zwMap, targetX, zwMap.yAxis.copyOf())

            // 1. Default CLAMP: all 3 columns beyond 259.99 hold the exact edge value (honestly labeled "Clamped")
            onNodeWithTag("axis-rescale").performScrollTo().performClick()
            waitForIdle()
            onNodeWithTag("axis-output-map-cell-10-13").assertTextEquals("4.5")
            onNodeWithTag("axis-output-map-cell-10-14").assertTextEquals("4.5")
            onNodeWithTag("axis-output-map-cell-10-15").assertTextEquals("4.5")

            // 2. Toggle "Extrapolate linearly" ON (Cap to source min/max = checked -> LINEAR_BOUNDED):
            //    Row 10 & Row 19 MUST step smoothly across all 3 columns (NOT flat 4.5 / 10.5!),
            //    while Row 0 caps safely at source min (-7.5°).
            onNodeWithTag("axis-extrapolate-switch").performScrollTo().performClick()
            waitForIdle()
            onNodeWithTag("axis-rescale").performScrollTo().performClick()
            waitForIdle()
            onNodeWithTag("axis-output-map-cell-10-13").assertTextEquals("2.25")
            onNodeWithTag("axis-output-map-cell-10-14").assertTextEquals("-0.75")
            onNodeWithTag("axis-output-map-cell-10-15").assertTextEquals("-3.57")
            onNodeWithTag("axis-output-map-cell-19-13").assertTextEquals("8.25")
            onNodeWithTag("axis-output-map-cell-19-14").assertTextEquals("5.25")
            onNodeWithTag("axis-output-map-cell-19-15").assertTextEquals("2.43")
            onNodeWithTag("axis-output-map-cell-0-13").assertTextEquals("-7.5")
            onNodeWithTag("axis-output-map-cell-0-15").assertTextEquals("-7.5")

            // 3. Uncheck "Cap to source min/max" (LINEAR_UNBOUNDED):
            //    Even Row 0 (whose edge IS sourceMin = -7.5°) now steps continuously across all 3 columns!
            onNodeWithTag("axis-extrapolate-cap-checkbox").performScrollTo().performClick()
            waitForIdle()
            onNodeWithTag("axis-rescale").performScrollTo().performClick()
            waitForIdle()
            onNodeWithTag("axis-output-map-cell-0-13").assertTextEquals("-9.75")
            onNodeWithTag("axis-output-map-cell-0-14").assertTextEquals("-12.75")
            onNodeWithTag("axis-output-map-cell-0-15").assertTextEquals("-15.57")

            // Part B: Monotonically increasing map (like KFLMIRL/KFLDRL/boost target where top column == sourceMax):
            //   x = [50, 100, 150, 200], y = [2000, 5000]
            //   z = [[50, 100, 150, 200], [60, 120, 180, 240]] (sourceMax = 240)
            //   Extend x to [50, 100, 200, 250, 300, 350] (3 columns beyond 200!)
            val monotonicMap = Map3d(
                xAxis = arrayOf(50.0, 100.0, 150.0, 200.0),
                yAxis = arrayOf(2000.0, 5000.0),
                zAxis = arrayOf(
                    arrayOf(50.0, 100.0, 150.0, 200.0),
                    arrayOf(60.0, 120.0, 180.0, 240.0),
                )
            )
            val monoTargetX = arrayOf(50.0, 100.0, 200.0, 250.0, 300.0, 350.0)
            pasteAndConfigureRescaler(clipboard, monotonicMap, monoTargetX, arrayOf(2000.0, 5000.0))

            // With LINEAR_UNBOUNDED still active, every column MUST step up cleanly (NEVER repeating 240 on all squares!):
            //   row 0 (slope = 1.0): 200 -> 250 -> 300 -> 350
            //   row 1 (slope = 1.2): 240 -> 300 -> 360 -> 420
            onNodeWithTag("axis-rescale").performScrollTo().performClick()
            waitForIdle()
            onNodeWithTag("axis-output-map-cell-0-2").assertTextEquals("200")
            onNodeWithTag("axis-output-map-cell-0-3").assertTextEquals("250")
            onNodeWithTag("axis-output-map-cell-0-4").assertTextEquals("300")
            onNodeWithTag("axis-output-map-cell-0-5").assertTextEquals("350")
            onNodeWithTag("axis-output-map-cell-1-2").assertTextEquals("240")
            onNodeWithTag("axis-output-map-cell-1-3").assertTextEquals("300")
            onNodeWithTag("axis-output-map-cell-1-4").assertTextEquals("360")
            onNodeWithTag("axis-output-map-cell-1-5").assertTextEquals("420")

            // Copy to Clipboard must match the stepped unbounded values
            onNodeWithTag("axis-copy-output").performScrollTo().performClick()
            waitForIdle()
            val copiedRows = clipboard.getText()!!.text.lines().map { it.split("\t") }
            assertEquals(listOf("2000", "50", "100", "200", "250", "300", "350"), copiedRows[1])
            assertEquals(listOf("5000", "60", "120", "240", "300", "360", "420"), copiedRows[2])
            }
        }

    private fun ComposeUiTest.pasteAndConfigureRescaler(
        clipboard: ClipboardManager,
        map: Map3d,
        targetX: Array<Double>,
        targetY: Array<Double>
    ) {
        val tsv = buildString {
            append("\t").append(map.xAxis.joinToString("\t"))
            for (r in map.yAxis.indices) {
                append("\n").append(map.yAxis[r]).append("\t")
                append(map.zAxis[r].joinToString("\t"))
            }
        }
        runOnIdle { clipboard.setText(AnnotatedString(tsv)) }
        onNodeWithTag("axis-paste-map").performScrollTo().performClick()
        waitForIdle()
        onNodeWithTag("axis-output-rows").performScrollTo().performTextReplacement(targetY.size.toString())
        onNodeWithTag("axis-output-cols").performScrollTo().performTextReplacement(targetX.size.toString())
        waitForIdle()

        fun pasteAxis(tagPrefix: String, values: Array<Double>) {
            runOnIdle { clipboard.setText(AnnotatedString(values.joinToString("\t"))) }
            onNodeWithTag("${tagPrefix}_cell_0_0").performScrollTo().performClick()
            onNodeWithTag("${tagPrefix}_root").performKeyInput {
                keyDown(Key.CtrlLeft)
                pressKey(Key.V)
                keyUp(Key.CtrlLeft)
            }
            mainClock.advanceTimeBy(200)
            waitForIdle()
        }
        pasteAxis("axis-output-x", targetX)
        pasteAxis("axis-output-y", targetY)
    }
}

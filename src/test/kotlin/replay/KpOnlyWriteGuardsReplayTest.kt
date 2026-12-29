package replay

import ecu.api.EcuWorkflowDescriptor.CalibrationStepId

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextReplacement
import data.model.EcuPlatform
import data.parser.kp.LegacyKpFixtures
import domain.port.CalibrationMapSlot
import org.junit.jupiter.api.Tag
import replay.AxisRescalerKfzwSession.openRail
import replay.AxisRescalerKfzwSession.tagText
import replay.ComposeInteractions.editCell
import replay.RevisionLogsInteractions.importOnTool
import replay.TunerSession404e.withRegions
import ui.components.LocalFileChooser
import ui.navigation.NavigationState
import ui.screens.axisrescaler.InMemoryClipboard
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes
import support.runReplayUiTest

/**
 * KP-only and XDF-only write guards across the calibration screens, on the real app wiring and using only public
 * committed fixtures under `example/me7/` so the entire suite runs in fork view without private test data (#284):
 *  - #138 / #210 / #284: KFMIRL writes when both KFMIOP and KFMIRL come from counted KP records, and is refused
 *    naming only the misread map when either KFMIOP alone or KFMIRL alone comes from the legacy heuristic scan;
 *  - #138 / #210 / #281: KFZW and KFZWOP sync banners hide Apply and show the refusal when the selected KFMIOP
 *    carries `kpAddressNote`, and offer Apply when KFMIOP is counted-read;
 *  - #209: every shared-axis write path through `refuseUnreliableKpResample` (single-map KFZW, KFZW switch-map batch,
 *    KFMIOP, KFMIRL, KFVPDKSD, KFZWOP) is covered end to end — allowed with disk bytes verified after reopen on the
 *    counted-read 2019 KP, and refused naming the legacy-scanned sharer with the BIN unchanged;
 *  - #212: the empty map picker's message;
 *  - #193: a load write through one of two KFZW definitions over the same values names the other.
 */
@Tag("replay")
@OptIn(ExperimentalTestApi::class)
class KpOnlyWriteGuardsReplayTest : ReplayTestBase() {
    private companion object {
        val WINDOW = Size(1800f, 2000f)
        const val KP = "example/me7/kp/8D0907551M-20190711.kp"
        const val BIN = "example/me7/bin/8D0907551M-0002.bin"
        const val XDF = "example/me7/xdf/8D0907551M-20190711.xdf"
        const val NOTHING_SELECTED = "No Definition Selected"
        val TORQUE_PILLS = listOf("KFMIOP", "KFMIRL", "KFZWOP", "KFZWOP2", "KFZW", "KFZW2")

        /** CSV rows "KFZW": z 0x11c72, x 0x100ff, y 0x100c2. "KFZW 16" has the same z and load axis 0x10032. */
        const val KFZW_Z = 0x11C72
        const val KFZW_X = 0x100FF

        /** z[0][8]: 0x11C7A = f2 -> (242 - 256) x 0.75 = -10.5; the edit stores f3 = -9.75. */
        const val CELL = 0x11C7A

        /**
         * The other maps on KFZW's load axis 0x100ff: CSV rows "KFZW2" and "KFZWMS (AR 12147)", and "KFZW 16" and "KFZW2 16",
         * which MxT reads there because the stock BIN has no loads at the CSV's 0x10032 (`xxd -s 0x10030 -l 26`: all ff).
         */
        val KFZW_LOAD_SHARERS = listOf("KFZW 16", "KFZW2", "KFZW2 16", "KFZWMS")

        /** KFZWMS z[7][2] = 0x81 and z[7][3] = 0x01, on load breakpoints 27 and 39. */
        const val KFZWMS_CELL = 0x11C06

        /** The dialog's sentence when Confirm rewrites the listed maps; else it says "Confirming does not resample the listed maps:". */
        const val RESAMPLES_LISTED = "Confirming includes the listed maps in the same write, resampled onto the new breakpoints:"
        const val DOES_NOT_RESAMPLE = "Confirming does not resample the listed maps:"

        /** The 16-bit KFZW load axis: count word 0x10030, 12 x u16 LoHi from 0x10032. */
        const val KFZW_X_16BIT = 0x10032
        const val BIN_16BIT = "example/me7/bin/8D0907551M-0002 (16Bit KFZW).bin"

        const val REFUSAL = "MxT reads that KP map only by guessing its layout (the KP stores no counted record for it), so its axes can't be trusted"
        const val SYNC_REFUSAL =
            "Not applied: MxT reads this KP's KFMIOP only by guessing its layout (the KP stores no counted record for it), so its axes can't be trusted"

        const val LOAD_2 = KFZW_X + 2
        val COLUMN_2_AFTER = mapOf(
            0x11BB0 to "bd bb bb bc bc bc bc c1 c5 c5 c4 c0 c3 c4 c8 cc",
            KFZW_Z to "17 1b 20 23 24 24 25 2a 2e 2f 2c 2c 30 31 32 33",
            0x11D32 to "22 26 29 2c 2d 2d 2e 2f 30 33 33 32 33 34 34 35"
        )

        /**
         * KFZW switch-map batch rescale to target max load `100.5 %` on `0x100ff` (`12 x u8 * 0.75`):
         * stock counts `13 .. 255` (`9.75 .. 191.25 %`, span `242` counts = `181.5 %`).
         * `100.5 %` = `134 * 0.75`, so `(100.5 - 9.75) / (191.25 - 9.75) = 121 / 242 = 0.5` exact:
         *  - new `0x100ff` counts = `trunc(13 + 0.5 * (raw[i] - 13))` = `0d 12 18 20 28 30 38 47 57 67 76 86`.
         *  - In `KFZWMS` (`0x11bb0`, signed bytes * 0.75), row 7 stock cols 2 | 3 are `0x81 (-127)` at `27 %` and
         *    `0x01 (+1)` at `39 %`. New col 4 is `40 * 0.75 = 30 %` (`t = 0.25`): `-127 + 0.25 * 128 = -95 = 0xa1`
         *    (unsigned misread would give `129 - 32 = +97 = 0x61`); new col 5 is `48 * 0.75 = 36 %` (`t = 0.75`):
         *    `-127 + 0.75 * 128 = -31 = 0xe1` (unsigned misread would give `0x21`).
         */
        const val SWITCH_X8_WRITTEN = "0d1218202830384757677686"
        val SWITCH_TABLES_WRITTEN = mapOf(
            0x11BB0 to
                "818181819fdbf8f5f2f1f1f0818181819ed8f4f1eeebebec818181819ed8f5f2f1efeff0818181819fdaf7f5f3efeff0" +
                "818181819fdaf7f5f3efeff0818181819fdaf7f5f3efeff0818181819fdaf7f5f4f3f3f281818181a1e100f9f5f5f5f5" +
                "81818181a3e7050001f5f5f681818181a3e704fbfcf6f6f781818181a3e604fcfdfdfdfc81818181a1e0ffff00000000" +
                "81818181a2e403030404040481818181a3e607080807070681818181a5eb0e0f0f0e0e0d81818181a7f115131414110e",
            KFZW_Z to
                "2222211c1815130f070000ff262625211d1916110a04020028282725221e1b16110a07042727262624211e1915110d08" +
                "272726262523201c1a15110d2b2b2a272523201d1b16120e2b2b2a27252423201d1814103635342f2b292724211c1814" +
                "393836322f2d2a25221e1a1637363532302e2c28221d1915373635302d2b2926221d18143735332f2c2b2a27201b1714" +
                "37373634312f2c271e1a161337373634322f2c271f1a17153737363433312f29251f1b183737363534322f2c2924211f",
            0x11D32 to
                "2d2d2c29251f1a1004fcf8f52f2f2e2b282420140700fffe3333322e2b2722180d090604353534322e29251c120e0c0a" +
                "373736332f2a261f18130f0c39393834302a26211c15110e3a3a3935312b27231e1613113d3c3a36312c2824201b1714" +
                "3e3d3b37322e2b27211c17133f3e3c3834322f29241e1a173f3e3c3834322e27221c18153f3e3c3834302d27201a1613" +
                "3f3e3d3935312d29221b18153f3f3e3935322f2a231d19153f3f3e393533312d261f1c1a3f3f3e393634322e2823201d"
        )

        /**
         * KFMIRL (`z = 0x14bee`, `x = 0x14bd6`, `y = 0x14bb6`):
         * stock `y[11] = 18080 -> 4520 rpm`, `y[12]` at `0x14BCE` = `20000 -> 5000 rpm`.
         * Moving `y[12]` to `4760 rpm` (`19040 = 0x4A60`) sets row 12 (`0x14D0E`) to the midpoint of inverted rows 11
         * and 12: col 0 (`0 %` torque, kept from stock `173` and `188`) becomes `floor((173 + 188) / 2) = 180`
         * (`4.21884 %` -> `"4.22"`); col 1 (`10.0014 %` torque, inverted from stock KFMIOP `17.6029 %` and `17.7870 %`)
         * becomes `floor(17.69495 / 0.023438) = 754` (`17.67225 %` -> `"17.67"`).
         */
        const val KFMIRL_RPM_12 = 0x14BB6 + 12 * 2
        const val KFMIRL_ROW_12_COL_0 = 0x14BEE + 12 * 24
    }

    // ── KFMIRL write & split legacy-note refusals (#138, #210, #284) ──────

    /**
     * Changed by #138 (and #209): before #138 both `"KFMIOP (AR 167FE)"` and `"KFMIRL (AR 14A1C)"` came from the
     * legacy heuristic scan (`kpAddressNote = true`) and this test asserted that Write on KFMIRL was refused (those
     * two refusal conditions are now pinned individually below for #284). On the counted-read 2019 KP neither map
     * carries `kpAddressNote`, so editing KFMIRL's rpm breakpoint 12 (`5000 -> 4760`) writes KFMIRL to disk and
     * persists after reopen.
     */
    @Test
    fun `KP only - Write on the KFMIRL screen writes KFMIRL from the counted KP's KFMIOP and KFMIRL, and reopens`() =
        kpOnly { s ->
            val stock = s.bytes()
            assertEquals(20000, ThrottleW10.u16(stock, KFMIRL_RPM_12), "stock KFMIRL rpm[12] = 5000 / 0.25")
            app {
                openStep(CalibrationStepId.TORQUE_TIMING, "KFMIRL")
                pick(0, "Select KFMIOP Map", "KFMIOP")
                pick(1, "Select KFMIRL Map", "KFMIRL")
                assertFalse(selected(CalibrationMapSlot.KFMIOP).kpAddressNote, "counted KFMIOP clears kpAddressNote")
                assertFalse(selected(CalibrationMapSlot.KFMIRL).kpAddressNote, "counted KFMIRL clears kpAddressNote")
                assertEquals("5000.00", tagText("kfmirl-output-y_cell_0_12"), "stock KFMIRL rpm[12]")

                onNodeWithTag("kfmiop-keep").performClick()
                waitForIdle()
                editCell("kfmirl-output-y_cell_0_12", "4760")
                pageWriteButton().assertIsEnabled().performClick()
                waitForIdle()
                assertTrue(!exists("shared-axis-warning"), "KFMIRL's inline 0x14bb6 rpm axis has no sharers")
                onNodeWithTag("write-confirm-yes").performClick()
                waitForIdle()

                assertEquals("Written successfully", pageStatus(), "write status")
                val after = s.bytes()
                assertImage(withRegions(stock, after, Me7SessionW5.IRL.y, Me7SessionW5.IRL.z), after)
                assertEquals(19040, ThrottleW10.u16(after, KFMIRL_RPM_12), "KFMIRL rpm[12] = 4760 / 0.25")
                assertEquals(180, ThrottleW10.u16(after, KFMIRL_ROW_12_COL_0), "KFMIRL z[12][0] = floor((173+188)/2)")
                assertEquals(754, ThrottleW10.u16(after, KFMIRL_ROW_12_COL_0 + 2), "KFMIRL z[12][1] @ 10% torque")

                s.awaitShownMatchesDisk(listOf(selected(CalibrationMapSlot.KFMIRL)))
                waitForIdle()
                assertEquals("4760", tagText("kfmirl-original-y-12"), "re-read KFMIRL rpm[12]")
                assertEquals("4.22", tagText("kfmirl-original-cell-12-0"), "re-read KFMIRL z[12][0] = 180 x 0.023438")
                assertEquals("17.67", tagText("kfmirl-original-cell-12-1"), "re-read KFMIRL z[12][1] = 754 x 0.023438")
            }
            val written = s.bytes()
            reopened(s) { fresh ->
                app {
                    openStep(CalibrationStepId.TORQUE_TIMING, "KFMIRL")
                        assertEquals("4760", tagText("kfmirl-original-y-12"), "KFMIRL rpm[12] after reopening")
                    assertEquals("4.22", tagText("kfmirl-original-cell-12-0"), "KFMIRL z[12][0] after reopening")
                    assertEquals("17.67", tagText("kfmirl-original-cell-12-1"), "KFMIRL z[12][1] after reopening")
                }
                assertImage(written, fresh.bytes())
            }
        }

    /** #284: pin the KFMIOP-noted branch of `KfmirlUiMapper.guessedLayoutReason` in isolation (KFMIRL counted-read). */
    @Test
    fun `KP only - Write on the KFMIRL screen is refused naming KFMIOP alone when only KFMIOP carries the legacy address note`() =
        kpOnly(kp = LegacyKpFixtures.legacyKfmiopOnly(publicFixture(KP))) { s ->
            val stock = s.bytes()
            app {
                openStep(CalibrationStepId.TORQUE_TIMING, "KFMIRL")
                pick(0, "Select KFMIOP Map", "KFMIOP")
                pick(1, "Select KFMIRL Map", "KFMIRL")
                assertTrue(selected(CalibrationMapSlot.KFMIOP).kpAddressNote, "legacy-scanned KFMIOP carries kpAddressNote")
                assertFalse(selected(CalibrationMapSlot.KFMIRL).kpAddressNote, "counted KFMIRL clears kpAddressNote")
                assertTrue(exists("kfmirl-left-out"), "the page says why KFMIRL is not written")
                onNodeWithTag("kfmiop-keep").performClick()
                waitForIdle()
                pageWriteButton().assertIsNotEnabled()
                assertEquals(
                    "KFMIRL stays as it is: MxT reads this KP's KFMIOP only by guessing its layout (the KP stores no counted " +
                        "record for it), so its axes can't be trusted, and the KFMIRL it would write is " +
                        "calculated from them",
                    tagText("kfmirl-left-out"),
                    "refusal names KFMIOP alone"
                )
            }
            assertImage(stock, s.bytes())
        }

    /** #284: pin the KFMIRL-noted branch of `KfmirlUiMapper.guessedLayoutReason` in isolation (KFMIOP counted-read). */
    @Test
    fun `KP only - Write on the KFMIRL screen is refused naming KFMIRL alone when only KFMIRL carries the legacy address note`() =
        kpOnly(kp = LegacyKpFixtures.legacyKfmirlOnly(publicFixture(KP))) { s ->
            val stock = s.bytes()
            app {
                openStep(CalibrationStepId.TORQUE_TIMING, "KFMIRL")
                pick(0, "Select KFMIOP Map", "KFMIOP")
                pick(1, "Select KFMIRL Map", "KFMIRL")
                assertFalse(selected(CalibrationMapSlot.KFMIOP).kpAddressNote, "counted KFMIOP clears kpAddressNote")
                assertTrue(selected(CalibrationMapSlot.KFMIRL).kpAddressNote, "legacy-scanned KFMIRL carries kpAddressNote")
                assertTrue(exists("kfmirl-left-out"), "the page says why KFMIRL is not written")
                onNodeWithTag("kfmiop-keep").performClick()
                waitForIdle()
                pageWriteButton().assertIsNotEnabled()
                assertEquals(
                    "KFMIRL stays as it is: MxT reads this KP's KFMIRL only by guessing its layout (the KP stores no counted " +
                        "record for it), so its axes can't be trusted, and the KFMIRL it would write is " +
                        "calculated from them",
                    tagText("kfmirl-left-out"),
                    "refusal names KFMIRL alone"
                )
            }
            assertImage(stock, s.bytes())
        }

    // ── KFZW and KFZWOP sync banners (#138, #210, #281) ───────────────────

    /**
     * Changed by #138: on `legacyKfmiopOnly` (`KFMIOP.kpAddressNote == true`), KFZW's sync banners hide Apply and
     * explain the refusal while KFZW's own cell edit still writes; on the counted-read 2019 KP
     * (`KFMIOP.kpAddressNote == false`), editing KFMIOP's load and rpm axes now offers Apply on both KFZW sync banners.
     */
    @Test
    fun `KP only - KFZW refuses sync from a legacy-scanned KFMIOP, and offers Apply when KFMIOP is counted-read`() {
        kpOnly(kp = LegacyKpFixtures.legacyKfmiopOnly(publicFixture(KP))) { s ->
            val stock = s.bytes()
            val want = stock.copyOf().also { it[CELL] = 0xF3.toByte() }
            app {
                openKfzwAndSelect()
                assertTrue(selected(CalibrationMapSlot.KFMIOP).kpAddressNote, "legacy-scanned KFMIOP carries kpAddressNote")
                openStep(CalibrationStepId.TORQUE_TIMING, "KFMIOP")
                waitForIdle()
                openStep(CalibrationStepId.TORQUE_TIMING, "KFZW")
                waitForIdle()
                assertTrue(!exists("kfzw-sync-x-apply"), "no Apply for load axis from legacy-scanned KFMIOP")
                assertTrue(!exists("kfzw-sync-y-apply"), "no Apply for rpm axis from legacy-scanned KFMIOP")
                assertTrue(
                    exists("kfzw-sync-x-kp-refused") || exists("kfzw-sync-y-kp-refused"),
                    "KFZW explains why it refuses the legacy KFMIOP axes"
                )
                editCell("kfzw-calculated-cell-0-8", "-9.75")
                pageWriteButton().assertIsEnabled().performClick()
                waitForIdle()
                onNodeWithTag("write-confirm-yes").performClick()
                waitForIdle()
                assertEquals("Written successfully", pageStatus())
            }
            assertImage(want, s.bytes())
        }

        kpOnly { s ->
            val stock = s.bytes()
            app {
                openKfzwAndSelect()
                assertFalse(selected(CalibrationMapSlot.KFMIOP).kpAddressNote, "counted KFMIOP clears kpAddressNote")
                openStep(CalibrationStepId.TORQUE_TIMING, "KFMIOP")
                waitForIdle()
                onNodeWithTag("kfmiop-target-map-pressure").performTextReplacement("3000")
                onNodeWithTag("kfmiop-target-boost-pressure").performTextReplacement("2500")
                waitForIdle()
                editCell("kfmiop-output-y_cell_0_15", "7000")
                openStep(CalibrationStepId.TORQUE_TIMING, "KFZW")
                waitForIdle()
                assertTrue(exists("kfzw-sync-x-apply"), "counted KFMIOP offers load-axis Apply on KFZW")
                assertTrue(exists("kfzw-sync-y-apply"), "counted KFMIOP offers rpm-axis Apply on KFZW")
                assertTrue(!exists("kfzw-sync-x-kp-refused") && !exists("kfzw-sync-y-kp-refused"), "no KP refusal shown")
            }
            assertImage(stock, s.bytes())
        }
    }

    /**
     * #281: KFZWOP's `kfzwop-sync-x` and `kfzwop-sync-y` banners pass the same refusal as KFZW when the selected
     * KFMIOP carries `kpAddressNote`, and offer Apply when the selected KFMIOP is counted-read (#138).
     */
    @Test
    fun `KP only - KFZWOP refuses sync from a legacy-scanned KFMIOP, and offers Apply when KFMIOP is counted-read`() {
        kpOnly(kp = LegacyKpFixtures.legacyKfmiopOnly(publicFixture(KP))) { s ->
            val stock = s.bytes()
            app {
                openStep(CalibrationStepId.TORQUE_TIMING, "KFZWOP")
                pick(0, "Select KFZWOP Map", "KFZWOP")
                assertFalse(selected(CalibrationMapSlot.KFZWOP).kpAddressNote, "counted KFZWOP clears kpAddressNote")
                openStep(CalibrationStepId.TORQUE_TIMING, "KFMIOP")
                pick(0, "Select KFMIOP Map", "KFMIOP")
                assertTrue(selected(CalibrationMapSlot.KFMIOP).kpAddressNote, "legacy-scanned KFMIOP carries kpAddressNote")
                waitForIdle()
                openStep(CalibrationStepId.TORQUE_TIMING, "KFZWOP")
                waitForIdle()
                assertTrue(!exists("kfzwop-sync-x-apply"), "no Apply for load axis from legacy-scanned KFMIOP")
                assertTrue(!exists("kfzwop-sync-y-apply"), "no Apply for rpm axis from legacy-scanned KFMIOP")
                assertTrue(
                    exists("kfzwop-sync-x-kp-refused") || exists("kfzwop-sync-y-kp-refused"),
                    "KFZWOP shows KP sync refusal banner"
                )
                val refusalTag = if (exists("kfzwop-sync-x-kp-refused")) "kfzwop-sync-x-kp-refused" else "kfzwop-sync-y-kp-refused"
                assertEquals(SYNC_REFUSAL, tagText(refusalTag), "KFZWOP banner gives the exact KFZW refusal message")
                editCell("kfzwop-calculated-cell-0-0", "24.75")
                pageWriteButton().assertIsEnabled()
            }
            assertImage(stock, s.bytes())
        }

        kpOnly { s ->
            val stock = s.bytes()
            app {
                openStep(CalibrationStepId.TORQUE_TIMING, "KFZWOP")
                pick(0, "Select KFZWOP Map", "KFZWOP")
                openStep(CalibrationStepId.TORQUE_TIMING, "KFMIOP")
                pick(0, "Select KFMIOP Map", "KFMIOP")
                assertFalse(selected(CalibrationMapSlot.KFMIOP).kpAddressNote, "counted KFMIOP clears kpAddressNote")
                onNodeWithTag("kfmiop-target-map-pressure").performTextReplacement("3000")
                onNodeWithTag("kfmiop-target-boost-pressure").performTextReplacement("2500")
                waitForIdle()
                editCell("kfmiop-output-y_cell_0_15", "7000")
                val recalculated = (0 until 11).map { tagText("kfmiop-shared-x_cell_0_$it") }
                val rpms = (0 until 16).map { tagText("kfmiop-output-y_cell_0_$it") }
                openStep(CalibrationStepId.TORQUE_TIMING, "KFZWOP")
                waitForIdle()
                // KFZWOP reads KFMIOP's axis storage: it is on the recalculated axes at once, with nothing to apply.
                // KFZWOP shows the breakpoints as the file will hold them, each within one count of KFMIOP's calculated one.
                (0 until 11).forEach {
                    assertEquals(recalculated[it].toDouble(), tagText("kfzwop-output-x_cell_0_$it").toDouble(), 0.03, "KFZWOP follows KFMIOP's load axis")
                }
                assertEquals(rpms, (0 until 16).map { tagText("kfzwop-output-y_cell_0_$it") }, "KFZWOP follows KFMIOP's rpm axis")
                assertTrue(!exists("kfzwop-sync-x-kp-refused") && !exists("kfzwop-sync-y-kp-refused"), "no KP refusal shown")
            }
            assertImage(stock, s.bytes())
        }
    }

    // ── #209: every write path through refuseUnreliableKpResample ─────────

    /**
     * #209 (single-map KFZW refusal; allowed + reopen is in [KpOnlyCalibrationScreensReplayTest]): when `KFZWMS`
     * falls back to the legacy heuristic scan ([LegacyKpFixtures.legacyKfzwms]), moving a KFZW load breakpoint lists
     * `KFZW2` and `KFZWMS` without claiming resampling, and clicking Write anyway refuses naming `'KFZWMS'`.
     */
    @Test
    fun `KP only - single-map KFZW load write is refused naming KFZWMS when KFZWMS is legacy-scanned`() =
        kpOnly(kp = LegacyKpFixtures.legacyKfzwms(publicFixture(KP))) { s ->
            val stock = s.bytes()
            assertLoadBreakpointPremise(stock)
            app {
                openKfzwAndSelect()
                assertKfzwShown("-10.5")
                editCell("kfzw-input-x_cell_0_2", "33")
                pageWriteButton().assertIsEnabled().performClick()
                waitForIdle()
                assertEquals(KFZW_LOAD_SHARERS - "KFZW2", listedMaps().sorted(), "maps sharing 0x100ff (KFZW2 is named in the question, #446)")
                assertTrue(DOES_NOT_RESAMPLE in tagText("shared-axis-warning"), "dialog does not claim resampling")
                onNode(hasTestTag("write-confirm-yes") and hasText("Write anyway")).performClick()
                waitForIdle()
                val status = pageStatus()
                assertTrue("'KFZWMS'" in status && REFUSAL in status, "refused naming KFZWMS; got '$status'")
            }
            assertImage(stock, s.bytes())
        }

    /**
     * #209 (KFZW switch-map batch allowed + reopen): on `EcuPlatform.MED17` with scalar `KVB` selected for KFMIOP on
     * screen so `KfzwScreen` enters multi-switch-map mode through real UI, adding `KFZW` and `KFZW2` and rescaling to
     * `100.5 %` load writes `0x100ff`, resamples `KFZW`, `KFZW2` and counted `KFZWMS` (as signed bytes: `0xA1` and
     * `0xE1` at `0x11C08..0x11C09`), and persists after reopen.
     */
    @Test
    fun `KP only - KFZW switch-map batch rescales KFZW and KFZW2, resamples counted KFZWMS as signed and reopens`() =
        kpOnly(kp = LegacyKpFixtures.withDs1Marker(publicFixture(KP)), platform = EcuPlatform.MED17) { s ->
            val stock = s.bytes()
            assertLoadBreakpointPremise(stock)
            val want = stock.copyOf().also { image ->
                image.putHex(KFZW_X, SWITCH_X8_WRITTEN)
                for ((z, hex) in SWITCH_TABLES_WRITTEN) image.putHex(z, hex)
            }
            app {
                openSwitchMapsAndAddKfzwPair()
                onNodeWithTag("kfzw-switch-target-max-load").performTextReplacement("100.5")
                waitForIdle()
                pageWriteButton().assertIsEnabled().performClick()
                waitForIdle()
                assertEquals(KFZW_LOAD_SHARERS - "KFZW2", listedMaps().sorted(), "the sharers outside the switch batch")
                assertTrue(RESAMPLES_LISTED in tagText("shared-axis-warning"), "dialog confirms resampling")
                onNode(hasTestTag("write-confirm-yes") and hasText("Write anyway")).performClick()
                waitForIdle()

                assertEquals("Written successfully", pageStatus(), "write status")
                assertEquals(0xA1 to 0xE1, s.bytes().u8(0x11C08) to s.bytes().u8(0x11C09), "signed KFZWMS z[7][4..5]")
                assertImage(want, s.bytes())
                s.awaitShownMatchesDisk()
                waitForIdle()
                assertEquals("100.5", tagText("kfzw-original-x-11"), "re-read top load breakpoint")
            }
            reopened(s, kp = s.xdfFile, platform = EcuPlatform.MED17) { fresh ->
                app {
                    openStep(CalibrationStepId.TORQUE_TIMING, "KFZW")
                    assertEquals("100.5", tagText("kfzw-original-x-11"), "top load breakpoint after reopening")
                }
                assertEquals(-95 * 0.75, parsed("KFZWMS").zAxis[7][4], 1e-9, "KFZWMS z[7][4] signed after reopening")
                assertImage(want, fresh.bytes())
            }
        }

    /**
     * #209 (KFZW switch-map batch refused): when `KFZWMS` is legacy-scanned ([LegacyKpFixtures.legacyKfzwms]),
     * rescaling the `KFZW + KFZW2` switch-map batch lists `KFZWMS`, does not claim resampling, and refuses naming
     * `'KFZWMS'` with the BIN untouched.
     */
    @Test
    fun `KP only - KFZW switch-map batch is refused naming KFZWMS when KFZWMS is legacy-scanned`() =
        kpOnly(
            kp = LegacyKpFixtures.withDs1Marker(LegacyKpFixtures.legacyKfzwms(publicFixture(KP))),
            platform = EcuPlatform.MED17,
        ) { s ->
            val stock = s.bytes()
            app {
                openSwitchMapsAndAddKfzwPair()
                onNodeWithTag("kfzw-switch-target-max-load").performTextReplacement("100.5")
                waitForIdle()
                pageWriteButton().assertIsEnabled().performClick()
                waitForIdle()
                assertEquals(KFZW_LOAD_SHARERS - "KFZW2", listedMaps().sorted(), "the sharers outside the switch batch")
                assertTrue(DOES_NOT_RESAMPLE in tagText("shared-axis-warning"), "dialog does not claim resampling")
                onNode(hasTestTag("write-confirm-yes") and hasText("Write anyway")).performClick()
                waitForIdle()
                val status = pageStatus()
                assertTrue(
                    "Refusing to write 'KFZW', 'KFZW2': it would resample 'KFZWMS' onto the new breakpoints." in status &&
                        REFUSAL in status,
                    "switch-map refusal names KFZW, KFZW2 and KFZWMS; got '$status'"
                )
            }
            assertImage(stock, s.bytes())
        }

    /**
     * #209 (KFMIOP allowed + reopen): on the counted-read 2019 KP, rescaling KFMIOP for a 3000 mbar MAP sensor,
     * 2500 mbar boost, and 7000 rpm top breakpoint writes `0x162e8`, `0x12b04`, `KFMIOP`, and resampled `KFZWOP` and
     * `KFZWOP2` matching [Me7SessionW5.kfmiopWritten], and persists after reopen. This KP has no KFMDS.
     */
    @Test
    fun `KP only - KFMIOP writes rescaled axes and cells resampling counted KFZWOP and KFZWOP2, and reopens`() =
        kpOnly { s ->
            val stock = s.bytes()
            Me7SessionW5.assertStockBytes("2019 KP + 0002", stock, sixteenBit = false)
            lateinit var written: ByteArray
            app {
                openStep(CalibrationStepId.TORQUE_TIMING, "KFMIOP")
                pick(0, "Select KFMIOP Map", "KFMIOP")
                assertFalse(selected(CalibrationMapSlot.KFMIOP).kpAddressNote, "counted KFMIOP clears kpAddressNote")

                onNodeWithTag("kfmiop-target-map-pressure").performTextReplacement("3000")
                onNodeWithTag("kfmiop-target-boost-pressure").performTextReplacement("2500")
                waitForIdle()
                editCell("kfmiop-output-y_cell_0_15", "7000")
                pageWriteButton().assertIsEnabled().performClick()
                waitForIdle()
                assertEquals(listOf("KFZWOP", "KFZWOP2"), listedMaps().sorted(), "KFZWOP and KFZWOP2 share KFMIOP's axes")
                assertTrue(RESAMPLES_LISTED in tagText("shared-axis-warning"), "dialog confirms resampling")
                onNode(hasText("Written with it: KFMRES, KFMRESK, KFDMDARO and KFDMDADP × 0.738, MDNORM 600 → 810 Nm. Not in this definition: KFMDS × 0.738.", substring = true)).assertExists()
                onNode(hasTestTag("write-confirm-yes") and hasText("Write anyway")).performClick()
                waitForIdle()

                assertEquals("Written successfully", pageStatus(), "write status")
                // KFMI_UM goes with KFMIOP in the page's one write. Its bytes are taken from the file only after they are
                // checked against the written KFMIOP by the test's own reader of the XDF. No KFMIRL is selected here.
                val after = s.bytes()
                val xdf = RawXdf(publicFixture("example/me7/xdf/8D0907551M-20190711.xdf"))
                val um = xdf.tables.first { it.name == "KFMI_UM" }
                um.assertFollows(xdf.tables.first { it.name == "KFMIOP" }, stock, after, "KP only")
                val want = Me7SessionW5.kfmiopWritten(stock, damosOnlyMaps = false)
                um.z.bytes!!.let { after.copyInto(want, it.first, it.first, it.last + 1) }
                assertImage(want, after)
                written = after
                s.awaitShownMatchesDisk(listOf(selected(CalibrationMapSlot.KFMIOP)))
                waitForIdle()
                assertEquals("7000", tagText("kfmiop-input-y-15"), "re-read KFMIOP rpm[15]")
                assertEquals("239.28", tagText("kfmiop-input-x-10"), "re-read KFMIOP load[10] = 10209 x 0.023438")
            }
            reopened(s) { fresh ->
                app {
                    openStep(CalibrationStepId.TORQUE_TIMING, "KFMIOP")
                    assertEquals("7000", tagText("kfmiop-input-y-15"), "KFMIOP rpm[15] after reopening")
                    assertEquals("239.28", tagText("kfmiop-input-x-10"), "KFMIOP load[10] after reopening")
                }
                assertContentEquals(written, fresh.bytes(), "reopening writes nothing")
            }
        }

    /**
     * #209 (KFMIOP refused): when a legacy-scanned 16-bit sharer (`KFLDIMX` via
     * [LegacyKpFixtures.legacy16BitRpmSharer]) shares KFMIOP's `0x12b04` rpm axis, moving a KFMIOP rpm breakpoint
     * lists `KFLDIMX, KFZWOP, KFZWOP2`, does not claim resampling, and refuses naming `'KFLDIMX'`.
     */
    @Test
    fun `KP only - KFMIOP rpm write is refused naming legacy-scanned KFLDIMX when it shares the rpm axis`() =
        kpOnly(kp = LegacyKpFixtures.legacy16BitRpmSharer(0x12B04, publicFixture(KP))) { s ->
            val stock = s.bytes()
            app {
                openStep(CalibrationStepId.TORQUE_TIMING, "KFMIOP")
                pick(0, "Select KFMIOP Map", "KFMIOP")
                assertFalse(selected(CalibrationMapSlot.KFMIOP).kpAddressNote, "KFMIOP itself is counted-read")
                editCell("kfmiop-output-y_cell_0_15", "7000")
                pageWriteButton().assertIsEnabled().performClick()
                waitForIdle()
                assertEquals(listOf("KFLDIMX", "KFZWOP", "KFZWOP2"), listedMaps().sorted(), "maps sharing 0x12b04")
                assertTrue(DOES_NOT_RESAMPLE in tagText("shared-axis-warning"), "dialog does not claim resampling")
                onNode(hasTestTag("write-confirm-yes") and hasText("Write anyway")).performClick()
                waitForIdle()
                val status = pageStatus()
                assertTrue(
                    "Refusing to write 'KFMIOP': it would resample 'KFLDIMX' onto the new breakpoints." in status &&
                        REFUSAL in status,
                    "KFMIOP refusal names KFLDIMX only; got '$status'"
                )
            }
            assertImage(stock, s.bytes())
        }

    /**
     * #209 (KFMIRL refused; allowed + reopen is covered above): when a legacy-scanned 16-bit sharer (`KFLDIMX` via
     * [LegacyKpFixtures.legacy16BitRpmSharer]) shares KFMIRL's `0x14bb6` rpm axis, moving a KFMIRL rpm breakpoint
     * lists `KFLDIMX` and refuses naming `'KFLDIMX'`.
     */
    @Test
    fun `KP only - KFMIRL rpm write is refused naming legacy-scanned KFLDIMX when it shares KFMIRL's rpm axis`() =
        kpOnly(kp = LegacyKpFixtures.legacy16BitRpmSharer(0x14BB6, publicFixture(KP))) { s ->
            val stock = s.bytes()
            app {
                openStep(CalibrationStepId.TORQUE_TIMING, "KFMIRL")
                pick(0, "Select KFMIOP Map", "KFMIOP")
                pick(1, "Select KFMIRL Map", "KFMIRL")
                assertFalse(selected(CalibrationMapSlot.KFMIOP).kpAddressNote)
                assertFalse(selected(CalibrationMapSlot.KFMIRL).kpAddressNote)
                onNodeWithTag("kfmiop-keep").performClick()
                waitForIdle()
                editCell("kfmirl-output-y_cell_0_12", "4760")
                pageWriteButton().assertIsEnabled().performClick()
                waitForIdle()
                assertEquals(listOf("KFLDIMX"), listedMaps(), "KFLDIMX shares 0x14bb6")
                assertTrue(DOES_NOT_RESAMPLE in tagText("shared-axis-warning"), "dialog does not claim resampling")
                onNode(hasTestTag("write-confirm-yes") and hasText("Write anyway")).performClick()
                waitForIdle()
                val status = pageStatus()
                assertTrue(
                    "Refusing to write 'KFMIRL': it would resample 'KFLDIMX' onto the new breakpoints." in status &&
                        REFUSAL in status,
                    "KFMIRL refusal names KFLDIMX; got '$status'"
                )
            }
            assertImage(stock, s.bytes())
        }

    /**
     * #209 (KFVPDKSD refused; allowed + reopen is in [KpOnlyCalibrationScreensReplayTest]): when `KFVPDKSE` falls back
     * to the legacy heuristic scan on `0x12b42` ([LegacyKpFixtures.legacyKfvpdksdSharer]), writing KFVPDKSD from
     * [ThrottleW10.ME7_LOGS] lists `KFVPDKSE` and refuses naming `'KFVPDKSE'`.
     */
    @Test
    fun `KP only - KFVPDKSD write is refused naming KFVPDKSE when KFVPDKSE is legacy-scanned`() =
        kpOnly(kp = LegacyKpFixtures.legacyKfvpdksdSharer(publicFixture(KP))) { s ->
            val stock = s.bytes()
            val logs = Files.createTempDirectory("mxt-kp-guard-logs").toFile().also { it.deleteOnExit() }
            ThrottleW10.ME7_LOGS.map(::publicFixture).forEach { it.copyTo(File(logs, it.name)).deleteOnExit() }
            val chooser = FakeFileChooser()
            app(chooser = chooser) {
                openStep(CalibrationStepId.THROTTLE_HANDOFF)
                pick(0, "Select KFVPDKSD Map", "KFVPDKSD")
                assertFalse(selected(CalibrationMapSlot.KFVPDKSD).kpAddressNote, "KFVPDKSD itself is counted-read")
                importOnTool(chooser, logs.listFiles()!!.toList())
                val deadline = System.currentTimeMillis() + ReplayHarness.DEFAULT_TIMEOUT_MS
                while (count("Loading logs...") > 0) {
                    assertTrue(System.currentTimeMillis() < deadline, "the logs never finished loading")
                    waitForIdle()
                    Thread.sleep(50)
                }
                Thread.sleep(500)
                waitForIdle()

                onNode(hasText("Write KFVPDKSD to Rev. 1") and hasClickAction()).assertIsEnabled().performClick()
                waitForIdle()
                assertEquals(listOf("KFVPDKSE"), listedMaps(), "KFVPDKSE shares 0x12b42")
                assertTrue(DOES_NOT_RESAMPLE in tagText("shared-axis-warning"), "dialog does not claim resampling")
                onNode(hasTestTag("write-confirm-yes") and hasText("Write anyway")).performClick()
                waitForIdle()
                val status = tagText("kfvpdksd-write-status")
                assertTrue(
                    "Refusing to write 'KFVPDKSD': it would resample 'KFVPDKSE' onto the new breakpoints." in status &&
                        REFUSAL in status,
                    "KFVPDKSD refusal names KFVPDKSE; got '$status'"
                )
            }
            assertImage(stock, s.bytes())
        }

    /**
     * #209 (KFZWOP refused; allowed + reopen is in [KpOnlyCalibrationScreensReplayTest]): when a legacy-scanned
     * 16-bit sharer (`KFLDIMX` via [LegacyKpFixtures.legacy16BitRpmSharer]) shares KFZWOP's `0x12b04` rpm axis (with
     * no pending KFMIOP edit), moving a KFZWOP rpm breakpoint lists `KFLDIMX, KFMIOP, KFZWOP2` and refuses naming
     * `'KFLDIMX'`.
     */
    @Test
    fun `KP only - KFZWOP rpm write is refused naming legacy-scanned KFLDIMX when it shares the rpm axis`() =
        kpOnly(kp = LegacyKpFixtures.legacy16BitRpmSharer(0x12B04, publicFixture(KP))) { s ->
            val stock = s.bytes()
            app {
                openStep(CalibrationStepId.TORQUE_TIMING, "KFZWOP")
                pick(0, "Select KFZWOP Map", "KFZWOP")
                assertFalse(selected(CalibrationMapSlot.KFZWOP).kpAddressNote, "KFZWOP itself is counted-read")
                editCell("kfzwop-output-y_cell_0_12", "4760")
                pageWriteButton().assertIsEnabled().performClick()
                waitForIdle()
                assertEquals(listOf("KFLDIMX", "KFMIOP"), listedMaps().sorted(), "maps sharing 0x12b04 (KFZWOP2 is named in the question, #446)")
                assertTrue(DOES_NOT_RESAMPLE in tagText("shared-axis-warning"), "dialog does not claim resampling")
                onNode(hasTestTag("write-confirm-yes") and hasText("Write anyway")).performClick()
                waitForIdle()
                val status = pageStatus()
                assertTrue(
                    "Refusing to write 'KFZWOP': it would resample 'KFLDIMX' onto the new breakpoints." in status &&
                        REFUSAL in status,
                    "KFZWOP refusal names KFLDIMX only; got '$status'"
                )
            }
            assertImage(stock, s.bytes())
        }

    // ── #212: empty map picker ────────────────────────────────────────────

    /**
     * #212: Calibration opens only with a BIN and a definition source, so the picker is empty when the source holds no
     * map: here an XDF with no tables, with the KP closed. Its message must not name the XDF alone.
     */
    @Test
    fun `an empty map picker names every definition file it could be given`() = kpOnly { s ->
        val empty = File(s.binFile.parentFile, "no-tables.xdf").apply {
            writeText("<?xml version=\"1.0\"?>\n<XDFFORMAT version=\"1.60\">\n</XDFFORMAT>\n")
        }
        s.fixture.workspace.selectXdfFile(empty)
        s.fixture.workspace.clearKpFile()
        val deadline = System.currentTimeMillis() + ReplayHarness.DEFAULT_TIMEOUT_MS
        while (s.fixture.calibration.state.value.kpDefinitions.isNotEmpty() || s.shown.isNotEmpty()) {
            assertTrue(System.currentTimeMillis() < deadline, "the app kept the closed KP's maps")
            Thread.sleep(50)
        }
        app {
            openStep(CalibrationStepId.TORQUE_TIMING, "KFZW")
            onAllNodes(hasText("Select Map") and hasClickAction())[0].performClick()
            waitForIdle()
            val said = onAllNodes(hasText("definitions", substring = true), useUnmergedTree = true).fetchSemanticsNodes()
                .flatMap { it.config.getOrNull(SemanticsProperties.Text).orEmpty() }.map { it.text }
            assertEquals(
                listOf("No table definitions available. Load a definition file (XDF, KP, WinOLS CSV or A2L) first."),
                said.filter { it.startsWith("No table definitions") }, "the picker's message; the screen said $said"
            )
        }
    }

    // ── KFZW: two definitions over the same values, on different load axes (#193) ──────────────────────────────

    /**
     * The 16-bit KFZW BIN, with the 2019 XDF's two KFZW definitions over z 0x11C72: "Ignition angle map" (load axis
     * 0x100FF, u8) and "Ignition angle map, 16 bit load" (0x10032, u16). On this BIN the 16-bit axis is the one the
     * ECU is said to read, and the 8-bit one is stale but still ascending (`xxd -s 0x100fe`: 0c 0d 18 24 ...;
     * `xxd -s 0x10030`: 0c 00 a0 01 00 03 ...). A load write through the 8-bit definition resamples z onto the new
     * breakpoints and leaves 0x10032 as it is, so MxT says so first and asks. Confirming writes what it writes today:
     * 0x100FF + 2 and the same columns as on the stock BIN, whose z at 0x11C72 is the same bytes (`cmp`).
     */
    @Test
    fun `XDF on the 16-bit KFZW BIN - a load write through the 8-bit KFZW names the 16-bit KFZW before it resamples`() =
        xdfSession(withKp = false, bin = BIN_16BIT, loadAt = KFZW_X_16BIT) { s, _ ->
            val stock = s.bytes()
            assertLoadBreakpointPremise(stock)
            assertEquals(0x0C to 0xA0, stock.u8(KFZW_X_16BIT - 2) to stock.u8(KFZW_X_16BIT), "16-bit load axis: count and first u16")
            val want = stock.copyOf().also { image ->
                image[LOAD_2] = 0x2C
                for ((z, column) in COLUMN_2_AFTER) {
                    column.split(" ").forEachIndexed { row, byte -> image[z + row * 12 + 2] = byte.toInt(16).toByte() }
                }
            }
            app {
                openStep(CalibrationStepId.TORQUE_TIMING, "KFZW")
                pickKfzw8Bit()
                assertKfzwShown("-10.5")
                editCell("kfzw-input-x_cell_0_2", "33")
                pageWriteButton().assertIsEnabled().performClick()
                waitForIdle()
                assertTrue(
                    exists("kfzw-other-axis-warning"),
                    "the dialog names the other KFZW over these values; it shows ${dialogTexts()}"
                )
                val said = tagText("kfzw-other-axis-warning")
                for (part in listOf("Ignition angle map, 16 bit load", "load axis at 0x10032", "0x100FF", "can't tell")) {
                    assertTrue(part in said, "the warning says '$part'; it said '$said'")
                }

                // No: nothing is written.
                onNode(hasText("No") and hasClickAction()).performClick()
                waitForIdle()
                assertImage(stock, s.bytes())

                // Write anyway: the write is the one the stock BIN takes, and the 16-bit axis stays as it is.
                pageWriteButton().assertIsEnabled().performClick()
                waitForIdle()
                assertTrue(exists("kfzw-other-axis-warning"), "the warning is shown again")
                onNode(hasTestTag("write-confirm-yes") and hasText("Write anyway")).performClick()
                waitForIdle()
                assertEquals("Written successfully", pageStatus(), "write status")
                assertImage(want, s.bytes())
                assertContentEquals(
                    stock.copyOfRange(0x10030, 0x1004A), s.bytes().copyOfRange(0x10030, 0x1004A), "the 16-bit load axis"
                )
                s.awaitShownMatchesDisk(listOf(selected(CalibrationMapSlot.KFZW)))
                waitForIdle()
                assertEquals("33", tagText("kfzw-original-x-2"), "the re-read third load breakpoint")
            }
        }

    /** Guard: on the stock BIN the 2019 XDF's 16-bit definitions are read from 0x100FF too, so no other axis is left alone. */
    @Test
    fun `XDF on the stock BIN - a load write through the 8-bit KFZW names no other KFZW`() =
        xdfSession(withKp = false) { s, _ ->
            val stock = s.bytes()
            app {
                openStep(CalibrationStepId.TORQUE_TIMING, "KFZW")
                assertKfzwShown("-10.5")
                editCell("kfzw-input-x_cell_0_2", "33")
                pageWriteButton().assertIsEnabled().performClick()
                waitForIdle()
                assertTrue(exists("write-confirm-yes"), "the write confirmation is open")
                assertTrue(!exists("kfzw-other-axis-warning"), "no other KFZW reads a different load axis on this BIN")
                onNode(hasText("No") and hasClickAction()).performClick()
                waitForIdle()
            }
            assertImage(stock, s.bytes())
        }

    /** Guard: both KFZW definitions read the rpm axis 0x100C2, so an rpm write leaves no other axis alone. */
    @Test
    fun `XDF on the 16-bit KFZW BIN - an rpm write through the 16-bit KFZW names no other KFZW`() =
        xdfSession(withKp = false, bin = BIN_16BIT, loadAt = KFZW_X_16BIT) { s, _ ->
            val stock = s.bytes()
            app {
                openStep(CalibrationStepId.TORQUE_TIMING, "KFZW")
                assertEquals("5000.00", tagText("kfzw-output-y_cell_0_12"), "the stock 13th rpm breakpoint")
                editCell("kfzw-output-y_cell_0_12", "4760")
                pageWriteButton().assertIsEnabled().performClick()
                waitForIdle()
                assertTrue(exists("write-confirm-yes"), "the write confirmation is open")
                assertTrue(!exists("kfzw-other-axis-warning"), "both KFZW read the same rpm axis")
                onNode(hasText("No") and hasClickAction()).performClick()
                waitForIdle()
            }
            assertImage(stock, s.bytes())
        }

    // ── helpers ───────────────────────────────────────────────────────────

    private fun publicFixture(relative: String): File =
        ReplayFixtures.file(relative).also { assertTrue(it.isFile, "Public fixture missing: ${it.path}") }

    private fun ComposeUiTest.openSwitchMapsAndAddKfzwPair() {
        openStep(CalibrationStepId.TORQUE_TIMING, "KFZW")
        // Select scalar 1x1 KVB for KFMIOP on MED17 to enter multi-switch-map mode through real UI.
        openStep(CalibrationStepId.TORQUE_TIMING, "KFLMIOP")
        onNodeWithTag("torque-timing-select-map").performClick()
        waitForIdle()
        onNodeWithText("Select KFLMIOP Map").assertExists()
        onNode(hasSetTextAction() and hasText("Filter")).performTextReplacement("KVB")
        waitForIdle()
        onNodeWithTag("map-picker-item-KVB").performClick()
        onNodeWithTag("map-picker-set").performClick()
        waitForIdle()
        openStep(CalibrationStepId.TORQUE_TIMING, "KFZW")
        addSwitchMap("KFZW")
        addSwitchMap("KFZW2")
    }

    private fun ComposeUiTest.addSwitchMap(table: String) {
        onNode(hasText("+ Add Switch Map") and hasClickAction()).performClick()
        waitForIdle()
        onNodeWithText("Add Switch Map").assertExists()
        onNode(hasSetTextAction() and hasText("Filter")).performTextReplacement(table)
        waitForIdle()
        val row = hasTestTag("map-picker-item-$table")
        runCatching { onNodeWithTag("map-picker-list").performScrollToNode(row) }
        waitForIdle()
        onNode(row).performClick()
        onNodeWithTag("map-picker-set").performClick()
        waitForIdle()
    }

    private fun ComposeUiTest.selectedPill(name: String): Boolean =
        onAllNodesWithTag("torque-timing-pill-${name.lowercase()}").fetchSemanticsNodes()
            .any { it.config.getOrNull(SemanticsProperties.Selected) == true }

    /** Picks the 8-bit "KFZW: Ignition angle map" in the KFZW picker, not the 16-bit variants listed beside it. */
    private fun ComposeUiTest.pickKfzw8Bit() {
        onAllNodes(hasText("Select Map") and hasClickAction())[0].performClick()
        waitForIdle()
        val row = hasTestTag("map-picker-item-KFZW") and hasText("KFZW: Ignition angle map - ", substring = true)
        runCatching { onNodeWithTag("map-picker-list").performScrollToNode(row) }
        waitForIdle()
        onNode(row).performClick()
        onNodeWithTag("map-picker-set").performClick()
        waitForIdle()
        val kfzw = selected(CalibrationMapSlot.KFZW)
        assertEquals(KFZW_Z to KFZW_X, kfzw.zAxis.address to kfzw.xAxis?.address, "the 8-bit KFZW is selected")
    }

    /** What the open write confirmation shows, for a failure message. */
    private fun ComposeUiTest.dialogTexts(): List<String> =
        onAllNodes(hasText("", substring = true), useUnmergedTree = true).fetchSemanticsNodes()
            .flatMap { it.config.getOrNull(SemanticsProperties.Text).orEmpty() }.map { it.text }.filter { it.length > 20 }

    /** The 2019 XDF and the BIN, the MBox profile applied, and with [withKp] a copy of the KP beside them. */
    private fun xdfSession(
        withKp: Boolean, bin: String = BIN, loadAt: Int = KFZW_X, block: (ReplaySession, File) -> Unit
    ) = ConfigurationW6.withOwnPreferences {
        val xdf = publicFixture(XDF)
        AxisRescalerKfzwSession.open(AxisRescalerKfzwSession.ME7, xdf, publicFixture(bin)).use { s ->
            assertTrue(s.xdfLoaded, "the app never finished loading ${xdf.name}")
            if (withKp) addKp(s) else awaitNoKp(s)
            val kfzw = AxisRescalerKfzwSession.kfzwDefinition()
            assertEquals(KFZW_Z to loadAt, kfzw.zAxis.address to kfzw.xAxis?.address, "the profile's KFZW is selected")
            block(s, xdf)
        }
    }

    /** `xxd -s 0x100ff -l 12` = 0d 18 24 34 43 ...; `xxd -s 0x11c04 -l 4` = 81 81 81 01. */
    private fun assertLoadBreakpointPremise(stock: ByteArray) {
        assertEquals(0x24 to 0x34, stock.u8(LOAD_2) to stock.u8(LOAD_2 + 1), "load breakpoints 27 and 39")
        assertEquals(0x81 to 0x01, stock.u8(KFZWMS_CELL) to stock.u8(KFZWMS_CELL + 1), "KFZWMS z[7][2] and z[7][3]")
    }

    /** Loads a private copy of the KP beside the open XDF and waits for a map only the KP adds. */
    private fun addKp(s: ReplaySession) {
        val kp = publicFixture(KP)
        val kpCopy = kp.copyTo(File(s.binFile.parentFile, kp.name), overwrite = true)
        s.fixture.controller.switchDefinitionFile(kp = kpCopy, clearMapsOnNew = false)
        ConfigurationW6.awaitKpDefinitions(kp)
        awaitMapList("the app never added the KP's maps") { names -> "KFZW 16" in names }
        s.awaitShownMatchesDisk()
    }

    private fun awaitNoKp(s: ReplaySession) {
        awaitMapList("a KP's maps are still shown") { names -> "KFZW 16" !in names }
        s.awaitShownMatchesDisk()
    }

    /** Waits until the map list holds the KP's maps only, not also an XDF's left over from the session before. */
    private fun awaitKpMapListOnly(s: ReplaySession) {
        val kpNames = s.fixture.calibration.state.value.kpDefinitions.mapTo(HashSet()) { it.name }
        awaitMapList("the maps of an earlier session are still shown") { names -> kpNames.containsAll(names) }
        s.awaitShownMatchesDisk()
    }

    private fun awaitMapList(what: String, predicate: (Set<String>) -> Boolean) {
        val deadline = System.currentTimeMillis() + ReplayHarness.DEFAULT_TIMEOUT_MS
        while (ReplayHarness.currentFixture().tables.mapTo(HashSet()) { it.first.tableName }.let { it.isEmpty() || !predicate(it) }) {
            assertTrue(System.currentTimeMillis() < deadline, what)
            Thread.sleep(50)
        }
    }

    /** The KP and the BIN on an isolated car, no XDF, and no map selected. */
    private fun kpOnly(
        kp: File = publicFixture(KP),
        platform: EcuPlatform = EcuPlatform.ME7,
        block: (ReplaySession) -> Unit
    ) = ConfigurationW6.withOwnPreferences {
        ConfigurationW6.openKp(kp, publicFixture(BIN), family = platform).use { s ->
            val state = s.fixture.calibration.state.value
            assertTrue(state.xdfDefinitions.isEmpty(), "no XDF is open")
            if (platform == EcuPlatform.MED17) {
                assertEquals(domain.model.platform.CalibrationPlatform.MED17_DS1, state.platformPair.definition, "the KP has a switch table")
            }
            awaitKpMapListOnly(s)
            assertNull(s.fixture.findMap(CalibrationMapSlot.KFZW), "no map is selected before the user picks one")
            block(s)
        }
    }

    private fun reopened(
        s: ReplaySession,
        kp: File = publicFixture(KP),
        platform: EcuPlatform = EcuPlatform.ME7,
        block: (ReplaySession) -> Unit
    ) {
        DraftSessions.reopenSameCar(s)
        assertEquals(platform, s.fixture.openCar?.family, "platform preserved across reopen")
        ConfigurationW6.awaitKpDefinitions(kp)
        awaitKpMapListOnly(s)
        block(s)
    }

    private fun parsed(name: String) = ReplayHarness.currentFixture().tables.first { (def, _) -> def.tableName == name }.second

    private fun app(
        onConfiguration: Boolean = false, chooser: FakeFileChooser = FakeFileChooser(), test: ComposeUiTest.() -> Unit
    ) {
        val navState = NavigationState()
        if (!onConfiguration) navState.openStep(CalibrationStepId.INJECTORS)
        runReplayUiTest(size = WINDOW, testTimeout = 10.minutes) {
            setContent {
                CompositionLocalProvider(
                    LocalClipboardManager provides InMemoryClipboard(),
                    LocalFileChooser provides chooser
                ) { MxTAppWithCar(navState) }
            }
            waitForIdle()
            if (onConfiguration) openRail("Setup")
            test()
        }
    }

    private fun ComposeUiTest.openKfzwAndSelect() {
        openStep(CalibrationStepId.TORQUE_TIMING, "KFZW")
        assertEquals(1, count(NOTHING_SELECTED), "no KFZW is selected yet")
        openStep(CalibrationStepId.TORQUE_TIMING, "KFMIOP")
        assertEquals(1, count(NOTHING_SELECTED), "no KFMIOP is selected yet")
        openStep(CalibrationStepId.TORQUE_TIMING, "KFZW")
        pick(0, "Select KFZW Map", "KFZW")
        pick(1, "Select KFMIOP Map", "KFMIOP")
        val kfzw = selected(CalibrationMapSlot.KFZW)
        assertEquals(KFZW_Z to KFZW_X, kfzw.zAxis.address to kfzw.xAxis?.address, "the 8-bit KFZW is selected")
        assertEquals(0, count(NOTHING_SELECTED), "the screen names both maps")
    }

    /** 0x100FF = 0d ... ff x 0.75 = 9.75 ... 191.25; 0x100C2 = 0b x 40 = 440; 0x11C72 = 22 x 0.75 = 25.5. */
    private fun ComposeUiTest.assertKfzwShown(cell: String, lastLoad: String = "191.25") {
        assertEquals("9.75", tagText("kfzw-calculated-x-0"), "KFZW first load breakpoint")
        assertEquals(lastLoad, tagText("kfzw-calculated-x-11"), "KFZW last load breakpoint")
        assertEquals("440", tagText("kfzw-calculated-y-0"), "KFZW first rpm breakpoint")
        assertEquals("25.5", tagText("kfzw-calculated-cell-0-0"), "KFZW z[0][0]")
        assertEquals(cell, tagText("kfzw-calculated-cell-0-8"), "KFZW z[0][8]")
    }

    /**
     * Picks [table] in the picker titled [title]. A Torque & Timing map is picked on its own pill, after which the
     * pill that was open is opened again; any other page has its pickers in order, and [button] is which one.
     */
    private fun ComposeUiTest.pick(button: Int, title: String, table: String) {
        val pill = title.removePrefix("Select ").removeSuffix(" Map")
        val back = TORQUE_PILLS.firstOrNull { selectedPill(it) }
        if (back != null && pill in TORQUE_PILLS) {
            if (pill != back) openStep(CalibrationStepId.TORQUE_TIMING, pill)
            onNodeWithTag("torque-timing-select-map").performClick()
        } else {
            onAllNodes(hasText("Select Map") and hasClickAction())[button].performClick()
        }
        waitForIdle()
        onNodeWithText(title).assertExists()
        val row = hasTestTag("map-picker-item-$table")
        runCatching { onNodeWithTag("map-picker-list").performScrollToNode(row) }
        waitForIdle()
        val empty = onAllNodes(hasText("definitions", substring = true), useUnmergedTree = true).fetchSemanticsNodes()
            .flatMap { it.config.getOrNull(SemanticsProperties.Text).orEmpty() }.map { it.text }
        assertTrue(
            onAllNodes(row).fetchSemanticsNodes().isNotEmpty(),
            "'$title' does not offer the KP's map '$table'. The picker says: $empty"
        )
        onNode(row).performClick()
        onNodeWithTag("map-picker-set").performClick()
        waitForIdle()
        if (back != null && pill in TORQUE_PILLS && pill != back) openStep(CalibrationStepId.TORQUE_TIMING, back)
    }

    private fun selected(slot: CalibrationMapSlot) =
        assertNotNull(ReplayHarness.currentFixture().findMap(slot), "no map is selected").first

    private fun ComposeUiTest.count(text: String): Int =
        onAllNodes(hasText(text), useUnmergedTree = true).fetchSemanticsNodes().size

    private fun ComposeUiTest.exists(tag: String): Boolean =
        onAllNodes(hasTestTag(tag), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()

    private fun ComposeUiTest.listedMaps(): List<String> {
        fun texts(node: SemanticsNode): List<String> =
            node.config.getOrNull(SemanticsProperties.Text).orEmpty().map { it.text } + node.children.flatMap(::texts)
        val list = onNodeWithTag("shared-axis-affected-list", useUnmergedTree = true).fetchSemanticsNode()
        return texts(list).joinToString("\n").split("•").map { it.trim() }.filter { it.isNotEmpty() }
    }

    private fun assertImage(want: ByteArray, got: ByteArray) {
        val expected = SweepOracles.expectedChecksummedImage(want)
        assertEquals(
            ReplayOracles.changedOffsets(expected, got).map { "0x${it.toString(16)}" }, emptyList(),
            "bytes that differ from the expected checksummed BIN"
        )
        assertContentEquals(expected, got)
    }

    private fun ByteArray.u8(at: Int) = this[at].toInt() and 0xFF

    private fun ByteArray.putHex(at: Int, hex: String) {
        for (i in 0 until hex.length / 2) {
            this[at + i] = hex.substring(i * 2, i * 2 + 2).toInt(16).toByte()
        }
    }
}

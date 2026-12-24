package ui.screens.replay

import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.runDesktopComposeUiTest
import org.junit.jupiter.api.Tag
import support.Med17RealWiringTestBase
import support.typeKfmiopTargetBoost
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Bug #15 follow-up: refuse, do not clamp (Admiral ruling).
 *
 * The method keeps its #133 name (it pinned a successful, clamped write) so the
 * verify script pairs it as an edited test. KFMIOP torque is stored 16-bit
 * unsigned, X*0.00152587890625, so the largest encodable value is
 * 65535 * 100 / 65536 = 99.99847412109375 %. The 404E 5200 mbar target boost
 * (MAP sensor max 3500 mbar from the RS3 profile; the PLSOL FR fix moved the count from 56 to 53) calculates 53 cells above
 * it. The screen must refuse the write, name every one of those cells with its
 * value, give the maximum, point at MDNORM (the torque scale), and leave the
 * BIN byte-identical.
 *
 * The cells below come from the offline derivation
 * src/test/resources/kfmiop/derive_kfmiop_5200_refusal.py (XDF text + stock BIN
 * bytes + the documented rlsol and KFMIOP rescale relations; no MxT code).
 *
 * Only selectors that existed before #133 are used (field label, button text),
 * so on older code the first failure is the missing refusal.
 */
@OptIn(ExperimentalTestApi::class)
@Tag("replay")
class ReplayKfmiopWrite5200Test : Med17RealWiringTestBase() {

    @Test
    fun kfmiop5200mbarWritesSuccessfullyWithTorqueCap() {
        val preWriteHash = sha256(tempBinFile)

        runDesktopComposeUiTest(width = 1600, height = 1200) {
            setFixtureContent { ui.screens.kfmiop.KfmiopScreen() }
            waitForIdle()
            typeKfmiopTargetBoost("5200")

            val shown = onAllNodes(hasText("exceeds the maximum encodable", substring = true), useUnmergedTree = true)
                .fetchSemanticsNodes()
            assertEquals(1, shown.size, "the screen must refuse the 5200 mbar KFLMIOP and say why")
            val reason = shown.single().config[SemanticsProperties.Text].joinToString("") { it.text }

            val missing = EXPECTED_CELLS.filterNot { it in reason }
            assertTrue(missing.isEmpty(), "reason must list every cell above the maximum; missing $missing in: $reason")
            assertEquals(
                EXPECTED_CELLS.size, Regex("rpm, ").findAll(reason).count(),
                "reason must list exactly the cells above the maximum: $reason"
            )
            assertTrue("53 cell(s)" in reason, reason)
            assertTrue("99.998 %" in reason, "reason must give the encodable maximum: $reason")
            assertTrue("MDNORM" in reason && "torque scale" in reason, "reason must point at MDNORM: $reason")
            assertTrue("reduce the target" in reason, reason)
            assertFalse("more)" in reason || "…" in reason, "the cell list must not be truncated: $reason")
            assertFalse("capped" in reason, "nothing is capped any more")

            onNode(hasText("Write KFLMIOP + KFLMIRL to Rev. 1") and hasClickAction()).assertIsNotEnabled()
        }

        assertEquals(preWriteHash, sha256(tempBinFile), "a refused write must leave the BIN byte-identical")
    }

    private companion object {
        /** All 53 cells above 99.998474 %, from the offline derivation, one rpm row per line. */
        val EXPECTED_CELLS = listOf(
            "(750 rpm, 513.4 % load) = 102.408 %",
            "(850 rpm, 513.4 % load) = 104.435 %",
            "(1000 rpm, 513.4 % load) = 107.447 %",
            "(1250 rpm, 473.9 % load) = 104.263 %", "(1250 rpm, 513.4 % load) = 112.339 %",
            "(1500 rpm, 473.9 % load) = 108.731 %", "(1500 rpm, 513.4 % load) = 116.917 %",
            "(1750 rpm, 473.9 % load) = 113.532 %", "(1750 rpm, 513.4 % load) = 120.909 %",
            "(2000 rpm, 434.4 % load) = 107.895 %", "(2000 rpm, 473.9 % load) = 118.334 %", "(2000 rpm, 513.4 % load) = 124.901 %",
            "(2500 rpm, 394.9 % load) = 108.237 %", "(2500 rpm, 434.4 % load) = 116.793 %", "(2500 rpm, 473.9 % load) = 123.976 %", "(2500 rpm, 513.4 % load) = 130.528 %",
            "(3000 rpm, 394.9 % load) = 113.050 %", "(3000 rpm, 434.4 % load) = 120.301 %", "(3000 rpm, 473.9 % load) = 127.024 %", "(3000 rpm, 513.4 % load) = 134.093 %",
            "(3500 rpm, 394.9 % load) = 116.462 %", "(3500 rpm, 434.4 % load) = 123.155 %", "(3500 rpm, 473.9 % load) = 129.801 %", "(3500 rpm, 513.4 % load) = 136.519 %",
            "(4000 rpm, 394.9 % load) = 119.351 %", "(4000 rpm, 434.4 % load) = 126.158 %", "(4000 rpm, 473.9 % load) = 132.130 %", "(4000 rpm, 513.4 % load) = 138.389 %",
            "(4500 rpm, 306.0 % load) = 100.913 %", "(4500 rpm, 394.9 % load) = 121.704 %", "(4500 rpm, 434.4 % load) = 128.092 %", "(4500 rpm, 473.9 % load) = 133.976 %", "(4500 rpm, 513.4 % load) = 140.203 %",
            "(5500 rpm, 306.0 % load) = 102.077 %", "(5500 rpm, 394.9 % load) = 123.459 %", "(5500 rpm, 434.4 % load) = 130.882 %", "(5500 rpm, 473.9 % load) = 137.584 %", "(5500 rpm, 513.4 % load) = 144.161 %",
            "(6000 rpm, 306.0 % load) = 104.263 %", "(6000 rpm, 394.9 % load) = 124.076 %", "(6000 rpm, 434.4 % load) = 131.545 %", "(6000 rpm, 473.9 % load) = 138.818 %", "(6000 rpm, 513.4 % load) = 146.042 %",
            "(6500 rpm, 306.0 % load) = 105.491 %", "(6500 rpm, 394.9 % load) = 124.188 %", "(6500 rpm, 434.4 % load) = 132.034 %", "(6500 rpm, 473.9 % load) = 139.931 %", "(6500 rpm, 513.4 % load) = 147.822 %",
            "(7000 rpm, 306.0 % load) = 105.724 %", "(7000 rpm, 394.9 % load) = 124.216 %", "(7000 rpm, 434.4 % load) = 132.566 %", "(7000 rpm, 473.9 % load) = 141.030 %", "(7000 rpm, 513.4 % load) = 149.548 %"
        )
    }
}

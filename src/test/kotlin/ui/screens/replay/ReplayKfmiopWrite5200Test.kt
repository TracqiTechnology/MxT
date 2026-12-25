package ui.screens.replay

import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.performTextReplacement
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
            setFixtureContent { ui.screens.torquetiming.TorqueTimingScreen(navState = null, initialPill = ui.screens.torquetiming.TorqueTimingPill.KFMIOP) }
            waitForIdle()
            onNode(androidx.compose.ui.test.hasTestTag("kfmiop-desired-map-pressure")).performTextReplacement("3500")
            onNode(androidx.compose.ui.test.hasTestTag("kfmiop-desired-boost-pressure")).performTextReplacement("5200")
            waitForIdle()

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

            onNode(hasText("Write", substring = true) and hasClickAction()).assertIsNotEnabled()
        }

        assertEquals(preWriteHash, sha256(tempBinFile), "a refused write must leave the BIN byte-identical")
    }

    private companion object {
        /** All 53 cells above 99.998474 %, from the offline derivation, one rpm row per line. */
        val EXPECTED_CELLS = listOf(
            "(750 rpm, 505.2 % load) = 102.419 %",
            "(850 rpm, 505.2 % load) = 104.446 %",
            "(1000 rpm, 505.2 % load) = 107.458 %",
            "(1250 rpm, 466.3 % load) = 104.275 %", "(1250 rpm, 505.2 % load) = 112.351 %",
            "(1500 rpm, 466.3 % load) = 108.743 %", "(1500 rpm, 505.2 % load) = 116.929 %",
            "(1750 rpm, 466.3 % load) = 113.544 %", "(1750 rpm, 505.2 % load) = 120.922 %",
            "(2000 rpm, 427.5 % load) = 107.906 %", "(2000 rpm, 466.3 % load) = 118.346 %", "(2000 rpm, 505.2 % load) = 124.915 %",
            "(2500 rpm, 388.6 % load) = 108.249 %", "(2500 rpm, 427.5 % load) = 116.806 %", "(2500 rpm, 466.3 % load) = 123.989 %", "(2500 rpm, 505.2 % load) = 130.541 %",
            "(3000 rpm, 388.6 % load) = 113.062 %", "(3000 rpm, 427.5 % load) = 120.314 %", "(3000 rpm, 466.3 % load) = 127.038 %", "(3000 rpm, 505.2 % load) = 134.107 %",
            "(3500 rpm, 388.6 % load) = 116.474 %", "(3500 rpm, 427.5 % load) = 123.169 %", "(3500 rpm, 466.3 % load) = 129.815 %", "(3500 rpm, 505.2 % load) = 136.534 %",
            "(4000 rpm, 388.6 % load) = 119.363 %", "(4000 rpm, 427.5 % load) = 126.172 %", "(4000 rpm, 466.3 % load) = 132.144 %", "(4000 rpm, 505.2 % load) = 138.404 %",
            "(4500 rpm, 301.2 % load) = 100.924 %", "(4500 rpm, 388.6 % load) = 121.717 %", "(4500 rpm, 427.5 % load) = 128.105 %", "(4500 rpm, 466.3 % load) = 133.990 %", "(4500 rpm, 505.2 % load) = 140.218 %",
            "(5500 rpm, 301.2 % load) = 102.087 %", "(5500 rpm, 388.6 % load) = 123.473 %", "(5500 rpm, 427.5 % load) = 130.896 %", "(5500 rpm, 466.3 % load) = 137.599 %", "(5500 rpm, 505.2 % load) = 144.177 %",
            "(6000 rpm, 301.2 % load) = 104.275 %", "(6000 rpm, 388.6 % load) = 124.090 %", "(6000 rpm, 427.5 % load) = 131.559 %", "(6000 rpm, 466.3 % load) = 138.833 %", "(6000 rpm, 505.2 % load) = 146.058 %",
            "(6500 rpm, 301.2 % load) = 105.502 %", "(6500 rpm, 388.6 % load) = 124.202 %", "(6500 rpm, 427.5 % load) = 132.048 %", "(6500 rpm, 466.3 % load) = 139.946 %", "(6500 rpm, 505.2 % load) = 147.838 %",
            "(7000 rpm, 301.2 % load) = 105.735 %", "(7000 rpm, 388.6 % load) = 124.229 %", "(7000 rpm, 427.5 % load) = 132.580 %", "(7000 rpm, 466.3 % load) = 141.046 %", "(7000 rpm, 505.2 % load) = 149.563 %"
        )
    }
}

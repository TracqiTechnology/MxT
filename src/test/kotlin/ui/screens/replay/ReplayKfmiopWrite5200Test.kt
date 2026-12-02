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
 * (MAP sensor max 3500 mbar from the RS3 profile) calculates 56 cells above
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
            setContent { ui.screens.kfmiop.KfmiopScreen() }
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
            assertTrue("56 cell(s)" in reason, reason)
            assertTrue("99.998 %" in reason, "reason must give the encodable maximum: $reason")
            assertTrue("MDNORM" in reason && "torque scale" in reason, "reason must point at MDNORM: $reason")
            assertTrue("reduce the target" in reason, reason)
            assertFalse("more)" in reason || "…" in reason, "the cell list must not be truncated: $reason")
            assertFalse("capped" in reason, "nothing is capped any more")

            onNode(hasText("Write KFLMIOP") and hasClickAction()).assertIsNotEnabled()
        }

        assertEquals(preWriteHash, sha256(tempBinFile), "a refused write must leave the BIN byte-identical")
    }

    private companion object {
        /** All 56 cells above 99.998474 %, from the offline derivation, one rpm row per line. */
        val EXPECTED_CELLS = listOf(
            "(750 rpm, 496.0 % load) = 104.167 %",
            "(850 rpm, 496.0 % load) = 106.229 %",
            "(1000 rpm, 457.8 % load) = 101.654 %", "(1000 rpm, 496.0 % load) = 109.292 %",
            "(1250 rpm, 457.8 % load) = 106.054 %", "(1250 rpm, 496.0 % load) = 114.269 %",
            "(1500 rpm, 457.8 % load) = 110.599 %", "(1500 rpm, 496.0 % load) = 118.925 %",
            "(1750 rpm, 419.7 % load) = 101.694 %", "(1750 rpm, 457.8 % load) = 115.482 %", "(1750 rpm, 496.0 % load) = 122.986 %",
            "(2000 rpm, 381.5 % load) = 100.708 %", "(2000 rpm, 419.7 % load) = 109.748 %", "(2000 rpm, 457.8 % load) = 120.366 %", "(2000 rpm, 496.0 % load) = 127.047 %",
            "(2500 rpm, 381.5 % load) = 110.096 %", "(2500 rpm, 419.7 % load) = 118.799 %", "(2500 rpm, 457.8 % load) = 126.105 %", "(2500 rpm, 496.0 % load) = 132.769 %",
            "(3000 rpm, 381.5 % load) = 114.992 %", "(3000 rpm, 419.7 % load) = 122.367 %", "(3000 rpm, 457.8 % load) = 129.206 %", "(3000 rpm, 496.0 % load) = 136.396 %",
            "(3500 rpm, 381.5 % load) = 118.462 %", "(3500 rpm, 419.7 % load) = 125.271 %", "(3500 rpm, 457.8 % load) = 132.030 %", "(3500 rpm, 496.0 % load) = 138.864 %",
            "(4000 rpm, 381.5 % load) = 121.400 %", "(4000 rpm, 419.7 % load) = 128.325 %", "(4000 rpm, 457.8 % load) = 134.399 %", "(4000 rpm, 496.0 % load) = 140.766 %",
            "(4500 rpm, 295.7 % load) = 102.647 %", "(4500 rpm, 381.5 % load) = 123.795 %", "(4500 rpm, 419.7 % load) = 130.292 %", "(4500 rpm, 457.8 % load) = 136.277 %", "(4500 rpm, 496.0 % load) = 142.611 %",
            "(5500 rpm, 295.7 % load) = 103.830 %", "(5500 rpm, 381.5 % load) = 125.580 %", "(5500 rpm, 419.7 % load) = 133.130 %", "(5500 rpm, 457.8 % load) = 139.947 %", "(5500 rpm, 496.0 % load) = 146.637 %",
            "(6000 rpm, 295.7 % load) = 106.054 %", "(6000 rpm, 381.5 % load) = 126.207 %", "(6000 rpm, 419.7 % load) = 133.804 %", "(6000 rpm, 457.8 % load) = 141.203 %", "(6000 rpm, 496.0 % load) = 148.550 %",
            "(6500 rpm, 295.7 % load) = 107.302 %", "(6500 rpm, 381.5 % load) = 126.321 %", "(6500 rpm, 419.7 % load) = 134.301 %", "(6500 rpm, 457.8 % load) = 142.335 %", "(6500 rpm, 496.0 % load) = 150.361 %",
            "(7000 rpm, 295.7 % load) = 107.540 %", "(7000 rpm, 381.5 % load) = 126.349 %", "(7000 rpm, 419.7 % load) = 134.843 %", "(7000 rpm, 457.8 % load) = 143.453 %", "(7000 rpm, 496.0 % load) = 152.116 %"
        )
    }
}

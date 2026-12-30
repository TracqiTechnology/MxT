package replay

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.ComposeTimeoutException
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.isRoot
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import data.model.EcuPlatform
import data.project.CarSetup
import replay.AxisRescalerKfzwSession.table
import ui.navigation.NavigationState
import ui.screens.axisrescaler.InMemoryClipboard
import ui.theme.MxTTheme
import java.io.File
import java.security.MessageDigest
import kotlin.math.abs
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * Helpers of the tuner's MED17 404x session (KFLMIOP, KFLMIRL, KFZW): where each map
 * lives in each variant, a decoder written from the XDFs (never the app's parser),
 * the literals the session asserts and the clicks a user makes.
 *
 * Every literal comes from src/test/resources/tuner404e/derive_tuner_session.py,
 * which reads the XDF text and the BIN bytes itself and applies the documented
 * relations (rlsol, the calibration guide's KFMIOP rescale, the KFZW screen's
 * linear-and-floored load extension, the writer's pinned truncation). Re-run it
 * with --kotlin or --pairs to reproduce them.
 */
@OptIn(ExperimentalTestApi::class)
object TunerSession404e {

    const val PROFILE = "/profiles/MED17_162_RS3_TTRS_2_5T.mxtprofile.json"
    const val HOST_TAG = "tuner-host"
    private const val UI_TIMEOUT_MS = 30_000L

    private const val LOAD = 0.0234375          // XDF: X*0.0234375
    private const val TORQUE = 0.00152587890625 // XDF: X*0.00152587890625
    private const val RPM = 0.25                // XDF: X*0.25
    private const val DEGREES = 0.75            // XDF: X*0.75, signed 8 bit

    /** [count] little-endian numbers of [width] bytes at file offset [at] (XDF address - 0x980000). */
    class Region(val at: Int, val count: Int, val width: Int, val scale: Double, val signed: Boolean = false) {
        val bytes: IntRange get() = at until at + count * width

        fun raw(image: ByteArray, i: Int): Int {
            val unsigned = (0 until width).fold(0) { acc, k -> acc or ((image[at + i * width + k].toInt() and 0xff) shl (8 * k)) }
            return if (signed && unsigned >= 1 shl (8 * width - 1)) unsigned - (1 shl (8 * width)) else unsigned
        }

        fun raws(image: ByteArray) = IntArray(count) { raw(image, it) }
        fun decode(image: ByteArray) = DoubleArray(count) { raw(image, it) * scale }

        fun put(image: ByteArray, i: Int, value: Int) {
            for (k in 0 until width) image[at + i * width + k] = (value shr (8 * k)).toByte()
        }

        fun put(image: ByteArray, values: IntArray) = values.forEachIndexed { i, v -> put(image, i, v) }
    }

    class Grid(val rows: Int, val cols: Int, val z: Region, val x: Region, val y: Region) {
        fun rows(image: ByteArray): List<DoubleArray> = z.decode(image).let { flat ->
            List(rows) { r -> flat.copyOfRange(r * cols, (r + 1) * cols) }
        }

        fun table(image: ByteArray): List<List<String>> = rows(image).map { row -> row.map { table(it) } }
    }

    private fun torqueMap(z: Int, x: Int, y: Int) =
        Grid(16, 14, Region(z, 224, 2, TORQUE), Region(x, 14, 2, LOAD), Region(y, 16, 2, RPM))

    private fun fillingMap(z: Int, x: Int, y: Int) =
        Grid(16, 14, Region(z, 224, 2, LOAD), Region(x, 14, 2, TORQUE), Region(y, 16, 2, RPM))

    private fun ignitionMap(z: Int, x: Int, y: Int) =
        Grid(20, 16, Region(z, 320, 1, DEGREES, signed = true), Region(x, 16, 2, LOAD), Region(y, 20, 2, RPM))

    class Variant(
        /** KFLMIOP "Opt eng tq". */
        val iop: Grid,
        /** KFLMIRL "Tgt filling". */
        val irl: Grid,
        /** The session's KFZW, [zwTitle]: the RS3 profile's, except where [profileLeavesKfzw]. */
        val zw: Grid,
        val zwTitle: String,
        /** SHA-256 of the KFZW write dialog's sorted entries, joined by newlines. */
        val sharersSha: String
    ) {
        /** True where the profile leaves KFZW Undefined and the session selects [zwTitle] itself. */
        val profileLeavesKfzw: Boolean get() = zwTitle == STD_VALVE_LIFT
    }

    private const val MAIN_GASOLINE_0 = "Ignition GDI ex cam control/std valve lift (MAIN) Gasoline 0"
    /**
     * 404H and 404L have no "(MAIN) Gasoline 0" table, so the profile leaves their KFZW Undefined and the session
     * selects this one, IgCtl_agGDIout_GM[0], which the 404H and 404L layouts below are derived for, in the
     * Configuration picker. Changed by the fix for the name-prefix match: the profile used to fall back to it.
     */
    private const val STD_VALVE_LIFT = "Ignition GDI ex cam control/std valve lift"

    // 404A, 404E, 404G: KFLMIOP z/x/y 0x9CFCFA/0x9CFCDE/0x9CFCBE, KFLMIRL 0x9CFEFA/0x9CFEDE/0x9CFEBE,
    // KFZW 0x9F42C0/0x9D98D6/0x9D9892; BASEOFFSET 9961472 (0x980000) subtract.
    private fun variantAeg() = Variant(
        torqueMap(0x4FCFA, 0x4FCDE, 0x4FCBE), fillingMap(0x4FEFA, 0x4FEDE, 0x4FEBE),
        ignitionMap(0x742C0, 0x598D6, 0x59892), MAIN_GASOLINE_0, "7f629ada901b98eaf00938f956b7557036c927f0cdf1c2ba2c668309208b5b23"
    )

    val VARIANTS: Map<String, Variant> = mapOf(
        "404A" to variantAeg(),
        "404E" to variantAeg(),
        "404G" to variantAeg(),
        "404H" to Variant(
            torqueMap(0x577C6, 0x577AA, 0x5778A), fillingMap(0x579C6, 0x579AA, 0x5798A),
            ignitionMap(0x5CD79, 0x5FA18, 0x5F9D4), STD_VALVE_LIFT, "cab7c92cbc8c224522c848afd13548603c142974e4a7bfe9007d2d41a77d5568"
        ),
        "404J" to Variant(
            torqueMap(0x510DA, 0x510BE, 0x5109E), fillingMap(0x512DA, 0x512BE, 0x5129E),
            ignitionMap(0x733A0, 0x5ADC0, 0x5AD7C), MAIN_GASOLINE_0, "df070e38eba2e613f37dd474b5e33373e529c39f2d26c801b454dfb6b8f9c2ac"
        ),
        "404L" to Variant(
            torqueMap(0x585F2, 0x585D6, 0x585B6), fillingMap(0x587F2, 0x587D6, 0x587B6),
            ignitionMap(0x5DBB1, 0x60850, 0x6080C), STD_VALVE_LIFT, "cab7c92cbc8c224522c848afd13548603c142974e4a7bfe9007d2d41a77d5568"
        )
    )

    fun variantOf(pair: BinPair): Variant =
        VARIANTS[pair.label.substringBefore(' ')] ?: fail("$pair: no hand-derived layout for this variant")

    class Expected(
        /** Rows whose top-load torque cell (column 13) is one count above the maximum at 5200/5200 mbar. */
        val oneOverRows: IntRange,
        /** SHA-256 of the KFLMIOP x, y and z bytes, before the write and as the write must leave them. */
        val iopBefore: String,
        val iopAfter: String,
        /** KFZW column 15 (raw, signed) after the load axis goes to 475 %. */
        val zwColumn15: IntArray
    )

    val EXPECTED: Map<String, Expected> = mapOf(
        "404A stock" to Expected(
            15..15,
            "8c2babd40db6eaea95577cd108379b90c055510c83c13d90656fce8608c08626",
            "63ac7eac313b03449a1ccb5025c5ce1f40388db5cf44b05a34e9ecd4ecd8de12",
            intArrayOf(-18, -18, -18, -18, -18, -18, -12, -10, -9, -7, -5, -3, -2, -1, -1, -12, 0, 1, 2, 3)
        ),
        "404A OTS stage-2-850cc" to Expected(
            0..15,
            "eacf6ef6657e8509d49c2154a2bec3c5d0015132e01ee0edd01482f77f434f45",
            "41ba3d7bcb6a55f1930ca30498e74f7e96ff558dedebddb7d65677eda82b5eff",
            intArrayOf(-18, -18, -18, -17, -18, -18, -12, -12, -10, -8, -6, 7, -4, -3, -3, -14, -2, -2, -1, 0)
        ),
        "404A OTS stage-2-980cc" to Expected(
            0..15,
            "eacf6ef6657e8509d49c2154a2bec3c5d0015132e01ee0edd01482f77f434f45",
            "41ba3d7bcb6a55f1930ca30498e74f7e96ff558dedebddb7d65677eda82b5eff",
            intArrayOf(-18, -18, -18, -17, -18, -18, -12, -12, -10, -8, -6, 7, -4, -3, -3, -14, -2, -2, -1, 0)
        ),
        "404A OTS stage-2x-980cc" to Expected(
            0..15,
            "eacf6ef6657e8509d49c2154a2bec3c5d0015132e01ee0edd01482f77f434f45",
            "41ba3d7bcb6a55f1930ca30498e74f7e96ff558dedebddb7d65677eda82b5eff",
            intArrayOf(-18, -18, -18, -17, -18, -18, -12, -12, -10, -8, -6, 7, -4, -3, -3, -14, -2, -2, -1, 0)
        ),
        "404E stock" to Expected(
            15..15,
            "8c2babd40db6eaea95577cd108379b90c055510c83c13d90656fce8608c08626",
            "63ac7eac313b03449a1ccb5025c5ce1f40388db5cf44b05a34e9ecd4ecd8de12",
            intArrayOf(-18, -18, -18, -18, -18, -18, -12, -10, -9, -7, -5, -3, -2, -1, -1, -12, 0, 1, 2, 3)
        ),
        "404E OTS stage-1" to Expected(
            0..15,
            "eacf6ef6657e8509d49c2154a2bec3c5d0015132e01ee0edd01482f77f434f45",
            "41ba3d7bcb6a55f1930ca30498e74f7e96ff558dedebddb7d65677eda82b5eff",
            intArrayOf(-18, -18, -18, -17, -18, -18, -12, -12, -10, -8, -6, 7, -4, -3, -3, -14, -2, -2, -1, 0)
        ),
        "404E OTS stage-2" to Expected(
            0..15,
            "eacf6ef6657e8509d49c2154a2bec3c5d0015132e01ee0edd01482f77f434f45",
            "41ba3d7bcb6a55f1930ca30498e74f7e96ff558dedebddb7d65677eda82b5eff",
            intArrayOf(-18, -18, -18, -17, -18, -18, -12, -12, -10, -8, -6, 7, -4, -3, -3, -14, -2, -2, -1, 0)
        ),
        "404E OTS stage-2-850cc" to Expected(
            0..15,
            "eacf6ef6657e8509d49c2154a2bec3c5d0015132e01ee0edd01482f77f434f45",
            "41ba3d7bcb6a55f1930ca30498e74f7e96ff558dedebddb7d65677eda82b5eff",
            intArrayOf(-18, -18, -18, -17, -18, -18, -12, -12, -10, -8, -6, 7, -4, -3, -3, -14, -2, -2, -1, 0)
        ),
        "404E OTS stage-2-980cc" to Expected(
            0..15,
            "eacf6ef6657e8509d49c2154a2bec3c5d0015132e01ee0edd01482f77f434f45",
            "41ba3d7bcb6a55f1930ca30498e74f7e96ff558dedebddb7d65677eda82b5eff",
            intArrayOf(-18, -18, -18, -17, -18, -18, -12, -12, -10, -8, -6, 7, -4, -3, -3, -14, -2, -2, -1, 0)
        ),
        "404E OTS stage-2x-850cc" to Expected(
            0..15,
            "eacf6ef6657e8509d49c2154a2bec3c5d0015132e01ee0edd01482f77f434f45",
            "41ba3d7bcb6a55f1930ca30498e74f7e96ff558dedebddb7d65677eda82b5eff",
            intArrayOf(-18, -18, -18, -17, -18, -18, -12, -12, -10, -8, -6, 7, -4, -3, -3, -14, -2, -2, -1, 0)
        ),
        "404E OTS stage-2x-980cc" to Expected(
            0..15,
            "eacf6ef6657e8509d49c2154a2bec3c5d0015132e01ee0edd01482f77f434f45",
            "41ba3d7bcb6a55f1930ca30498e74f7e96ff558dedebddb7d65677eda82b5eff",
            intArrayOf(-18, -18, -18, -17, -18, -18, -12, -12, -10, -8, -6, 7, -4, -3, -3, -14, -2, -2, -1, 0)
        ),
        "404E OTS stage-3-alpha" to Expected(
            0..15,
            "eacf6ef6657e8509d49c2154a2bec3c5d0015132e01ee0edd01482f77f434f45",
            "41ba3d7bcb6a55f1930ca30498e74f7e96ff558dedebddb7d65677eda82b5eff",
            intArrayOf(-18, -18, -18, -17, -18, -18, -12, -12, -10, -8, -6, 7, -4, -3, -3, -14, -2, -2, -1, 0)
        ),
        "404E OTS stage-4-alpha" to Expected(
            0..15,
            "eacf6ef6657e8509d49c2154a2bec3c5d0015132e01ee0edd01482f77f434f45",
            "41ba3d7bcb6a55f1930ca30498e74f7e96ff558dedebddb7d65677eda82b5eff",
            intArrayOf(-18, -18, -18, -17, -18, -18, -12, -12, -10, -8, -6, 7, -4, -3, -3, -14, -2, -2, -1, 0)
        ),
        "404G stock" to Expected(
            15..15,
            "8c2babd40db6eaea95577cd108379b90c055510c83c13d90656fce8608c08626",
            "63ac7eac313b03449a1ccb5025c5ce1f40388db5cf44b05a34e9ecd4ecd8de12",
            intArrayOf(-18, -18, -18, -18, -18, -18, -12, -10, -9, -7, -5, -3, -2, -1, -1, -12, 0, 1, 2, 3)
        ),
        "404H stock" to Expected(
            15..15,
            "9aeec208de66ef37cbb486c0262466d3d101d1d5a4a924ccaa1d6d3fef216113",
            "8cce4f31e71bc877fcc0eac2bf5307f492c20f12db674ed755494f5f1cb81f9f",
            intArrayOf(-18, -18, -18, -16, -18, -18, -18, -18, -18, -7, -5, -3, -2, -1, -12, -12, 0, 1, 2, 3)
        ),
        "404H OTS stage-2x-980cc" to Expected(
            0..15,
            "eacf6ef6657e8509d49c2154a2bec3c5d0015132e01ee0edd01482f77f434f45",
            "41ba3d7bcb6a55f1930ca30498e74f7e96ff558dedebddb7d65677eda82b5eff",
            intArrayOf(-18, -18, -18, -16, -18, -18, -18, -18, -18, -7, -5, -3, -2, -1, -12, -12, 0, 1, 2, 3)
        ),
        "404J stock" to Expected(
            15..15,
            "8c2babd40db6eaea95577cd108379b90c055510c83c13d90656fce8608c08626",
            "63ac7eac313b03449a1ccb5025c5ce1f40388db5cf44b05a34e9ecd4ecd8de12",
            intArrayOf(-18, -18, -18, -18, -18, -18, -12, -10, -9, -7, -5, -3, -2, -1, -1, -12, 0, 1, 2, 3)
        ),
        "404J OTS stage-2-980cc" to Expected(
            0..15,
            "eacf6ef6657e8509d49c2154a2bec3c5d0015132e01ee0edd01482f77f434f45",
            "41ba3d7bcb6a55f1930ca30498e74f7e96ff558dedebddb7d65677eda82b5eff",
            intArrayOf(-18, -18, -18, -17, -18, -18, -12, -12, -10, -8, -6, 7, -4, -3, -3, -14, -2, -2, -1, 0)
        ),
        "404J OTS stage-2x-980cc" to Expected(
            0..15,
            "eacf6ef6657e8509d49c2154a2bec3c5d0015132e01ee0edd01482f77f434f45",
            "41ba3d7bcb6a55f1930ca30498e74f7e96ff558dedebddb7d65677eda82b5eff",
            intArrayOf(-18, -18, -18, -17, -18, -18, -12, -12, -10, -8, -6, 7, -4, -3, -3, -14, -2, -2, -1, 0)
        ),
        "404L stock" to Expected(
            11..15,
            "1f8e806f59843c16f0a00421e2afd41f2e403898670a07c2025bfbd728ee17ab",
            "4e7d632d33fe8fbfbb6ba90b1ff3a9bfc65bfde67160fbf8c636a27299ace4bb",
            intArrayOf(-18, -17, -16, -13, -10, -18, -18, -18, -17, -4, -2, 0, 1, 2, -9, -9, 3, 4, 5, 6)
        ),
        "404L OTS stage-2" to Expected(
            0..15,
            "eacf6ef6657e8509d49c2154a2bec3c5d0015132e01ee0edd01482f77f434f45",
            "41ba3d7bcb6a55f1930ca30498e74f7e96ff558dedebddb7d65677eda82b5eff",
            intArrayOf(-18, -17, -16, -13, -10, -18, -18, -18, -17, -4, -2, 0, 1, 2, -9, -9, 3, 4, 5, 6)
        ),
        "404L OTS stage-2x-980cc" to Expected(
            0..15,
            "eacf6ef6657e8509d49c2154a2bec3c5d0015132e01ee0edd01482f77f434f45",
            "41ba3d7bcb6a55f1930ca30498e74f7e96ff558dedebddb7d65677eda82b5eff",
            intArrayOf(-18, -17, -16, -13, -10, -18, -18, -18, -17, -4, -2, 0, 1, 2, -9, -9, 3, 4, 5, 6)
        )
    )

    fun expectedOf(pair: BinPair): Expected = EXPECTED[pair.label] ?: fail("$pair: no hand-derived expectation")

    class Literals(
        val xBefore: IntArray, val yBefore: IntArray, val zBefore: IntArray,
        val xAfter: IntArray, val yAfter: IntArray, val zAfter: IntArray
    )

    /** 404E stock: the KFLMIOP raws before and after the write (derive_tuner_session.py --kotlin). */
    val STOCK_404E = Literals(
        xBefore = intArrayOf(0, 640, 853, 1493, 2133, 2773, 3413, 4267, 5120, 6613, 8533, 9387, 10240, 11093),
        yBefore = intArrayOf(3000, 3400, 4000, 5000, 6000, 7000, 8000, 10000, 12000, 14000, 16000, 18000, 22000, 24000, 26000, 28000),
        zBefore = intArrayOf(
            0, 2053, 3263, 7780, 11884, 15206, 18686, 22274, 25299, 30269, 36248, 38993, 41863, 44813,
            0, 2010, 3313, 7826, 12017, 15607, 19210, 22639, 25511, 30605, 36761, 39613, 42609, 45700,
            0, 2168, 3511, 7822, 12011, 15920, 19922, 23160, 25778, 31119, 37551, 40566, 43732, 47018,
            0, 2580, 4013, 8667, 12430, 16242, 20294, 24011, 26249, 31952, 38738, 41768, 45625, 49159,
            0, 2885, 4245, 8596, 12661, 16503, 20472, 24900, 27086, 32679, 39500, 42989, 47580, 51162,
            0, 3102, 4449, 8730, 12727, 16547, 20471, 25372, 28174, 33338, 39862, 43749, 49681, 52909,
            0, 3319, 4653, 8863, 12794, 16591, 20469, 25845, 29659, 35912, 43325, 47214, 51782, 54656,
            0, 3464, 4825, 9113, 13267, 16969, 21875, 26906, 31367, 38883, 47364, 51108, 54251, 57118,
            0, 3331, 4675, 8953, 13175, 17040, 21302, 27083, 32577, 40522, 49470, 52643, 55585, 58678,
            0, 3806, 5154, 9334, 13418, 17380, 21718, 27437, 33097, 41857, 50963, 53892, 56800, 59740,
            0, 4082, 5453, 9695, 13745, 17744, 22412, 28164, 33557, 42847, 52227, 55206, 57819, 60558,
            0, 4359, 5823, 10223, 14302, 18200, 23040, 29073, 34529, 44159, 53257, 56052, 58627, 61352,
            0, 4501, 5995, 10483, 14718, 19086, 24031, 30390, 36236, 44668, 54025, 57273, 60206, 63084,
            0, 4437, 5938, 10505, 14889, 19655, 24941, 31527, 37368, 45625, 54295, 57563, 60746, 63907,
            0, 4163, 5610, 10221, 15337, 20928, 26470, 32872, 38431, 46162, 54344, 57777, 61233, 64686,
            0, 3819, 5165, 9518, 14511, 20691, 26663, 33083, 38431, 46264, 54356, 58010, 61714, 65441
        ),
        // PLSOL FR fix: re-derived from the Funktionsrahmen (rl without pirg and with psagr 250 before); was top 21161 = 495.98 %.
        xAfter = intArrayOf(0, 1244, 1657, 2901, 4145, 5388, 6632, 8291, 9948, 12849, 16580, 18239, 19897, 21554),
        yAfter = intArrayOf(3000, 3400, 4000, 5000, 6000, 7000, 8000, 10000, 12000, 14000, 16000, 18000, 22000, 24000, 26000, 36000),
        zAfter = intArrayOf(
            0, 2056, 3268, 7791, 11901, 15228, 18713, 22306, 25336, 30313, 36301, 39050, 41924, 44878,
            0, 2013, 3318, 7837, 12034, 15630, 19238, 22672, 25548, 30649, 36814, 39671, 42671, 45766,
            0, 2171, 3516, 7833, 12028, 15943, 19951, 23194, 25815, 31164, 37606, 40625, 43795, 47086,
            0, 2584, 4019, 8680, 12448, 16266, 20323, 24046, 26287, 31998, 38794, 41829, 45691, 49230,
            0, 2889, 4251, 8608, 12679, 16527, 20502, 24936, 27125, 32726, 39557, 43051, 47649, 51236,
            0, 3107, 4455, 8743, 12745, 16571, 20501, 25409, 28215, 33386, 39920, 43813, 49753, 52986,
            0, 3324, 4660, 8876, 12813, 16615, 20499, 25883, 29702, 35964, 43388, 47283, 51857, 54735,
            0, 3469, 4832, 9126, 13286, 16994, 21907, 26945, 31413, 38939, 47433, 51182, 54330, 57201,
            0, 3336, 4682, 8966, 13194, 17065, 21333, 27122, 32624, 40581, 49542, 52719, 55666, 58763,
            0, 3812, 5161, 9348, 13437, 17405, 21750, 27477, 33145, 41918, 51037, 53970, 56882, 59827,
            0, 4088, 5461, 9709, 13765, 17770, 22445, 28205, 33606, 42909, 52303, 55286, 57903, 60646,
            0, 4365, 5831, 10238, 14323, 18226, 23073, 29115, 34579, 44223, 53334, 56133, 58712, 61441,
            0, 4508, 6004, 10498, 14739, 19114, 24066, 30434, 36289, 44733, 54103, 57356, 60293, 63176,
            0, 4443, 5947, 10520, 14911, 19684, 24977, 31573, 37422, 45691, 54374, 57647, 60834, 64000,
            0, 4169, 5618, 10236, 15359, 20958, 26508, 32920, 38487, 46229, 54423, 57861, 61322, 64780,
            0, 3825, 5172, 9532, 14532, 20721, 26702, 33131, 38487, 46331, 54435, 58094, 61804, 65535
        )
    )

    /** 404E stage-1: the KFLMIOP raws before and after the write (derive_tuner_session.py --kotlin). */
    val STAGE_1_404E = Literals(
        xBefore = intArrayOf(0, 640, 853, 1493, 2133, 2773, 3413, 4267, 5120, 6827, 9387, 11947, 14507, 17067),
        yBefore = intArrayOf(3000, 3400, 4000, 5000, 6000, 7000, 8000, 10000, 12000, 14000, 16000, 18000, 22000, 24000, 26000, 28000),
        zBefore = intArrayOf(
            0, 1435, 2287, 5480, 8210, 10704, 13068, 15505, 17735, 21629, 27281, 34037, 40554, 65535,
            0, 1409, 2320, 5513, 8343, 10955, 13476, 15744, 17906, 21879, 27721, 34604, 40732, 65535,
            0, 1520, 2458, 5523, 8332, 11232, 13979, 16063, 18143, 22277, 28439, 35382, 40926, 65535,
            0, 1809, 2811, 5950, 8607, 11589, 14245, 16448, 18636, 22877, 29454, 36892, 41480, 65535,
            0, 2019, 2969, 5970, 8780, 11713, 14360, 16961, 19314, 23456, 30327, 37726, 42115, 65535,
            0, 2169, 3113, 6073, 8893, 11652, 14323, 17535, 20122, 24578, 31885, 38649, 43427, 65535,
            0, 2320, 3257, 6160, 8969, 11637, 14327, 18091, 20776, 25705, 33525, 39865, 45416, 65535,
            0, 2425, 3375, 6337, 9193, 12135, 15088, 18892, 21968, 27928, 35680, 42096, 54096, 65535,
            0, 2333, 3270, 6247, 9210, 11996, 14891, 18966, 22804, 28930, 36909, 43684, 55708, 65535,
            0, 2661, 3604, 6518, 9384, 12238, 15181, 19218, 23140, 29784, 37794, 44412, 55708, 65535,
            0, 2857, 3814, 6738, 9603, 12519, 15607, 19707, 23476, 30447, 38593, 45106, 55708, 65535,
            0, 3054, 4076, 7099, 10021, 12842, 16057, 20304, 24206, 31021, 39103, 45483, 55708, 65535,
            0, 3152, 4194, 7297, 10346, 13379, 16812, 21280, 25261, 31927, 39928, 46405, 55708, 65535,
            0, 3106, 4155, 7307, 10479, 13737, 17435, 22073, 26085, 32365, 40227, 47156, 55708, 65535,
            0, 2916, 3926, 7216, 10776, 14624, 18528, 23016, 26870, 32638, 40448, 47681, 55708, 65535,
            0, 2674, 3618, 6729, 10216, 14444, 18645, 23165, 26877, 32617, 40639, 48023, 55708, 65535
        ),
        // PLSOL FR fix: re-derived from the Funktionsrahmen (rl without pirg and with psagr 250 before); was top 21161 = 495.98 %.
        xAfter = intArrayOf(0, 808, 1077, 1886, 2694, 3502, 4310, 5389, 6466, 8622, 11855, 15088, 18321, 21554),
        yAfter = intArrayOf(3000, 3400, 4000, 5000, 6000, 7000, 8000, 10000, 12000, 14000, 16000, 18000, 22000, 24000, 26000, 36000),
        zAfter = intArrayOf(
            0, 1435, 2287, 5480, 8210, 10704, 13068, 15505, 17735, 21629, 27281, 34038, 40555, 65535,
            0, 1409, 2320, 5513, 8343, 10955, 13476, 15744, 17906, 21879, 27721, 34605, 40733, 65535,
            0, 1520, 2458, 5523, 8332, 11232, 13979, 16063, 18143, 22277, 28439, 35383, 40927, 65535,
            0, 1809, 2811, 5950, 8607, 11589, 14245, 16448, 18636, 22877, 29454, 36893, 41481, 65535,
            0, 2019, 2969, 5970, 8780, 11713, 14360, 16961, 19314, 23456, 30327, 37727, 42116, 65535,
            0, 2169, 3113, 6073, 8893, 11652, 14323, 17535, 20122, 24578, 31885, 38650, 43428, 65535,
            0, 2320, 3257, 6160, 8969, 11637, 14327, 18091, 20776, 25705, 33526, 39866, 45417, 65535,
            0, 2425, 3375, 6337, 9193, 12135, 15088, 18892, 21968, 27928, 35681, 42097, 54097, 65535,
            0, 2333, 3270, 6247, 9210, 11996, 14891, 18966, 22804, 28930, 36910, 43685, 55709, 65535,
            0, 2661, 3604, 6518, 9384, 12238, 15181, 19218, 23140, 29784, 37795, 44413, 55709, 65535,
            0, 2857, 3814, 6738, 9603, 12519, 15607, 19707, 23476, 30447, 38594, 45107, 55709, 65535,
            0, 3054, 4076, 7099, 10021, 12842, 16057, 20304, 24206, 31021, 39104, 45484, 55709, 65535,
            0, 3152, 4194, 7297, 10346, 13379, 16812, 21280, 25261, 31927, 39929, 46406, 55709, 65535,
            0, 3106, 4155, 7307, 10479, 13737, 17435, 22073, 26085, 32365, 40228, 47157, 55709, 65535,
            0, 2916, 3926, 7216, 10776, 14624, 18528, 23016, 26870, 32638, 40449, 47682, 55709, 65535,
            0, 2674, 3618, 6729, 10216, 14444, 18645, 23165, 26877, 32617, 40640, 48024, 55709, 65535
        )
    )

    val LITERALS: Map<String, Literals> = mapOf("404E stock" to STOCK_404E, "404E OTS stage-1" to STAGE_1_404E)

    /**
     * Every map that reads KFZW's load (0x9D98D6) or rpm (0x9D9892) storage on 404E, from a scan of the
     * XDF text: 67 besides the KFZW itself; the two titles that name two such maps carry their z offset.
     */
    val SHARERS_404E: List<String> = listOf(
        "Ignition GDI closed charge flap",
        "Ignition GDI closed charge flap/exh cam control",
        "Ignition GDI closed charge flap/exh cam control/special valve lift",
        "Ignition GDI closed charge flap/special valve lift",
        "Ignition GDI ex cam control/special valve lift",
        "Ignition GDI ex cam control/std valve lift (MAIN)",
        "Ignition GDI ex cam control/std valve lift (MAIN) Ethanol 0",
        "Ignition GDI ex cam control/std valve lift (MAIN) Ethanol 1",
        "Ignition GDI ex cam control/std valve lift (MAIN) Ethanol 2",
        "Ignition GDI ex cam control/std valve lift (MAIN) Ethanol 3",
        "Ignition GDI ex cam control/std valve lift (MAIN) Ethanol 4",
        "Ignition GDI ex cam control/std valve lift (MAIN) Ethanol 5",
        "Ignition GDI ex cam control/std valve lift (MAIN) Ethanol 6",
        "Ignition GDI ex cam control/std valve lift (MAIN) Ethanol 7",
        "Ignition GDI ex cam control/std valve lift (MAIN) Ethanol 8",
        "Ignition GDI ex cam control/std valve lift (MAIN) Ethanol 9",
        "Ignition GDI ex cam control/std valve lift (MAIN) Gasoline 1",
        "Ignition GDI ex cam control/std valve lift (MAIN) Gasoline 2",
        "Ignition GDI ex cam control/std valve lift (MAIN) Gasoline 3",
        "Ignition GDI ex cam control/std valve lift (MAIN) Gasoline 4",
        "Ignition GDI ex cam control/std valve lift (MAIN) Gasoline 5",
        "Ignition GDI ex cam control/std valve lift (MAIN) Gasoline 6",
        "Ignition GDI ex cam control/std valve lift (MAIN) Gasoline 7",
        "Ignition GDI ex cam control/std valve lift (MAIN) Gasoline 8",
        "Ignition GDI ex cam control/std valve lift (MAIN) Gasoline 9",
        "Ignition GDI special valve lift",
        "Ignition GDI std valve lift",
        "Ignition GDI+-PFI closed charge flap",
        "Ignition GDI+-PFI closed charge flap/exh cam control/special valve lift",
        "Ignition GDI+-PFI closed charge flap/special valve lift",
        "Ignition GDI+-PFI closed flap/exh cam control",
        "Ignition GDI+-PFI ex cam control/special valve lift",
        "Ignition GDI+-PFI ex cam control/std valve lift",
        "Ignition GDI+-PFI special valve lift",
        "Ignition GDI+-PFI std valve lift",
        "Ignition GDI+PFI closed charge flap",
        "Ignition GDI+PFI closed charge flap/special valve lift",
        "Ignition GDI+PFI exh cam control/closed charge flap",
        "Ignition GDI+PFI exh cam control/closed charge flap/special valve lift",
        "Ignition GDI+PFI exh cam control/special valve lift",
        "Ignition GDI+PFI exh cam control/std valve lift",
        "Ignition GDI+PFI special valve lift",
        "Ignition GDI+PFI std valve lift",
        "Ignition PFI closed charge flap",
        "Ignition PFI closed charge flap/exh cam control",
        "Ignition PFI closed charge flap/exh cam control/special valve lift",
        "Ignition PFI closed charge flap/special valve lift",
        "Ignition PFI ex cam control/special valve lift",
        "Ignition PFI exh cam control/std valve lift",
        "Ignition PFI special valve lift",
        "Ignition PFI std valve lift",
        "Ignition closed charge flap",
        "Ignition closed charge flap/exh cam control (z 0x54a77)",
        "Ignition closed charge flap/exh cam control (z 0x590ee)",
        "Ignition closed charge flap/exh cam control/special valve lift (z 0x54937)",
        "Ignition closed charge flap/exh cam control/special valve lift (z 0x5922e)",
        "Ignition closed charge flap/special valve lift",
        "Ignition ex cam control/special valve lift",
        "Ignition ex cam control/std valve lift",
        "Ignition exh cam control",
        "Ignition exh cam control SU-flap1 = 1 SU-flap2 = 0",
        "Ignition special valve lift",
        "Ignition std valve lift",
        "Ignition variant 2",
        "Ignition variant 2 SU-flap1 = 1 SU-flap2 = 0",
        "Ignition variant 2 closed charge flap",
        "Ignition variant 2 closed charge flap/special valve lift"
    )

    // ── KFZW after the rescale ────────────────────────────────────────────

    /**
     * The BIN after the KFZW write, from the pre-write file: load[15] 475 / 0.0234375 = 20266.67,
     * rounded to nearest count (#452): 20267 = `2b 4f` (reads back 475.01); rpm[19] 9000 / 0.25 = 36000 =
     * `a0 8c`; z column 15 as derived per row; columns 0..14 and every other byte unchanged. Row 19
     * (now 9000) keeps the values of the old 7000 row. Maps on the ignition load axis follow their own
     * slope to the new load and hold their RPM edge.
     */
    fun kfzwWritten(variant: Variant, expected: Expected, pre: ByteArray, definition: File): ByteArray {
        val after = pre.copyOf()
        variant.zw.x.put(after, 15, 20267)
        variant.zw.y.put(after, 19, 36000)
        expected.zwColumn15.forEachIndexed { r, raw -> variant.zw.z.put(after, r * 16 + 15, raw) }
        val raw = RawXdf(definition)
        val map = raw.tables.first { it.name == variant.zwTitle && it.z.address == variant.zw.z.bytes.first }
        return withKfzwFollowers(raw, map, pre, after, requestedLoad = 475.0)
    }

    fun assertKfzwSharers(variant: Variant, definition: File, before: ByteArray, shown: List<String>) {
        val raw = RawXdf(definition)
        val primary = raw.tables.first { it.name == variant.zwTitle && it.z.address == variant.zw.z.bytes.first }
        val listed = kfzwListedFollowers(raw, primary)
        fun labels(maps: List<RawXdf.Table>): List<String> = maps.filterNot { it.z.address == primary.z.address }
            .groupBy { it.name }.flatMap { (name, same) ->
                if (same.size == 1 && name != primary.name) listOf(name)
                else same.map { "$name (z 0x${it.z.address!!.toString(16)})" }
            }.sorted()
        val xdfNames = labels(listed)
        if (variant == VARIANTS.getValue("404E")) assertTrue(SHARERS_404E.sorted() == xdfNames, "404E XDF axis readers")
        assertEquals(variant.sharersSha, sha256(xdfNames.joinToString("\n").toByteArray()), "XDF axis readers")
        val copies = unlistedCopies(raw, listed.filter { it.isIgnitionAngle }, before)
        val expected = labels(listed + copies)
        assertTrue(expected == shown.sorted(), "one prompt entry for each physical axis reader (expected ${expected.size}, found ${shown.size})")
    }

    // ── KFLMIRL is the inverse of the KFLMIOP on disk ─────────────────────

    /**
     * The property every correct inverse has, on the maps as the BIN holds them: for a KFLMIRL cell
     * (rpm n, torque t, load L) with t reachable on KFLMIOP at n, the ECU's bilinear KFLMIOP lookup
     * gives t within one torque count somewhere within one load count of L (KFLMIOP rows rise with
     * load). Column 0 (0 % torque) is not an inverse cell. Returns the first violating cell, or null.
     */
    fun inverseViolation(variant: Variant, image: ByteArray, minChecked: Int = 150): String? {
        val loads = variant.iop.x.decode(image)
        val rpms = variant.iop.y.decode(image)
        val torque = variant.iop.rows(image)
        val torques = variant.irl.x.decode(image)
        val irlRpms = variant.irl.y.decode(image)
        val filling = variant.irl.rows(image)

        fun bracket(axis: DoubleArray, v: Double): Pair<Int, Double> {
            if (v <= axis.first()) return 0 to 0.0
            if (v >= axis.last()) return axis.size - 2 to 1.0
            val i = (0 until axis.size - 1).first { v <= axis[it + 1] }
            return i to (v - axis[i]) / (axis[i + 1] - axis[i])
        }

        fun lookup(rpm: Double, load: Double): Double {
            val (r, fr) = bracket(rpms, rpm)
            val (c, fc) = bracket(loads, load)
            val low = torque[r][c] + (torque[r][c + 1] - torque[r][c]) * fc
            val high = torque[r + 1][c] + (torque[r + 1][c + 1] - torque[r + 1][c]) * fc
            return low + (high - low) * fr
        }

        var checked = 0
        for (r in irlRpms.indices) {
            val n = irlRpms[r]
            if (n < rpms.first() || n > rpms.last()) continue
            val reachable = loads.maxOf { lookup(n, it) }
            for (j in 1 until torques.size) {
                val t = torques[j]
                if (t > reachable) continue
                checked++
                val load = filling[r][j]
                val below = lookup(n, load - LOAD)
                val above = lookup(n, load + LOAD)
                if (below - TORQUE > t || above + TORQUE < t) {
                    return "KFLMIRL[$r][$j] (${n} rpm, ${t} % torque) = $load % load, but KFLMIOP at that rpm gives " +
                        "$below .. $above % torque within one load count of it"
                }
            }
        }
        // 16 rows x 13 torque columns, minus the cells above what a row can reach.
        return if (checked < minChecked) "only $checked KFLMIRL cells were reachable on KFLMIOP" else null
    }

    // ── the session ───────────────────────────────────────────────────────

    /**
     * A user session: MED17 car with open draft on private copies of [pair], then the profile
     * applied on the Setup screen. Isolated in its own [support.TestCarFixture].
     */
    fun <T> session(pair: BinPair, block: (ReplaySession) -> T): T =
        DraftSessions.open(pair.xdf, pair.bin, family = EcuPlatform.MED17).use { s ->
            if (!s.xdfLoaded) fail("$pair: the app never finished loading ${pair.xdf.name}")
            s.applyBundledProfile(PROFILE)
            block(s)
        }

    /** Restarting the app on the written BIN: the car's saved setup persists, no profile is applied again. */
    fun <T> reopened(pair: BinPair, written: File, block: (ReplaySession) -> T): T {
        val inheritedSetup = ReplayHarness.activeFixture?.openCar?.setup ?: CarSetup()
        return DraftSessions.open(pair.xdf, written, family = EcuPlatform.MED17, setup = inheritedSetup).use { fresh ->
            if (!fresh.xdfLoaded) fail("$pair: the reopened session never loaded")
            assertContentEquals(written.readBytes(), fresh.bytes(), "$pair: the reopened BIN is the written one")
            block(fresh)
        }
    }

    /** The window the app is shown in; a step can shrink it and raise the font scale without restarting the app. */
    class Window {
        var size by mutableStateOf(LARGE)
        var fontScale by mutableStateOf(1f)

        fun small() {
            size = DpSize(1024.dp, 768.dp)
            fontScale = 1.15f
        }

        fun large() {
            size = LARGE
            fontScale = 1f
        }

        companion object {
            val LARGE = DpSize(1800.dp, 2600.dp)
        }
    }

    fun ComposeUiTest.showApp(window: Window, navState: NavigationState) {
        val clipboard = InMemoryClipboard()
        setContent {
            val density = LocalDensity.current.density
            CompositionLocalProvider(
                LocalClipboardManager provides clipboard,
                LocalDensity provides Density(density, window.fontScale)
            ) {
                MxTTheme {
                    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.TopStart) {
                        Box(Modifier.requiredSize(window.size).testTag(HOST_TAG)) { MxTAppWithCar(navState) }
                    }
                }
            }
        }
        waitForIdle()
    }

    // ── reading what the screen shows ─────────────────────────────────────

    private fun SemanticsNode.ownText(): String =
        config.getOrNull(SemanticsProperties.Text)?.joinToString("") { it.text } ?: ""

    private fun SemanticsNode.walk(visit: (SemanticsNode) -> Unit) {
        visit(this)
        children.forEach { it.walk(visit) }
    }

    /** Every text on screen, an open dialog's included, in tree order. */
    fun ComposeUiTest.allTexts(): List<String> {
        val texts = mutableListOf<String>()
        onAllNodes(isRoot(), useUnmergedTree = true).fetchSemanticsNodes().forEach { root ->
            root.walk { n -> n.ownText().takeIf { it.isNotEmpty() }?.let(texts::add) }
        }
        return texts
    }

    /** The texts under the nodes tagged `$prefix$i`, for i in 0 until [count] (MapTable headers). */
    fun ComposeUiTest.headers(prefix: String, count: Int): List<String> {
        val found = HashMap<String, String>()
        onRoot(useUnmergedTree = true).fetchSemanticsNode().walk { n ->
            val tag = n.config.getOrNull(SemanticsProperties.TestTag)
            if (tag != null && tag.startsWith(prefix)) {
                val text = StringBuilder()
                n.walk { text.append(it.ownText()) }
                found[tag] = text.toString()
            }
        }
        return List(count) { found["$prefix$it"] ?: fail("no header $prefix$it on screen") }
    }

    /** The write dialog's shared-axis list, one string per bulleted entry. */
    fun ComposeUiTest.listedSharers(): List<String> {
        val texts = mutableListOf<String>()
        onNodeWithTag("shared-axis-affected-list", useUnmergedTree = true).fetchSemanticsNode()
            .walk { n -> n.ownText().takeIf { it.isNotEmpty() }?.let(texts::add) }
        return texts.joinToString("\n").split("•").map { it.trim() }.filter { it.isNotEmpty() }
    }

    /** The text under [tag], or "" when no such node is on screen. */
    fun ComposeUiTest.textUnder(tag: String): String {
        val text = mutableListOf<String>()
        onAllNodes(hasTestTag(tag), useUnmergedTree = true).fetchSemanticsNodes().forEach { node ->
            node.walk { n -> n.ownText().takeIf { it.isNotEmpty() }?.let(text::add) }
        }
        return text.joinToString(" ")
    }

    /** The displayed torque targets. At rest they describe the open file and Air Model. */
    fun ComposeUiTest.analyzedPressures(): List<String> =
        listOf("kfmiop-target-map-pressure", "kfmiop-target-boost-pressure").map { tag ->
            val node = onNodeWithTag(tag).fetchSemanticsNode().config
            node.getOrNull(SemanticsProperties.EditableText)?.text ?: node[SemanticsProperties.Text].joinToString("") { it.text }
        }

    /** The editable text of a pressure field. */
    fun ComposeUiTest.fieldText(tag: String): String =
        onNodeWithTag(tag).fetchSemanticsNode().config[SemanticsProperties.EditableText].text

    fun ComposeUiTest.awaitTag(tag: String) {
        try {
            waitUntil(timeoutMillis = UI_TIMEOUT_MS) {
                onAllNodes(hasTestTag(tag), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
            }
        } catch (e: ComposeTimeoutException) {
            throw AssertionError("Timed out after ${UI_TIMEOUT_MS}ms waiting for '$tag'", e)
        }
    }

    /** Clicks an enabled Write button and returns once its confirmation is open. */
    fun ComposeUiTest.clickWrite(buttonTag: String) {
        val enabled = onAllNodes(hasTestTag(buttonTag) and isEnabled()).fetchSemanticsNodes().isNotEmpty()
        if (!enabled) fail("'$buttonTag' is not enabled")
        onNodeWithTag(buttonTag).performClick()
        waitForIdle()
        awaitTag("write-confirm-yes")
    }

    /** Presses the dialog's confirm button, which must read [label]. */
    fun ComposeUiTest.confirm(label: String) {
        assertEquals(label, confirmLabel(), "confirm button")
        onNodeWithTag("write-confirm-yes").performClick()
        waitForIdle()
    }

    private fun ComposeUiTest.confirmLabel(): String {
        val text = StringBuilder()
        // The label, once: the design system's button draws it in capitals beside the text a screen reader gets.
        onNodeWithTag("write-confirm-yes", useUnmergedTree = true).fetchSemanticsNode().walk { if (text.isEmpty()) text.append(it.ownText()) }
        return text.toString()
    }

    // ── bytes ─────────────────────────────────────────────────────────────

    fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    /** The KFLMIOP x, y and z bytes, in that order. */
    fun iopBytes(variant: Variant, image: ByteArray): ByteArray =
        listOf(variant.iop.x, variant.iop.y, variant.iop.z)
            .fold(ByteArray(0)) { acc, region -> acc + image.copyOfRange(region.bytes.first, region.bytes.last + 1) }

    /** [target] with the bytes of [regions] taken from [source]. */
    fun withRegions(target: ByteArray, source: ByteArray, vararg regions: Region): ByteArray {
        val out = target.copyOf()
        for (region in regions) source.copyInto(out, region.bytes.first, region.bytes.first, region.bytes.last + 1)
        return out
    }

    fun assertImage(what: String, expected: ByteArray, actual: ByteArray) {
        val want = SweepOracles.expectedChecksummedImage(expected)
        assertEquals(want.size, actual.size, "$what: BIN size")
        val differing = want.indices.filter { want[it] != actual[it] }
        if (differing.isNotEmpty()) {
            val i = differing.first()
            fail(
                "$what: ${differing.size} bytes differ, first at 0x${i.toString(16)}: expected " +
                    "%02x, on disk %02x".format(want[i].toInt() and 0xff, actual[i].toInt() and 0xff)
            )
        }
    }

    /** The shown numbers equal [expected] within [tolerance]. */
    fun assertClose(what: String, expected: DoubleArray, shown: List<String>, tolerance: Double) {
        assertEquals(expected.size, shown.size, "$what: count")
        for (i in expected.indices) {
            val value = shown[i].toDoubleOrNull() ?: fail("$what[$i]: '${shown[i]}' is not a number")
            if (abs(value - expected[i]) > tolerance) fail("$what[$i]: shows $value, expected ${expected[i]} +- $tolerance")
        }
    }
}

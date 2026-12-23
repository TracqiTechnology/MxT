package replay

import java.io.File

/**
 * Every real XDF and BIN pair in the repository and the private test data, by
 * platform. The whole-BIN sweep and the real-wiring sessions both read this list.
 *
 * Scope: `quick` (pull requests) runs one pair per platform; `full` (every push to develop and
 * master) runs every pair. Set it with -PsweepScope=full, the system property
 * `mxt.sweep.scope` or the environment variable MXT_SWEEP_SCOPE.
 */
data class BinPair(
    val platform: String,
    val label: String,
    /** The definition file: an .xdf, or a WinOLS .kp loaded on its own. */
    val xdfPath: String,
    val binPath: String,
    val quick: Boolean = false,
    /** Maps that must read and edit correctly in this pair, whatever the definition says (see InlineLayout). */
    val mustEdit: List<String> = emptyList()
) {
    val xdf: File get() = ReplayFixtures.file(xdfPath)
    val isKp: Boolean get() = xdfPath.endsWith(".kp", ignoreCase = true)
    val bin: File get() = ReplayFixtures.file(binPath)
    override fun toString() = "$platform $label"
}

object BinSweepPairs {
    val scope: String =
        (System.getProperty("mxt.sweep.scope") ?: System.getenv("MXT_SWEEP_SCOPE") ?: "quick").lowercase()

    val full: Boolean get() = scope == "full"

    private const val ME7_XDF = "example/me7/xdf/8D0907551M-20190711.xdf"
    private const val ME7_XDF_16BIT = "example/me7/xdf/8D0907551M-20170411-16bit-kfzw.xdf"

    /** Kaleb's 551M definitions from the S4 Drive folder (private test data). */
    private const val S4 = "example/me7/s4"
    private const val ME7_KP = "example/me7/kp/8D0907551M-20190711.kp"

    /** The OTS tunes in the private test data, by variant (404J's Stage 1 is a 404E file and is not included). */
    private val med17Tunes = mapOf(
        "404A" to listOf("stage-2-850cc", "stage-2-980cc", "stage-2x-980cc"),
        "404E" to listOf(
            "stage-1", "stage-2", "stage-2-850cc", "stage-2-980cc",
            "stage-2x-850cc", "stage-2x-980cc", "stage-3-alpha", "stage-4-alpha"
        ),
        "404H" to listOf("stage-2x-980cc"),
        "404J" to listOf("stage-2-980cc", "stage-2x-980cc"),
        "404L" to listOf("stage-2", "stage-2x-980cc")
    )

    val all: List<BinPair> = buildList {
        for (variant in listOf("404A", "404E", "404G", "404H", "404J", "404L")) {
            val dir = "example/med17/$variant"
            val stock = if (variant == "404L") "MED17_1_62_8S0907404L__0001_STOCK.bin" else "MED17_1_62_STOCK.bin"
            add(BinPair("MED17", "$variant stock", "$dir/${variant}_normal.xdf", "$dir/$stock", quick = variant == "404E"))
            for (tune in med17Tunes[variant].orEmpty()) {
                add(BinPair("MED17", "$variant OTS $tune", "$dir/${variant}_normal.xdf", "$dir/ots/ots-$tune.bin"))
            }
        }
        val kfzw8 = listOf("KFZW", "KFZW2")
        val kfzw16 = listOf("KFZW (16-bit load)", "KFZW2 (16-bit load)")
        add(BinPair("ME7", "canonical 551M stock", "binaries/me7/8D0907551M-0002.xdf", "binaries/me7/8D0907551M-0002.bin", quick = true, mustEdit = kfzw8))
        add(
            BinPair(
                "ME7", "canonical 551M 5120 16-bit KFZW", "binaries/me7/8D0907551M-0002-5120-16bit-kfzw.xdf",
                "binaries/me7/8D0907551M-0002-5120-16bit-kfzw.bin", quick = true, mustEdit = kfzw8
            )
        )
        add(
            BinPair(
                "MED9", "canonical 1K0907115S stock", "binaries/med9/1K0907115S.xdf",
                "binaries/med9/1K0907115S_STOCK.bin", quick = true,
                mustEdit = listOf("Ignition Timing KFZW_0_A", "Optimal Ignition Angle (KFZWOP)", "Throttle Angle No-Restriction (WDKUGDN)")
            )
        )
        add(BinPair("ME7", "551M 0002", ME7_XDF, "example/me7/bin/8D0907551M-0002.bin", quick = true, mustEdit = kfzw8))
        add(BinPair("ME7", "551M stock MAP 5120", ME7_XDF, "example/me7/bin/8D0907551M-0002 (stock MAP 5120).bin", mustEdit = kfzw8))
        add(BinPair("ME7", "551M nyet 5120", ME7_XDF, "example/me7/bin/8D0907551M-002_5120-stock_map-nyet.bin", mustEdit = kfzw8))
        add(BinPair("ME7", "551M 16-bit KFZW", ME7_XDF_16BIT, "example/me7/bin/8D0907551M-0002 (16Bit KFZW).bin", mustEdit = kfzw16))
        add(BinPair("ME7", "551M 16-bit KFZW MAP 5120", ME7_XDF_16BIT, "example/me7/xdf/8D0907551M-0002 (stock MAP 5120 16Bit KFZW).bin", mustEdit = kfzw16))
        // The 2017 S4 XDF names no "16bit" but its KFZW entries are the 16-bit load ones too.
        // On an unpatched BIN MxT finds the ECU's 8-bit load axis through the XDF's own
        // "Axis: Load (timing)" table, which sits in the same run of axes as KFZW's rpm axis.
        add(BinPair("ME7", "551M 0002, S4 2017 XDF", "$S4/8D0907551M-20170411.xdf", "example/me7/bin/8D0907551M-0002.bin", mustEdit = kfzw16))
        add(BinPair("ME7", "551M stock MAP 5120, S4 2017 XDF", "$S4/8D0907551M-20170411.xdf", "example/me7/bin/8D0907551M-0002 (stock MAP 5120).bin", mustEdit = kfzw16))
        add(BinPair("ME7", "551M nyet 5120, S4 2017 XDF", "$S4/8D0907551M-20170411.xdf", "example/me7/bin/8D0907551M-002_5120-stock_map-nyet.bin", mustEdit = kfzw16))
        add(BinPair("ME7", "551M 16-bit KFZW, S4 2017 XDF", "$S4/8D0907551M-20170411.xdf", "example/me7/bin/8D0907551M-0002 (16Bit KFZW).bin", mustEdit = kfzw16))
        add(BinPair("ME7", "551M 0002, newest 2019 XDF", "$S4/8D0907551M-20190711-kfldhbn16.xdf", "example/me7/bin/8D0907551M-0002.bin", mustEdit = kfzw8))
        add(
            BinPair(
                "ME7", "551M 16-bit KFZW and KFLDHBN, newest 2019 XDF", "$S4/8D0907551M-20190711-kfldhbn16.xdf",
                "$S4/8D0907551M-0002 (16Bit KFZW-KFLDHBN).bin", mustEdit = kfzw8 + "KFLDHBN (16bit)"
            )
        )
        add(BinPair("ME7", "551M nyet 5120, nyet XDF", "$S4/8D0907551M-002_5120-nyet.xdf", "example/me7/bin/8D0907551M-002_5120-stock_map-nyet.bin"))
        // KP files loaded on their own. Their KFZW maps have plain names (no "(AR ...)" note).
        val kfzwKp16 = listOf("KFZW 16", "KFZW2 16")
        // KFMIOP, KFMIRL, KFPBRK and KFLDRQ2 are named with an "(AR ...)" note (#138).
        val kpAnnotated = listOf("KFMIOP", "KFMIRL", "KFPBRK", "KFLDRQ2")
        add(BinPair("ME7", "551M 0002, 2019 KP", ME7_KP, "example/me7/bin/8D0907551M-0002.bin", quick = true, mustEdit = kfzw8 + kpAnnotated))
        add(BinPair("ME7", "551M stock MAP 5120, 2019 KP", ME7_KP, "example/me7/bin/8D0907551M-0002 (stock MAP 5120).bin", mustEdit = kfzw8 + kpAnnotated))
        add(BinPair("ME7", "551M 16-bit KFZW, 2019 KP", ME7_KP, "example/me7/bin/8D0907551M-0002 (16Bit KFZW).bin", mustEdit = kfzwKp16))
        add(BinPair("ME7", "551M 16-bit KFZW, S4 16-bit KFZW KP", "$S4/8D0907551M-0002 (16Bit KFZW).kp", "example/me7/bin/8D0907551M-0002 (16Bit KFZW).bin", mustEdit = kfzwKp16))
        add(BinPair("ME7", "551M nyet 5120, nyet KP", "$S4/8D0907551M-002_5120-nyet.kp", "example/me7/bin/8D0907551M-002_5120-stock_map-nyet.bin"))
        add(
            BinPair(
                "MED9", "1K0907115 stock", "example/med9/1K090711S.xdf", "example/med9/MED9_STOCK.bin", quick = true,
                mustEdit = listOf("Optimal Engine Torque Stratified (KFMIOPS)", "Throttle Angle No-Restriction (WDKUGDN)")
            )
        )
        add(BinPair("Motronic", "06A906018CG", "example/motronic/06A906018CG.xdf", "example/motronic/06A906018CG.bin", quick = true))
    }

    val inScope: List<BinPair> get() = if (full) all else all.filter { it.quick }
}

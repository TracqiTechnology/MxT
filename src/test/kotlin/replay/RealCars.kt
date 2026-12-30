package replay

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.extension.ConditionEvaluationResult
import org.junit.jupiter.api.extension.ExecutionCondition
import org.junit.jupiter.api.extension.ExtendWith
import org.junit.jupiter.api.extension.ExtensionContext
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.ArgumentsProvider
import java.io.File
import java.util.stream.Stream

/**
 * The cars the real-UI tuning sessions drive: every [BinSweepPairs] pair, plus the DTC and the big MED17
 * definitions of the private corpus on every BIN of their variant, stock and OTS. Every car is tuned both ways.
 *
 * The corpus definitions are large (Git LFS), so they are a set of their own: `-PtuneCars=corpus`; the default
 * set, `bundled`, needs only the private test data every other test uses. `all` is both.
 */
object RealCars {
    /** The corpus cars, from its reviewed manifest; variants without a BIN (404K, 404M) cannot be tuned. */
    val corpus: List<BinPair> by lazy {
        val root = File(checkNotNull(System.getProperty("mxt.internal.fixtures")) { "the corpus cars need -PmxtInternalFixtures=<me7-internal>" })
        val manifest = Json.parseToJsonElement(File(root, "mxt-fixtures/med17-corpus-v1.json").readText()).jsonObject
        fun files(list: String): Map<String, String> = manifest.getValue(list).jsonArray.associate { element ->
            val entry = element.jsonObject
            val file = File(root, entry.getValue("path").jsonPrimitive.content)
            check(file.isFile && file.length() > 10_000) { "$file is missing, or is a Git LFS pointer" }
            entry.getValue("variant").jsonPrimitive.content to file.absoluteFile.relativeTo(ReplayTestBase.PROJECT_ROOT.absoluteFile).path
        }
        val stock = files("stockBinaries")
        fun internal(path: String) = File(root, path).also { check(it.isFile && it.length() > 10_000) { "$it is missing, or is a Git LFS pointer" } }.absoluteFile.relativeTo(ReplayTestBase.PROJECT_ROOT.absoluteFile).path
        listOf(
            BinPair("MED9", "1K0907115 stock, first definition", internal("med9/1K090711S Definition (1).xdf"), "example/med9/MED9_STOCK.bin"),
            BinPair("MED9", "1K0907115 stock, enhanced definition", internal("med9/1K090711S_Enhanced.xdf"), "example/med9/MED9_STOCK.bin"),
            BinPair("ME7", "551M 0002, original 2019 XDF", internal("m_3_5/8D0907551M-20190711.xdf"), "example/me7/bin/8D0907551M-0002.bin"),
            BinPair("Motronic", "06A906018CG, KP", internal("m_3_5/06A906018CG.kp"), "example/motronic/06A906018CG.bin"),
        ) + files("normalXdfs").filterKeys { it in stock }.map { (variant, xdf) -> BinPair("MED17", "$variant stock, corpus normal XDF", xdf, stock.getValue(variant)) } +
        listOf("dtcXdfs" to "DTC XDF", "bigXdfs" to "big XDF").flatMap { (list, name) ->
            files(list).filterKeys { it in stock }.flatMap { (variant, xdf) ->
                listOf(BinPair("MED17", "$variant stock, $name", xdf, stock.getValue(variant), quick = variant == "404E")) +
                    BinSweepPairs.all.filter { it.label.startsWith("$variant OTS") }.map { BinPair("MED17", "${it.label}, $name", xdf, it.binPath) }
            }
        }
    }

    /** BINs and definitions no session can drive, and why. [RealCarsInventoryTest] fails on any other file no session loads. */
    val leftOut: Map<String, String> = mapOf(
        "404K_normal.xdf" to "no 404K BIN", "404K_DTC.xdf" to "no 404K BIN", "404K_big.xdf" to "no 404K BIN",
        "404M_DTC.xdf" to "no 404M BIN", "404M_big.xdf" to "no 404M BIN", "8J0907404M.xdf" to "no 404M BIN",
        "Audi_RS3vlmspec_Gv004.xdf" to "a gearbox definition",
        "06A906018R.kp" to "no 06A906018R BIN",
        "pcmflash_4G0906014C__0006.bin" to "4G0906014C, MED17.1.1 4.0T: no definition",
        "pcmflash_4G0906014C__0009.bin" to "4G0906014C, MED17.1.1 4.0T: no definition",
        "AM29F200BB@SOP44.BIN" to "06A906018ED, Motronic 5.9.2: no definition",
        "Audi A3 1.8T AGU 150HP 06A906018AQ 0261204678 350010.ori" to "06A906018AQ: no definition",
        "8D0907551M-0002-wdkugdn-klaf.xdf" to "two maps for a unit test, not a car's definition",
    )

    val inScope: List<BinPair>
        get() {
            val all = when (val set = System.getProperty("mxt.tune.cars", "bundled")) {
                "bundled" -> BinSweepPairs.all
                "corpus" -> corpus
                "all" -> BinSweepPairs.all + corpus
                else -> error("mxt.tune.cars is '$set'; use bundled, corpus or all")
            }
            return if (BinSweepPairs.full) all else all.filter { it.quick }
        }

    /** One session per car and direction, dealt out to `-PtuneShard=k/n`. */
    fun sessions(): List<Session> {
        val (shard, shards) = System.getProperty("mxt.tune.shard", "1/1").split("/").map { it.toInt() }
        require(shard in 1..shards) { "tune shard $shard of $shards" }
        val only = System.getProperty("mxt.tune.only").orEmpty()
        return inScope.flatMap { pair -> Tune.entries.map { Session(pair, it) } }
            .filter { only.isEmpty() || only in it.toString() }
            .filterIndexed { i, _ -> i % shards == shard - 1 }
            .also { check(it.isNotEmpty()) { "no tuning session matches shard $shard/$shards and '$only'" } }
    }

    /** Which third of the shard's sessions a class runs. */
    @Target(AnnotationTarget.CLASS)
    @Retention(AnnotationRetention.RUNTIME)
    @ExtendWith(DealtSessions::class)
    annotation class Part(val number: Int)

    private const val PARTS = 3

    /** Session i of the shard goes to part i mod 3. A shard of one or two sessions leaves a part with none, which says so. */
    class DealtSessions : ArgumentsProvider, ExecutionCondition {
        private fun dealt(context: ExtensionContext): List<Session> {
            val part = context.requiredTestClass.getAnnotation(Part::class.java).number
            return sessions().filterIndexed { i, _ -> i % PARTS == part - 1 }
        }

        override fun provideArguments(context: ExtensionContext): Stream<out Arguments> = dealt(context).stream().map { Arguments.of(it) }

        override fun evaluateExecutionCondition(context: ExtensionContext): ConditionEvaluationResult =
            if (dealt(context).isNotEmpty()) ConditionEvaluationResult.enabled("it has sessions")
            else ConditionEvaluationResult.disabled("the shard's ${sessions().size} session(s) went to the other parts")
    }

    data class Session(val pair: BinPair, val tune: Tune) {
        override fun toString() = "$pair: ${tune.word}"
    }

    /**
     * The definition a test reads the BIN with. For a KP the XDF of the same BIN layout: a KP holds no text a
     * second reader could check, and its maps are the same addresses.
     */
    fun referenceXdf(pair: BinPair): RawXdf = RawXdf(
        when {
            !pair.isKp -> pair.xdf
            pair.platform == "Motronic" -> ReplayFixtures.file("example/motronic/06A906018CG.xdf")
            "nyet" in pair.xdfPath -> ReplayFixtures.file("example/me7/s4/8D0907551M-002_5120-nyet.xdf")
            else -> ReplayFixtures.file("example/me7/xdf/8D0907551M-20190711.xdf")
        },
        // Its XDF has the air mass meter only. The KP's FGAT0 record, read in a hex editor: one byte at 0x6A37, factor
        // 0.007813, "[0;<2]". The BIN holds 0x80 there, which is 1.0: no correction.
        extra = if (pair.platform == "Motronic" && pair.isKp) listOf(RawXdf.Table("FGAT0", "", null, null, null, RawXdf.Axis(0x6A37, 8, 1, 1, false, false, false, "0.007813 * X", null, emptyList()))) else emptyList(),
        sixDecimals = pair.isKp,
        // A 551M without the 16-bit KFZW patch has nothing where that load axis's count word would be, and its KFZW
        // stands on the one-byte axis, with the other maps that share it (KFZWMS).
        oneByteKfzwLoad = pair.platform == "ME7" && pair.bin.readBytes().let { it[0x10030] == 0xFF.toByte() && it[0x10031] == 0xFF.toByte() },
    )

    fun isBig(pair: BinPair): Boolean = pair.label.endsWith("big XDF")

    /** Setup rows checked against the MED17 profile or assigned through the picker. */
    fun picks(pair: BinPair): Map<String, String> = if (pair.platform == "ME7" && !pair.isKp) mapOf("KFLDRQ2" to "KFLDRQ2")
        else if ("first definition" in pair.label) mapOf("KFMIOP" to "Map Optimal Engine Torque (KFMIOP)", "KFZW" to "Ignition Timing 1")
        else if (!isBig(pair)) emptyMap() else mapOf(
        "KRKATE (Port)" to "KRKATEPFI", "KRKATE (Direct)" to "KRKATE", "TVUB (Port)" to "TVUBAT", "KFMIOP" to "KFMIOP",
        "KFMIRL" to "KFMIRL", "KFZWOP" to "TrqMod_agOpt_GM", "KFLDIMX" to "KFLDIMX",
    ) + if (pair.label.startsWith("404H")) mapOf("KFLDRL" to "KFLDRL") else emptyMap() // the others have no KFLDRL

    /**
     * The tunes whose torque limit allows as much load as their temperature limit or more, so that after "more" no logged row is
     * short of its target because of torque, and Signal Chain asks for no KFMIOP. LogOracle counted each from the BIN and the logs.
     * Car by car: any other car that loses its KFMIOP proposal fails. The corpus names the definition after a comma.
     */
    private val notHeldByTorque = setOf(
        "404A OTS stage-2-850cc", "404A OTS stage-2-980cc", "404A OTS stage-2x-980cc",
        "404E OTS stage-1", "404E OTS stage-2", "404E OTS stage-2-850cc", "404E OTS stage-2-980cc",
        "404E OTS stage-2x-850cc", "404E OTS stage-2x-980cc", "404E OTS stage-3-alpha", "404E OTS stage-4-alpha",
        "404H OTS stage-2x-980cc",
        "404J OTS stage-2-980cc", "404J OTS stage-2x-980cc",
        "404L OTS stage-2", "404L OTS stage-2x-980cc",
    )

    /** After "less" the lowered Max Load caps KFMIRL below the temperature limit, so torque holds logged rows back. LogOracle counted each. */
    private val heldByTorqueOnLess = notHeldByTorque

    /**
     * What a session on [pair] must have written and seen. A step passes over a map the definition does not have,
     * so a map that goes missing (a renamed slot, a broken profile) fails here instead of shortening the session.
     */
    fun required(pair: BinPair, tune: Tune): List<String> {
        val boost = listOf("KFMIOP", "KFMIOP load axis", "KFMIRL", "KFZWOP", "KFZW", "KFLDRL", "KFLDIMX")
        // A staged tune can have its torque rows so high that KFMIOP cannot hold more; the Optimizer then says so instead.
        // With LDRXN lowered, Signal Chain writes KFMIRL if a KFMIRL speed reads a raised KFMIOP row.
        // The real-tune proof checks the inverse when written and checks the untouched rows when only KFMIOP moves.
        val car = pair.label.substringBefore(", ")
        // On these two the MED17 write lifts the torque limits, so after "more" torque holds no row back.
        val lifted = tune == Tune.MORE && car in setOf("404H stock", "404L stock")
        val free = lifted || car in notHeldByTorque && !(tune == Tune.LESS && car in heldByTorqueOnLess)
        val torque = if (free) listOf("no row held back by torque")
            else if (pair.platform == "ME7" && tune == Tune.LESS) listOf("KFMIOP (Optimizer)", "KFMIRL (Optimizer) | KFMIOP rows no KFMIRL speed reads")
            else listOf("KFMIOP (Optimizer) | KFMIOP rows at their ceiling", "KFMIRL (Optimizer) | KFMIOP rows at their ceiling")
        val optimizer = torque + listOf("KFLDIMX (Optimizer)", "KFLDIMX cells the logs reach", "KFLDRL (Optimizer)")
        val peaks = listOf("Simulated peak boost (mbar)", "Simulated peak load (%)", "Simulated power (hp)")
        val fitted = "Distance from the boost target (mbar)"
        val simulator = peaks + listOf("Simulated boost over the pull (mbar)", "Simulated load over the pull (%)", "Simulated power over the pull (hp)")
        // The map switch's copies, and the fuel trims: 404H and 404L have three rk_w tables, the others 63.
        val switched = listOf("KFZW load axis x 20", "KFZW x 20")
        // Each injector's constant with its ten gasoline and ten ethanol slots; the big definitions have the constant alone.
        val injectors = (if (isBig(pair)) 1 else 20).let { listOf("KRKATEPFI x $it", "KRKATE x $it") }
        val trims = "rk_w homogeneous"
        val nativeTrims = if (isBig(pair) && tune == Tune.MORE) {
            listOf(trims)
        } else emptyList()
        return when (pair.platform) {
            // The small S4 files hold a handful of maps, the boost sensor's at best. The KPs' MLHFM is one WinOLS computes the
            // voltages of, which MxT cannot read yet (#138).
            "ME7" -> when {
                "nyet" in pair.xdfPath -> listOf("DSLGRAD") + peaks
                pair.isKp && "16Bit" in pair.xdfPath -> peaks
                else -> listOf("KRKTE", "TVUB", "TEMIN", "WDKUGDN", "MLHFM", "MLHFM (open loop)", "FKKVS", "KFVPDKSD", "DSLGRAD", "LDRXN", "LDRXNZK", "KFLDHBN", "KFDLULS",
                    "KFMIZUFIL | KFMI_UM", "LAMFA", "KFLBTS", "TABGBTS", "KFLDRQ") +
                    boost + optimizer + "KFPBRK (Optimizer)" + simulator + fitted +
                    // The 2017 XDFs, the kfldhbn16 one and the KPs read KFTARX with an axis the ECU does not use, which Intake Temp refuses.
                    (if (Regex("(20190711|0002|5120-16bit-kfzw)\\.xdf$").containsMatchIn(pair.xdfPath)) setOf("KFTARX", "LDIATA | no duty in mild air for LDIATA to take out") else emptySet()) - (if (pair.isKp) setOf("MLHFM", "MLHFM (open loop)") else emptySet())
            }
            // The big definitions leave out Dyno Spectrum's ignition maps, and KFLDRL, without which LDRPID cannot work.
            "MED17" -> listOf("TVUB", "KFLDRQ") + injectors + switched + trims + optimizer + (boost - "KFZWOP") + simulator + fitted +
                (if (pair.label in setOf("404E stock", "404H stock")) listOf("MED17 pressure sensors") else emptyList()) -
                (if (!isBig(pair)) emptySet() else setOf("KFZW", "KFLDRQ") + switched + trims + torque +
                    if ("KFLDRL" in picks(pair)) emptySet() else setOf("KFLDRL", "KFLDRL (Optimizer)", "KFLDIMX", "KFLDIMX (Optimizer)", "KFLDIMX cells the logs reach", fitted)) +
                nativeTrims
            "MED9" -> listOf("KRKTE") + boost - setOf("KFLDRL", "KFLDIMX") + simulator - // its logs hold too little boost data for LDRPID
                (if ("first definition" in pair.label) setOf("KFZWOP") else emptySet())
            "Motronic" -> listOf(if (pair.isKp) "FGAT0 read-only" else "MLHFM") // each 06A906018CG definition has one of the two
            else -> error("no required maps for ${pair.platform}")
        }
    }
}

package replay

import data.model.EcuPlatform
import data.project.CarSetup
import replay.TunerSession404e.Grid
import replay.TunerSession404e.Region
import java.io.File
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * Helpers of the ME7 551M session (KFMIOP, KFMIRL, KFZW): where each map lives, the bytes the
 * session asserts and the app session.
 *
 * Layout: the Bosch DAMOS of this software, me7-internal's C22mb31g.dam (flash base 0x800000), whose
 * HEX decodes to 8D0907551M-0002.bin. The 16-bit KFZW load axis at 0x10032 is a tuner's code patch the
 * DAMOS does not describe; its layout is the XDF's ("0c 00" count at 0x10030, 12 x u16).
 *
 * Every literal comes from src/test/resources/me7session/derive_me7_session.py, which reads the XDF
 * text and the BIN bytes itself and applies the documented relations (rlsol, the calibration guide's
 * KFMIOP rescale, the ECU's map lookup for maps that only share an axis, the KFZW screen's
 * linear-and-floored load extension, the writer's pinned truncation). Re-run it with --kotlin to
 * reproduce them.
 */
object Me7SessionW5 {

    private const val PROFILE = "/profiles/MBox.mxtprofile.json"

    // The XDFs' equations (DAMOS LSBs 0.0234375, 0.00152587890625, 0.25, 0.75, 40).
    private const val LOAD = 0.023438   // XDF: 0.023438 * X
    private const val TORQUE = 0.001526 // XDF: 0.001526 * X
    private const val RPM = 0.25        // XDF: 0.250000 * X
    private const val DEGREES = 0.75    // XDF: 0.750000 * X, signed 8 bit (DAMOS zw_sb_q0p75)
    private const val LOAD8 = 0.75      // XDF: 0.750000 * X (DAMOS rel_ub_q0p75)
    private const val RPM8 = 40.0       // XDF: 40.000000 * X (DAMOS nmot_ub_q40)

    // DAMOS KFMIOP $816186: SPX 3051 SNM16OPUW $812B02 (count word, data 0x12B04), SPY 3082 SRL11OPUW
    // $8162E6 (count word, data 0x162E8).
    val IOP = Grid(16, 11, Region(0x16186, 176, 2, TORQUE), Region(0x162E8, 11, 2, LOAD), Region(0x12B04, 16, 2, RPM))

    // DAMOS KFMIRL $814BB2: inline FKX 16 / FKY 12: counts "10 00 0c 00", rpm 0x14BB6, torque 0x14BD6, z 0x14BEE.
    val IRL = Grid(16, 12, Region(0x14BEE, 192, 2, LOAD), Region(0x14BD6, 12, 2, TORQUE), Region(0x14BB6, 16, 2, RPM))

    // DAMOS KFZWOP $81140E and KFZWOP2 $8114BE: KFMIOP's two axis storages.
    val ZWOP = Grid(16, 11, Region(0x1140E, 176, 1, DEGREES, signed = true), IOP.x, IOP.y)
    val ZWOP2 = Grid(16, 11, Region(0x114BE, 176, 1, DEGREES, signed = true), IOP.x, IOP.y)

    // DAMOS KFZW $811C72, KFZW2 $811D32, KFZWMS $811BB0: SPX 3052 SNM16ZUUB $8100C1 (count byte, data
    // 0x100C2), SPY 3085 SRL12ZUUB $8100FE (count byte, data 0x100FF).
    val ZW_Y = Region(0x100C2, 16, 1, RPM8)
    private val ZW_X8 = Region(0x100FF, 12, 1, LOAD8)
    private val ZW_X16 = Region(0x10032, 12, 2, LOAD)
    val ZW_Z = Region(0x11C72, 192, 1, DEGREES, signed = true)
    val ZW2_Z = Region(0x11D32, 192, 1, DEGREES, signed = true)
    val ZWMS_Z = Region(0x11BB0, 192, 1, DEGREES, signed = true)

    /** The last KFZW rpm breakpoint, 0x100C2 + 15: a3 = 163 * 40 = 6520 in stock; 7000 / 40 = 175 = af. */
    const val ZW_Y_LAST = 0x100D1

    /**
     * DAMOS maps on the axes this session moves: KFMDS $81E302 (16 x 11, u16, 100/65536) on KFMIOP's, KFDZK
     * $81A1B3 (signed, 0.75) and KFSWKFZK $81A273 (-0.75), both 16 x 12 x 1 byte, on KFZW's 8-bit axes.
     * #184: the bundled XDFs define them; the private S4 XDFs ([definesDamosOnlyMaps] false) still do not.
     */
    val MDS = Grid(16, 11, Region(0x1E302, 176, 2, MDS_SCALE), IOP.x, IOP.y)
    val DAMOS_ONLY_MAPS: Map<String, IntRange> = mapOf(
        "KFMDS" to (0x1E302 until 0x1E302 + 352),
        "KFDZK" to (0x1A1B3 until 0x1A1B3 + 192),
        "KFSWKFZK" to (0x1A273 until 0x1A273 + 192)
    )

    /** KFMDS: the DAMOS /SPW 100/65536, as the bundled XDFs carry it (0.00152587890625 * X). */
    private const val MDS_SCALE = 0.00152587890625

    /** What a definition file calls the two KFZW maps. */
    class Titles(val kfzw: String, val kfzw2: String, val damosOnlyMaps: Boolean) {
        /** KFZW's write dialog: every other map that reads its load or rpm storage and is in the XDF. */
        val kfzwSharers: List<String>
            get() = (listOf(kfzw2, "KFZWMS") + if (damosOnlyMaps) listOf("KFDZK", "KFSWKFZK") else emptyList()).sorted()

        /** KFMIOP's write dialog: KFZWOP and KFZWOP2, and KFMDS where the XDF defines it (#184). */
        val kfmiopSharers: List<String>
            get() = (listOf("KFZWOP", "KFZWOP2") + if (damosOnlyMaps) listOf("KFMDS") else emptyList()).sorted()
    }

    /** True for the definition files in the repository, which define KFMDS, KFDZK and KFSWKFZK (#184); the private S4 ones do not. */
    fun definesDamosOnlyMaps(xdfPath: String): Boolean = "/s4/" !in xdfPath

    fun titlesOf(pair: BinPair): Titles = when (pair.xdfPath.substringAfterLast('/')) {
        "8D0907551M-20190711.xdf",
        "8D0907551M-0002.xdf",
        "8D0907551M-0002-5120-16bit-kfzw.xdf" -> Titles("KFZW", "KFZW2", damosOnlyMaps = true)
        "8D0907551M-20190711-kfldhbn16.xdf" -> Titles("KFZW", "KFZW2", damosOnlyMaps = false)
        "8D0907551M-20170411-16bit-kfzw.xdf" -> Titles("KFZW (16-bit load)", "KFZW2 (16-bit load)", damosOnlyMaps = true)
        "8D0907551M-20170411.xdf" -> Titles("KFZW (16-bit load)", "KFZW2 (16-bit load)", damosOnlyMaps = false)
        else -> fail("$pair: no hand-derived KFZW titles for this definition")
    }

    /** The newest 2019 XDF's raw table over the 16-bit KFZW load axis, count word included. */
    const val HEX_VIEW = "Axis: Load (KFZW, 16bit) (HEX)"

    /**
     * True when the definition also has [HEX_VIEW]: by the XDF's own text 13 x u16, LSB first, from the
     * count word at 0x10030, so exactly the stored bytes of the 16-bit load axis at 0x10032.
     *
     * Changed by the fix "Allow writing an axis whose raw hex view covers the same bytes": before it the
     * writer refused to change the axis here ("changed x-axis bytes 0x10034..0x10049 overlap
     * 'Axis: Load (KFZW, 16bit) (HEX)' z-data storage at 0x10030..0x1004a with a different address or
     * size; partial overlaps cannot be written safely"), and this session pinned that refusal (#153).
     * The write now goes through.
     */
    fun hasHexView(pair: BinPair): Boolean = pair.xdfPath.substringAfterLast('/') in setOf(
        "8D0907551M-20190711-kfldhbn16.xdf",
        "8D0907551M-0002-5120-16bit-kfzw.xdf"
    )

    /**
     * [HEX_VIEW]'s raw words after the KFZW write: the little-endian words of [ZW_X16_WRITTEN] read by
     * hand, the count 12 first. The top one, 10210 * 0.023438 = 239.30 %, is the stretched rl(2500).
     */
    val HEX_VIEW_WRITTEN = listOf(12, 416, 861, 1347, 1995, 2602, 3249, 3896, 5150, 6405, 7700, 8956, 10210)

    /** The bytes under [HEX_VIEW] (xxd -s 0x10030 -l 26 of the written BIN) are the count and the new axis. */
    fun assertHexViewBytes(what: String, image: ByteArray) = assertBytes(what, image, ZW_X16.at - 2, ZW_X16_WRITTEN)

    /** True when the BIN carries the tuner's 16-bit KFZW load axis patch. */
    fun has16BitLoad(pair: BinPair): Boolean = pair.label.contains("16-bit KFZW")

    fun kfzwLoad(sixteenBit: Boolean): Region = if (sixteenBit) ZW_X16 else ZW_X8

    fun kfzw(sixteenBit: Boolean): Grid = Grid(16, 12, ZW_Z, kfzwLoad(sixteenBit), ZW_Y)

    // ── literals ──────────────────────────────────────────────────────────

    // KFMIOP load axis, stock
    private const val IOP_X_STOCK =
        "a001000380046008600a600c401020142018001ce01f"

    // KFMIOP load axis, after the KFMIOP write
    private const val IOP_X_WRITTEN =
        "a0015d034305290ab10c380f1f140519141efb22e227"

    // KFMIOP rpm axis, stock
    private const val IOP_Y_STOCK =
        "e006400ba00f6013c017801b401f6027e02e0037803ea046204e4056c05de065"

    // KFMIOP rpm axis, after the KFMIOP write
    private const val IOP_Y_WRITTEN =
        "e006400ba00f6013c017801b401f6027e02e0037803ea046204e4056c05d606d"

    // KFMIOP z, stock
    private const val IOP_Z_STOCK =
        "6e0afe145620af35a744d04bad5e176b1279f783b98e0f0b8115bb20713ddc4d8a56746c7a7af888fc94a9a3" +
        "c80b46166721f93f6250e85ba7763c8813987ba1c3afb60c8d17392205408150b85edb7b9f91f0a1efa85cb7" +
        "f70c52182e23d44078514761987f8b9abda701b1c7c1a20d581900241e42ab52f4627b816e9e80ab9eb5f2c9" +
        "ad0d1d1a782492426c52a9628f8248a102af2ebab3d1d80de11a752591442654a1631f841fa57bb5c5c2d4dc" +
        "3a0e231b0a28db448853a063e68466a6f6b9f5c71ae1ad0ea01a31285045df540964ae8566a782bb95cdcee2" +
        "c60ea01a7328c6448f54df647686cda824bd6acffee47e0f1d1ab428f4448756ae66058891a95cbea5d107e5" +
        "0a10db19f6284c448756bd67dc89a4a9cdbe0ad1ebe507119a193729f5450a5705699e89b4a991bd43d048e1" +
        "43119a1979298045c8553d695c88f6a8b4bbafceb8de7b119a196626f2437b54f668d987f6a726b625c90ade"

    // KFMIOP z, after the KFMIOP write
    private const val IOP_Z_WRITTEN =
        "b2075f11e61b1230f93dd04483564262676fab79c9832908cb113d1c043749468c4e1a636170087e5c891e97" +
        "b2086f12d21c483990486c536c6c007def8be2944aa261097d13871d5339ac48f9552d719d850295c19b4ea9" +
        "910920145a1e0c3a8b494c589874cd8d599a32a3edb2100af9140f1f343ba04ad15951765e91cf9d72a778ba" +
        "180a9c15771f9c3b674a8d594d77fc9309a1a7aba1c1370a3e165120653df64b6e5abb788197fea693b3e7cb" +
        "800a75168c22a83d684b6d5a7179ae981dab5bb8d9cfd50a0816ad22103e9d4ccc5a277a989989ac8bbd6cd1" +
        "e70a0816e622953d554c8f5bde7ae29a0aae3bbf71d36f0b9c151e23be3d1c4e335d4b7c969b29af4ac179d3" +
        "d60b65155723273d1c4e295ef97da79b91afbbc04cd4910c30158f23a43e924e535fc17db69b6eae03c004d0" +
        "bd0c3015c8233b3e704d855f9a7c079bb7ac8fbea6cde70c30152121d73c434c455f237c1d9a9ba773b905cd"

    // KFMDS z, stock (#184)
    private const val MDS_Z_STOCK =
        "55121712b8117411d0102010970f1f0fe20eb50ead0e4511e11078101c10910fbe0e560eca0d560d2f0d1f0d" +
        "2611c3101d10d90f500f8d0ef60d510dd10cad0c9d0c2611c3101d10d90f500f8d0ef60d510dbd0c8d0c750c" +
        "8711e3102610ea0f5c0f980ee50d7d0dd00c880c6c0cba11261178103d10ad0f110f780ef00d710d3a0d000d" +
        "ec115811d210a1101110930f0e0f680eff0dce0db60dee129a125012f0115b11d6103810c90f790f6f0f6b0f" +
        "ce137b1349131013b1124c12ce116d110f11f210fa10c314c314ab146e143814f113a9134f13f512c712c712" +
        "c315c315b5158c15741541152915f714d114cb14cf14e516e516e116ea16e616f91613170d17191723172d17" +
        "4318491865186918a218ba18091956190e1a741a741afb191f1a591a5d1a8c1a261bbb1b121c4c1d201e201e" +
        "0e1c0e1c6e1c611cad1c791d5d1e101fb620d621d6210e1c0e1c6e1c611cad1c791d5d1e101fb620d621d621"
    // KFMDS z, after the KFMIOP write: resampled (#184: it shares KFMIOP's axes) and x 0.738, the new torque scale
    private const val MDS_Z_WRITTEN =
        "870d490d0a0d750cde0b9c0b290bf40ad70ad50ad50abf0c620c1a0c880bdb0aa90a2d0ad109b409af09af09" +
        "a80c410cda0b580bb40a6b0ad4096f0954094f094f09a80c410cda0b580bb40a6b0ad4095e093a0931093109" +
        "ef0c550ce20b610bba0a640af409680934092b092b09150d890c1f0c9d0b150bcc0a490ae209ac0998099809" +
        "3a0db50c630ce70b760b360ba20a4c0a270a1e0a1e0af80dad0d760ddb0c630c170ca60b690b620b610b610b" +
        "9e0e570e330ed30d790d3d0ddc0c920c850c870c870c520f4e0f380ff00eb30e900e400ef60ddc0ddc0ddc0d" +
        "0f100d10ff0fd70fae0fa20f790f5c0f5a0f5b0f5b0fe510e510e410e610f610021103110d1117111b111b11" +
        "e811f1110112291244126a12b3124c138613861386132c1351137213941312145a14b714c3153b163b163b16" +
        "b414c514f9142415ce153c16ec165518f918f918f918b414c514f9142415ce153c16ec165518f918f918f918"
    // Torques in % of MDNORM on axes of their own, x 0.738 to the nearest count: idle reserve (u8) and anti-jerk (u16).
    private class InPercent(val at: Int, val stock: String, val written: String)
    private val IN_PERCENT = mapOf(
        "KFMRES" to InPercent(
            0x112AB,
            "090b0b0c0a0e0e0f0d0e1012120d0f110d0b050000000000",
            "07080809070a0a0b0a0a0c0d0d0a0b0d0a08040000000000"
        ),
        "KFMRESK" to InPercent(
            0x112C3,
            "201c191724201b1724241d1724241d171717171700000000",
            "181512111b1814111b1b15111b1b15111111111100000000"
        ),
        "KFDMDARO" to InPercent(
            0x1DE7C,
            "1e05900290021e0566066606ae07cc0c1e05900290021e0566066606ae07cc0c1e05900290021e0566066606" +
            "ae07cc0c34339002de031e0566066606ae07cc0c34339002de031e0566066606ae07cc0c34339002de031e05" +
            "66066606ae07cc0c",
            "c703e401e401c703b904b904ab057209c703e401e401c703b904b904ab057209c703e401e401c703b904b904" +
            "ab057209ca25e401db02c703b904b904ab057209ca25e401db02c703b904b904ab057209ca25e401db02c703" +
            "b904b904ab057209"
        ),
        "KFDMDADP" to InPercent(
            0x1DE1C,
            "1e05900290021e0566066606ae07cc0c1e05900290021e0566066606ae07cc0c1e05900290021e0566066606" +
            "ae07cc0c34339002de031e0566066606ae07cc0c34339002de031e0566066606ae07cc0c34339002de031e05" +
            "66066606ae07cc0c",
            "c703e401e401c703b904b904ab057209c703e401e401c703b904b904ab057209c703e401e401c703b904b904" +
            "ab057209ca25e401db02c703b904b904ab057209ca25e401db02c703b904b904ab057209ca25e401db02c703" +
            "b904b904ab057209"
        ),
    )
    /** MDNORM, u8 x 10 Nm: 600 before the KFMIOP write, 600 / 0.738 after it. */
    private const val MDNORM_AT = 0x101A3
    private const val MDNORM_WRITTEN = "51"
    // KFDZK z, stock (#184)
    private const val DZK_Z_STOCK =
        "0000000000000000000000000000000000000000000000000000000000000000000000000000000000000000" +
        "0000000000000000000000000000000000000000000000000000000000000000000000000000000000000000" +
        "0000000000000000000000000000000000000000000000000000000000000000000000000000000000000000" +
        "0000000000000000000000000000000000000000000000000000000000000000000000000000000000000000" +
        "00000000000000000000000000000000"
    // KFSWKFZK z, stock (#184)
    private const val SWKFZK_Z_STOCK =
        "8080808080808080808080808080808080808080808080808080808080808080808080808080808080808080" +
        "8080808080808080808080808080808080808080808080808080808080808080808080808080808080808080" +
        "8080808080808080808080808080808080808080808080808080808080808080808080808080808080808080" +
        "8080808080808080808080808080808080808080808080808080808080808080808080808080808080808080" +
        "80808080808080808080808080808080"
    // KFZWOP z, stock
    private const val ZWOP_Z_STOCK =
        "22221a1513110d0907040326261f181615110d0c08072827241c191714110f0b09292726211e191714130f0c" +
        "2c282724201d1918171411302b2825211f1c1b191816332d2b2723201f1d1c1a1835312f282523201e1d1c1a" +
        "383430292724201f1d1c1b3b37312b282422201f1d1c3c38312b28252321201f1d3c38312b2825232221201e" +
        "3d38312b2926242322201e3d38312b2926242322211f3d38312c2a27252423211f3e38312c2a27252423211f"

    // KFZWOP z, after the KFMIOP write
    private const val ZWOP_Z_WRITTEN =
        "22201913110e090603030326241e1615120d0b070707282622191715110e0a09092927251e191814120d0c0c" +
        "2c2826201d1a1816121111302a27211f1d1b19171616332d2a23201f1d1c19181835312e2523211e1d1b1a1a" +
        "38332f2724211f1d1b1b1b3b3630282423201f1c1c1c3c363028252421201e1d1d3c363028252422211f1e1e" +
        "3d363029262523221f1e1e3d36302926252322201f1f3d36302a27262423201f1f3e36302a27262423201f1f"

    // KFZWOP2 z, stock
    private const val ZWOP2_Z_STOCK =
        "2d2d281b17110e0d0b09062f2f2a1d18151312100e0d33332d1f1a191817151310353531211e1c1c1b191814" +
        "37373224201f1f1e1d1c1a39393326232121201f1e1c3a3a342824232221201f1e3d3b362b2524232221201f" +
        "3e3c372d2726232221201f3f3d362e282724232221203f3d382f292825242221203f3d372e2a292625232221" +
        "3f3e37302a292625232221403f37312a292726242322413f37312b2a2726242322413f37302c2b2726242322"

    // KFZWOP2 z, after the KFMIOP write
    private const val ZWOP2_Z_WRITTEN =
        "2d2c2517110f0d0b0706062f2e2719151412100d0d0d33322a1b1918171511101035342e1e1c1c1b19161414" +
        "37362f201f1f1e1d1b1a1a393830232121201f1d1c1c3a393224232221201e1e1e3d3a3426242322211f1f1f" +
        "3e3b3528262422211f1f1f3f3b3429272523222020203f3c362a282624222020203f3c352a29272523212121" +
        "3f3c362b29272523212121403d362b29282624222222413d362c2a282624222222413d362c2b282624222222"

    // KFMIRL counts, rpm and torque axes
    private const val IRL_HEAD =
        "10000c00e006400ba00f6013c017801b401f6027e02e0037803ea046204e4056c05d606d00009a1966263333" +
        "cd4c666600809a9933b3cdcc66e6beff"

    // KFMIRL z, stock
    private const val IRL_Z_STOCK =
        "39019c039a05ed07940ca912971ad51fd51fd51fd51fd51f25018c034405fe063f0a2e0fa615381dd51fd51f" +
        "d51fd51f210173032205c206f009e50d4f12c118d01ed51fd51fd51f16014a030b05b506ed09660dfd101516" +
        "c21ed51fd51fd51fef002d03ec049806d009080d4f10fd13821cd51fd51fd51fc0000903cf047506aa09d00c" +
        "10107b13131bd51fd51fd51fc100f102c0046506aa09d40cf00f28139419111fd51fd51fb400dd029e043606" +
        "6f09b50cc20fc61291177e1dd51fd51fae00d6024f0400067509b30cae0fa512be16bf1cd51fd51fab00e202" +
        "4d04f7055609a60c990f8a127916d51bd51fd51faf00e2024704f90564098d0c810f69122c16721b7c1fd51f" +
        "ad00ef024304f1054509570c510f4812fa15071be51ed51fbc00f7023f04f4054f09380c210f2b12ef15191b" +
        "af1ed51faa0000033b04d9052d09150c1b0f2e120a16481bd41ed51fb90000033604d8054609150c360f4d12" +
        "4f169e1b351fd51fb900fe02bd0310053e08510b6c0e8c113e15021aa21ed51f"

    // KFZW z, stock
    private const val ZW_Z_STOCK =
        "22221a14110a0000f2f2f2f226261f18140c0501f6f2f2f22828241d18140b06faf4f0ef272726201b16130a" +
        "fff6f0ee272726221d1b170f05f8f3ee2b2b26221e1c181008fff7f02b2b2624211e1a110a05fdf536352d28" +
        "25221e160c07fef63937312c27231f180d0a00f83736312e2a231f170e0a00f937362e2a28241f15100b01f9" +
        "37342d2b29221d15100e02f93737332e2a201b140f0e01f83737342e2a211b16141001f8373734312b272119" +
        "161002f9373735312d2b2520191303fe"

    // KFZW2 z, stock
    private const val ZW2_Z_STOCK =
        "2d2d281d1407fcf5eee9e9e82f2f2a23190a00fef7f3edeb33332d251c0e0a0503fbf8f63535312720140f0b" +
        "0903fefb37373228211a140d090703ff39393328231f160f090706033a3a3429252117120b0907043d3b342a" +
        "26221c15100f0b063e3c352c29231e14110d08013f3d36312b262018110e08003f3d363129241e16110d09ff" +
        "3f3d362f2a221b14110d07fd3f3e372f2b241c16110d05fc3f3f37312d251f16120e05fc3f3f37322f28201b" +
        "190d05fd3f3f3733302a241e1c0f07fe"

    // KFZWMS z, stock
    private const val ZWMS_Z_STOCK =
        "818181f8f5f2f1f0eeeff0f2818181f5f1eeebebeff0eef0818181f5f2f1efeff0f1eeef818181f7f5f4efef" +
        "f0f0eded818181f7f5f4efeff0f0f0ec818181f7f5f4efeff0f1f2ec818181f7f5f4f3f2f2f2f3f281818101" +
        "faf5f5f4f5f6f7f581818108fd06f5f5f6f7f7f681818108f9fdf6f6f7f8f8f681818107fcfcfdfcfbfbfbf2" +
        "818181ffffff0000ff01fef481818104030504050302fdf481818107080907070403fdf48181810e0f100f0e" +
        "0b06fdf8818181161314150f0c06fdfb"

    // 8-bit KFZW load axis behind its count
    private const val ZW_X8_STOCK =
        "0c0d18243443536382a1c1e0ff"

    // KFZW rpm axis behind its count, stock
    private const val ZW_Y_STOCK =
        "100b12191f262c323f4b5864717d8a96a3"

    // 16-bit KFZW load axis behind its count word, tuned
    private const val ZW_X16_STOCK =
        "0c00a0010003800480066008600a5f0c3f101f141f18001cdf1f"

    // the 8-bit KFZW load axis stretched to KFMIOP's top in the file (before storage)
    val ZW_X8_STRETCHED = doubleArrayOf(9.750000, 20.184181, 31.566924, 46.743914, 60.972343, 76.149333, 91.326323, 120.731742, 150.137161, 180.491142, 209.896561, 239.301980)

    // the 16-bit KFZW load axis stretched to KFMIOP's top in the file (before storage)
    val ZW_X16_STRETCHED = doubleArrayOf(9.750208, 20.185727, 31.569930, 46.748866, 60.979120, 76.158056, 91.307347, 120.716537, 150.125727, 180.483600, 209.922436, 239.301980)

    // 16-bit KFZW load axis after the KFZW write
    private const val ZW_X16_WRITTEN =
        "0c00a0015d034305cb072a0ab10c380f1e140519141efc22e227"

    // KFZW z after the 16-bit KFZW write
    private const val ZW_Z_WRITTEN =
        "222018120b0000f2f2f2f2f226241c150d0502f6f2f2f2f22827211a140b07faf3efeeee2727241d17120cff" +
        "f5efeeee2727241f1b161105f7f0eeee2b2a241f1c171208fdf3eeee2b2a25221e19130a03f9efee36332b26" +
        "221d180c05faf0ee39362f29231e1a0d08fcf2ee3735302b241e190e08fcf3ee37342c29241e181009fdf3ee" +
        "37322c2a231c17100bfdf2ee3736312b211a160f0bfcf1ee3736322b221b17140dfcf1ee3736332d27201b16" +
        "0dfdf2ee3737332e2b2521190f00faf4"

    // KFZW2 z after the 16-bit KFZW write
    private const val ZW2_Z_WRITTEN =
        "2d2c241708fbf7eee9e8e8e82f2e271c0c00fff7f2ecebeb33322a1f0f0a0603faf7f4f235342d22150f0c09" +
        "02fcf9f537362e231b130f090601fcf739382f251f151109070401fd3a3930262117130b090502fe3d393027" +
        "221b17100e0802fc3e3a322a241d17110c04fbf33f3b342d271f1a110d04faef3f3b342b251d18110c04f7ee" +
        "3f3b332c231a16110c02f5ee3f3c342c251c18110b00f5ee3f3d352e261e18120c00f5ee3f3d353029201c19" +
        "0b01f7ee3f3d35312b24201c0d02f7ee"

    fun hex(text: String): ByteArray = ByteArray(text.length / 2) { text.substring(2 * it, 2 * it + 2).toInt(16).toByte() }

    private fun ByteArray.with(at: Int, text: String): ByteArray = also { hex(text).copyInto(it, at) }

    /** The bytes of [image] equal the hand-derived [text] from offset [at] on. */
    fun assertBytes(what: String, image: ByteArray, at: Int, text: String) =
        assertContentEquals(hex(text), image.copyOfRange(at, at + text.length / 2), "$what: bytes at 0x${at.toString(16)}")

    /** Every map and axis the session touches holds the stock bytes (the same in all 551M BINs). */
    fun assertStockBytes(what: String, image: ByteArray, sixteenBit: Boolean) {
        assertBytes("$what KFMIOP load axis", image, IOP.x.at, IOP_X_STOCK)
        assertBytes("$what KFMIOP rpm axis", image, IOP.y.at, IOP_Y_STOCK)
        assertBytes("$what KFMIOP", image, IOP.z.at, IOP_Z_STOCK)
        assertBytes("$what KFMDS", image, MDS.z.at, MDS_Z_STOCK)
        for ((name, map) in IN_PERCENT) assertBytes("$what $name", image, map.at, map.stock)
        assertBytes("$what KFDZK", image, DAMOS_ONLY_MAPS.getValue("KFDZK").first, DZK_Z_STOCK)
        assertBytes("$what KFSWKFZK", image, DAMOS_ONLY_MAPS.getValue("KFSWKFZK").first, SWKFZK_Z_STOCK)
        assertBytes("$what KFZWOP", image, ZWOP.z.at, ZWOP_Z_STOCK)
        assertBytes("$what KFZWOP2", image, ZWOP2.z.at, ZWOP2_Z_STOCK)
        assertBytes("$what KFMIRL counts and axes", image, IRL.y.at - 4, IRL_HEAD)
        assertBytes("$what KFMIRL", image, IRL.z.at, IRL_Z_STOCK)
        assertBytes("$what KFZW", image, ZW_Z.at, ZW_Z_STOCK)
        assertBytes("$what KFZW2", image, ZW2_Z.at, ZW2_Z_STOCK)
        assertBytes("$what KFZWMS", image, ZWMS_Z.at, ZWMS_Z_STOCK)
        assertBytes("$what 8-bit KFZW load axis", image, ZW_X8.at - 1, ZW_X8_STOCK)
        assertBytes("$what KFZW rpm axis", image, ZW_Y.at - 1, ZW_Y_STOCK)
        // The 16-bit axis with its count word, or erased flash (0xFF) where the BIN has no patch.
        assertBytes("$what 16-bit KFZW load axis", image, ZW_X16.at - 2, if (sixteenBit) ZW_X16_STOCK else "ff".repeat(26))
    }

    /**
     * The BIN the 3000/2500 mbar KFMIOP write (rpm[15] 6520 -> 7000) must leave: [pre] with the new load
     * axis, rpm[15] = 7000 / 0.25 = 28000 = "60 6d", the rescaled torque, and KFZWOP and KFZWOP2 looked up
     * on the new breakpoints (rows past 6520 rpm and columns past 191.25 % hold the old edge). MDNORM and the torques in % of it
     * keep their Nm on the new torque scale.
     */
    fun kfmiopWritten(pre: ByteArray, damosOnlyMaps: Boolean): ByteArray = pre.copyOf()
        .with(IOP.x.at, IOP_X_WRITTEN)
        .with(IOP.y.at, IOP_Y_WRITTEN)
        .with(IOP.z.at, IOP_Z_WRITTEN)
        .with(ZWOP.z.at, ZWOP_Z_WRITTEN)
        .with(ZWOP2.z.at, ZWOP2_Z_WRITTEN)
        .also { if (damosOnlyMaps) it.with(MDS.z.at, MDS_Z_WRITTEN) } // #184: only where the XDF defines KFMDS
        .with(MDNORM_AT, MDNORM_WRITTEN)
        .also { image -> for (map in IN_PERCENT.values) image.with(map.at, map.written) }

    /**
     * The BIN the torque page's one write must leave: KFMIOP and what goes with it as [kfmiopWritten] has them, and KFMIRL's
     * loads. Those are read from [actual], whose KFMIRL must then be the inverse of its KFMIOP and nothing else of it may
     * change: its two axes, its 0 % torque column, and rows that rise with torque.
     */
    fun torqueWritten(what: String, pre: ByteArray, actual: ByteArray, damosOnlyMaps: Boolean): ByteArray {
        inverseViolation(actual)?.let { fail("$what: $it") }
        for (r in 0 until 16) {
            assertEquals(IRL.z.raw(pre, r * 12), IRL.z.raw(actual, r * 12), "$what: KFMIRL[$r][0] (0 % torque) is kept")
            for (j in 1 until 12) if (IRL.z.raw(actual, r * 12 + j) < IRL.z.raw(actual, r * 12 + j - 1))
                fail("$what: KFMIRL row $r falls between torque columns ${j - 1} and $j")
        }
        return TunerSession404e.withRegions(kfmiopWritten(pre, damosOnlyMaps), actual, IRL.z)
    }

    /**
     * The one write also takes the torque monitor's maps along where they do not fit: KFMI_UM follows KFMIOP, KFZW_UM
     * the optimal timing. Their bytes are taken from [actual] into [expected] after the test's own reader of [xdf] has
     * checked them: KFMI_UM holds KFMIOP wherever it was more than 1 % off, and every cell of KFZW_UM that changed holds
     * the larger of KFZWOP and KFZWOP2 there, rounded up by less than a count.
     */
    fun withMonitors(expected: ByteArray, xdf: File, pre: ByteArray, actual: ByteArray): ByteArray {
        val raw = RawXdf(xdf)
        fun table(name: String) = raw.tables.first { it.name == name }
        val out = expected.copyOf()
        val um = table("KFMI_UM")
        um.assertFollows(table("KFMIOP"), pre, actual, "KFMI_UM")
        um.z.bytes!!.let { actual.copyInto(out, it.first, it.first, it.last + 1) }
        val zwUm = table("KFZW_UM")
        val speeds = zwUm.speedAxis(actual).values(actual).flatten()
        val loads = zwUm.otherAxis(actual).values(actual).flatten()
        val onX = zwUm.speedAxis(actual) === zwUm.x
        val before = zwUm.z.values(pre)
        val after = zwUm.z.values(actual)
        for (s in speeds.indices) for (l in loads.indices) {
            val (r, c) = if (onX) l to s else s to l
            if (after[r][c] == before[r][c]) continue
            val optimal = maxOf(table("KFZWOP").at(actual, loads[l], speeds[s]), table("KFZWOP2").at(actual, loads[l], speeds[s]))
            assertTrue(after[r][c] - optimal in -0.1..0.75, "KFZW_UM at ${loads[l]} % and ${speeds[s]} rpm holds ${after[r][c]}, optimal $optimal")
        }
        zwUm.z.bytes!!.let { actual.copyInto(out, it.first, it.first, it.last + 1) }
        return out
    }

    /**
     * The BIN the KFZW write on a 16-bit load axis must leave: [pre] with the axis stretched to KFMIOP's new top,
     * rpm[15] = 7000 / 40 = 175 = "af", KFZW and KFZW2 on the new axis. KFZWMS, KFDZK and KFSWKFZK read the 8-bit
     * load axis, which does not move, and their new rpm breakpoint lies past the old end: their bytes stay.
     */
    fun kfzw16Written(pre: ByteArray): ByteArray = pre.copyOf()
        .with(ZW_X16.at - 2, ZW_X16_WRITTEN)
        .with(ZW_Y_LAST, "af")
        .with(ZW_Z.at, ZW_Z_WRITTEN)
        .with(ZW2_Z.at, ZW2_Z_WRITTEN)

    /** The rpm axis alone: 7000 lies past 6520, so every row holds and exactly one byte moves. */
    fun kfzwRpmWritten(pre: ByteArray): ByteArray {
        assertEquals(0xa3, pre[ZW_Y_LAST].toInt() and 0xff, "KFZW rpm[15] before: 6520 / 40 = 163")
        return pre.copyOf().with(ZW_Y_LAST, "af")
    }

    // ── KFMIRL is the inverse of the KFMIOP on disk ───────────────────────

    /**
     * The property every correct inverse has, on the maps as the BIN holds them: for a KFMIRL cell
     * (rpm n, torque t, load L) with t reachable on KFMIOP at n, the ECU's bilinear KFMIOP lookup gives t
     * within one torque count somewhere within one load count of L (KFMIOP rows rise with load). Column 0
     * (0 % torque) is not an inverse cell. Returns the first violating cell, or null.
     *
     * 127 cells must be checked: of the 16 x 11 cells past column 0, derive_me7_session.py counts 127
     * whose torque is at most the written KFMIOP row's maximum (the two rpm axes are equal after the
     * KFMIOP write, and every torque from 10 % up lies above each row's value at 9.75 % load).
     */
    fun inverseViolation(image: ByteArray): String? {
        val loads = IOP.x.decode(image)
        val rpms = IOP.y.decode(image)
        val torque = IOP.rows(image)
        val torques = IRL.x.decode(image)
        val irlRpms = IRL.y.decode(image)
        val filling = IRL.rows(image)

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
                    return "KFMIRL[$r][$j] (${n} rpm, ${t} % torque) = $load % load, but KFMIOP at that rpm gives " +
                        "$below .. $above % torque within one load count of it"
                }
            }
        }
        return if (checked < 127) "only $checked KFMIRL cells were reachable on KFMIOP, expected 127" else null
    }

    // ── the session ───────────────────────────────────────────────────────

    /**
     * A user session: ME7 car with open draft on private copies of [pair], then the profile
     * applied on the Setup screen. Isolated in its own [support.TestCarFixture].
     */
    fun <T> session(pair: BinPair, block: (ReplaySession) -> T): T =
        DraftSessions.open(pair.xdf, pair.bin, family = EcuPlatform.ME7).use { s ->
            if (!s.xdfLoaded) fail("$pair: the app never finished loading ${pair.xdf.name}")
            s.applyBundledProfile(PROFILE)
            block(s)
        }

    /** Restarting the app on the written BIN: the car's saved setup persists, no profile is applied again. */
    fun <T> reopened(pair: BinPair, written: File, block: (ReplaySession) -> T): T {
        val inheritedSetup = ReplayHarness.activeFixture?.openCar?.setup ?: CarSetup()
        return DraftSessions.open(pair.xdf, written, family = EcuPlatform.ME7, setup = inheritedSetup).use { fresh ->
            if (!fresh.xdfLoaded) fail("$pair: the reopened session never loaded")
            assertContentEquals(written.readBytes(), fresh.bytes(), "$pair: the reopened BIN is the written one")
            block(fresh)
        }
    }
}

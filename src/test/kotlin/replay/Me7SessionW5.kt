package replay

import data.model.EcuPlatform
import data.preferences.SharedAxisPreferences
import data.preferences.kfmiop.KfmiopPreferences
import data.preferences.platform.EcuPlatformPreference
import data.profile.ConfigurationProfile
import data.profile.ProfileManager
import kotlinx.serialization.json.Json
import replay.BalazsSession404e.Grid
import replay.BalazsSession404e.Region
import java.io.File
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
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
     * DAMOS maps on the axes this session moves that no 551M definition describes: KFMDS $81E302 (16 x 11,
     * 2 bytes) on KFMIOP's, KFDZK $81A1B3 and KFSWKFZK $81A273 (16 x 12, 1 byte) on KFZW's.
     */
    val DAMOS_ONLY_MAPS: Map<String, IntRange> = mapOf(
        "KFMDS" to (0x1E302 until 0x1E302 + 352),
        "KFDZK" to (0x1A1B3 until 0x1A1B3 + 192),
        "KFSWKFZK" to (0x1A273 until 0x1A273 + 192)
    )

    /** What a definition file calls the two KFZW maps. */
    class Titles(val kfzw: String, val kfzw2: String) {
        /** KFZW's write dialog: every other map that reads its load or rpm storage and is in the XDF. */
        val kfzwSharers: List<String> get() = listOf(kfzw2, "KFZWMS").sorted()
    }

    fun titlesOf(pair: BinPair): Titles = when (pair.xdfPath.substringAfterLast('/')) {
        "8D0907551M-20190711.xdf", "8D0907551M-20190711-kfldhbn16.xdf" -> Titles("KFZW", "KFZW2")
        "8D0907551M-20170411-16bit-kfzw.xdf", "8D0907551M-20170411.xdf" ->
            Titles("KFZW (16-bit load)", "KFZW2 (16-bit load)")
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
    fun hasHexView(pair: BinPair): Boolean = pair.xdfPath.substringAfterLast('/') == "8D0907551M-20190711-kfldhbn16.xdf"

    /**
     * [HEX_VIEW]'s raw words after the KFZW write: the little-endian words of [ZW_X16_WRITTEN] read by
     * hand, the count 12 first. The top one, 9650 * 0.023438 = 226.18 %, is the stretched rl(2500).
     */
    val HEX_VIEW_WRITTEN = listOf(12, 416, 835, 1293, 1904, 2476, 3087, 3697, 4880, 6063, 7284, 8469, 9650)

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
        "a00143030d05ac090f0c710e1013af17741c1321b225"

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
        "0b089e11011cd32f8a3d3e44aa553461226e3a782d8287080c12581cbc36cb45e64d21622b6f987cbb874695" +
        "1509b112ed1cfd380e48bb525b6ba87b568a1d934fa0cd09c313a31d08392a48435511702d844f93e8993da7" +
        "ff096914771ec039074990577373468c969842a1beb0830a45152d1fe63a1a4a13592875cd8f029c76a531b8" +
        "8b0aea15951f4e3be249cf5821766492329f9ea944bfad0a8e167020153d6e4bae598b77e09516a571b16ac9" +
        "f80ac616ad22573de04aad593f78099729a92bb650cd510b5816ce22bf3d144c0c5af478f19791aa4bbbdece" +
        "640b58160723443dcc4bcd5aa97937990eacf6bcddd0f20bea1540236d3d904d6d5c127be99929adffbee5d0" +
        "5e0cb2157923d73c904d615dbc7cfa9990ad71beb5d1210d7c15b123523e054e895e847c099a71acbcbd7acd" +
        "4f0d7c15ea23ea3de54cbb5e617b5c99bfaa4cbc24cb7b0d7c154121873cba4b7b5eea7a7498b1a540b785ca"

    // KFZWOP z, stock
    private const val ZWOP_Z_STOCK =
        "22221a1513110d0907040326261f181615110d0c08072827241c191714110f0b09292726211e191714130f0c" +
        "2c282724201d1918171411302b2825211f1c1b191816332d2b2723201f1d1c1a1835312f282523201e1d1c1a" +
        "383430292724201f1d1c1b3b37312b282422201f1d1c3c38312b28252321201f1d3c38312b2825232221201e" +
        "3d38312b2926242322201e3d38312b2926242322211f3d38312c2a27252423211f3e38312c2a27252423211f"

    // KFZWOP z, after the KFMIOP write
    private const val ZWOP_Z_WRITTEN =
        "22201913110e0a0703030326241e1615120e0c0707072826221a1715110f0a09092926251f191714130e0c0c" +
        "2c2726211d1a1817131111302a27221f1d1b19171616332c2a24201f1d1c19181835302e2623211e1d1b1a1a" +
        "38332f2724211f1d1b1b1b3b3530292422201f1c1c1c3c363029252321201e1d1d3c363029252322211f1e1e" +
        "3d363029262423221f1e1e3d36302926242322201f1f3d36302a27252423201f1f3e36302a27252423201f1f"

    // KFZWOP2 z, stock
    private const val ZWOP2_Z_STOCK =
        "2d2d281b17110e0d0b09062f2f2a1d18151312100e0d33332d1f1a191817151310353531211e1c1c1b191814" +
        "37373224201f1f1e1d1c1a39393326232121201f1e1c3a3a342824232221201f1e3d3b362b2524232221201f" +
        "3e3c372d2726232221201f3f3d362e282724232221203f3d382f292825242221203f3d372e2a292625232221" +
        "3f3e37302a292625232221403f37312a292726242322413f37312b2a2726242322413f37302c2b2726242322"

    // KFZWOP2 z, after the KFMIOP write
    private const val ZWOP2_Z_WRITTEN =
        "2d2c2618110f0d0b0806062f2e2819151312100d0d0d33312b1b1918171512101035342e1f1c1c1b19171414" +
        "373630211f1f1e1d1b1a1a393731242121201f1d1c1c3a383225232221201e1e1e3d3a3427242322211f1f1f" +
        "3e3b3529262422211f1f1f3f3b342a272523222020203f3c362b282624222020203f3b352b29272523212121" +
        "3f3c362c29272523212121403d362c29272624222222413d362d2a282624222222413d362d2b282624222222"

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

    // the 8-bit KFZW load axis stretched to rl(2500), as typed (before storage)
    val ZW_X8_STRETCHED = doubleArrayOf(9.750000, 19.588607, 30.321633, 44.632335, 58.048617, 72.359319, 86.670020, 114.397004, 142.123988, 170.745391, 198.472375, 226.199359)

    // the 16-bit KFZW load axis stretched to rl(2500), as typed (before storage)
    val ZW_X16_STRETCHED = doubleArrayOf(9.750208, 19.590076, 30.324478, 44.637014, 58.055017, 72.367552, 86.652134, 114.382672, 142.113210, 170.738282, 198.496775, 226.199359)

    // 16-bit KFZW load axis after the KFZW write
    private const val ZW_X16_WRITTEN =
        "0c00a00143030d057007ac090f0c710e1013af17741c1521b225"

    // KFZW z after the 16-bit KFZW write
    private const val ZW_Z_WRITTEN =
        "222018120c0100f6f2f2f2f226241d150e0602faf3f2f2f22827221a150c08fef5f0efee2726241d17130e02" +
        "f7f0eeee2726241f1b171207faf3eeee2b2a241f1c18130a00f7eeee2b2a25221f1a150b05fdf3ee36332b26" +
        "231e190e07fef4ee39352f29241f1b100a00f6ee3735302b251f1a100a00f7ef37342c28251f19110b00f7ee" +
        "37322c29241d18110e00f7ee3736312b231b17100e00f6ee3736322b241b18141000f6ee3736332d28211c16" +
        "1000f7ee3736332e2b25221a1302fdf7"

    // KFZW2 z after the 16-bit KFZW write
    private const val ZW2_Z_WRITTEN =
        "2d2c24180bfef9f0eae9e8e82f2e281d0f01fff9f4edebeb33312a20120a0703fcf8f6f635342e23180f0c09" +
        "03fefbfb37362f241c14100a0702ffff39372f252017120a070503033a3830262218140c090604043d393127" +
        "231c18110f0a06063e3a322a251e18110d0701013f3b342d27201b120e0700003f3b342c251e19120d07ffff" +
        "3f3b342c241c17110d05fdfd3f3c342c261d18120d03fcfc3f3d352e271f1a130e03fcfc3f3d35302a211d19" +
        "0e04fdfd3f3d35312c24201c1005fefe"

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
     * on the new breakpoints (rows past 6520 rpm and columns past 191.25 % hold the old edge).
     */
    fun kfmiopWritten(pre: ByteArray): ByteArray = pre.copyOf()
        .with(IOP.x.at, IOP_X_WRITTEN)
        .with(IOP.y.at, IOP_Y_WRITTEN)
        .with(IOP.z.at, IOP_Z_WRITTEN)
        .with(ZWOP.z.at, ZWOP_Z_WRITTEN)
        .with(ZWOP2.z.at, ZWOP2_Z_WRITTEN)

    /**
     * The BIN the KFZW write on a 16-bit load axis must leave: [pre] with the axis stretched to rl(2500),
     * rpm[15] = 7000 / 40 = 175 = "af", KFZW and KFZW2 on the new axis. KFZWMS reads the 8-bit load axis,
     * which does not move, and its new rpm breakpoint lies past the old end: its bytes stay.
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

    private val profileJson = Json { ignoreUnknownKeys = true }

    /**
     * A user session: platform first (the parsers read it), the files through the preferences, then the
     * profile applied on the Configuration screen. Leaves the shared preferences as it found them.
     */
    fun <T> session(pair: BinPair, block: (ReplaySession) -> T): T {
        val platform = EcuPlatformPreference.platform
        val mapPressure = KfmiopPreferences.maxMapPressure
        val boostPressure = KfmiopPreferences.maxBoostPressure
        try {
            SharedAxisPreferences.reset()
            EcuPlatformPreference.platform = EcuPlatform.ME7
            return ReplayHarness.open(pair.xdf, pair.bin).use { s ->
                if (!s.xdfLoaded) fail("$pair: the app never finished loading ${pair.xdf.name}")
                val stream = ProfileManager::class.java.getResourceAsStream(PROFILE) ?: fail("Profile not found: $PROFILE")
                ProfileManager.applyProfile(
                    profileJson.decodeFromString(ConfigurationProfile.serializer(), stream.bufferedReader().readText())
                )
                block(s)
            }
        } finally {
            SharedAxisPreferences.reset()
            KfmiopPreferences.maxMapPressure = mapPressure
            KfmiopPreferences.maxBoostPressure = boostPressure
            EcuPlatformPreference.platform = platform
        }
    }

    /** Restarting the app on the written BIN: the preferences persist, no profile is applied again. */
    fun <T> reopened(pair: BinPair, written: File, block: (ReplaySession) -> T): T {
        val platform = EcuPlatformPreference.platform
        try {
            SharedAxisPreferences.reset()
            EcuPlatformPreference.platform = EcuPlatform.ME7
            return ReplayHarness.open(pair.xdf, written).use { fresh ->
                if (!fresh.xdfLoaded) fail("$pair: the reopened session never loaded")
                assertContentEquals(written.readBytes(), fresh.bytes(), "$pair: the reopened BIN is the written one")
                block(fresh)
            }
        } finally {
            SharedAxisPreferences.reset()
            EcuPlatformPreference.platform = platform
        }
    }
}

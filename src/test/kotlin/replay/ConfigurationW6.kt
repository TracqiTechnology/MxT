package replay

import data.model.EcuPlatform
import data.parser.kp.KpHintParser
import data.parser.xdf.XdfParser
import data.preferences.MapPreferenceManager
import data.preferences.SharedAxisPreferences
import data.preferences.a2l.A2lFilePreferences
import data.preferences.bin.BinFilePreferences
import data.preferences.csv.WinOlsCsvFilePreferences
import data.preferences.filechooser.BinFileChooserPreferences
import data.preferences.filechooser.XdfFileChooserPreferences
import data.preferences.kfzw.KfzwSwitchMapPreferences
import data.preferences.kp.KpFileChooserPreferences
import data.preferences.kp.KpFilePreferences
import data.preferences.logheaderdefinition.LogHeaderPreference
import data.preferences.platform.EcuPlatformPreference
import data.preferences.xdf.XdfFilePreferences
import java.io.ByteArrayInputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.nio.file.Files
import java.util.zip.ZipInputStream
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * W6, the Configuration screen: which definition and BIN pairs it is opened on, and what a user must then see.
 *
 * No expected value here comes from MxT's parsers, writer or math. They are hand-decoded from the definition
 * files (XDF XML, the WinOLS CSV export beside a KP, Bosch's DAMOS) and the BIN bytes (`xxd`); the derivation is
 * written next to each literal.
 */
internal object ConfigurationW6 {

    /** One KFZW cell: where the BIN stores it, the byte before and after the edit, and both as the screen shows them. */
    data class Cell(
        val row: Int, val col: Int, val offset: Int,
        val stored: Int, val shown: String,
        val newStored: Int, val newShown: String
    )

    /** What the KFZW table must show: first load and rpm breakpoint, last load breakpoint, first value, one cell. */
    data class Kfzw(val x0: String, val xLast: String?, val y0: String, val z00: String, val cell: Cell)

    data class Plan(
        val platform: EcuPlatform,
        /** The KFZW row after the platform's default profile is applied, and its unit. */
        val row: String,
        val unit: String,
        /** The table the user then picks for KFZW themselves, when the profile's choice is not it. */
        val pick: String? = null,
        /** What Configuration says under the Undefined KFZW row; null where the profile's KFZW resolves. */
        val reason: String? = null,
        /** The profile's KFZW switch-map tables that Configuration says the definition file does not have. */
        val missingSwitchMaps: List<String> = emptyList(),
        val kfzw: Kfzw? = null,
        /** Why the KFZW screen must refuse to write, as it says it. */
        val refusal: String? = null,
        /** MED9's switch-map screen: the target load that keeps the load axis as the BIN holds it. */
        val keepAxisMaxLoad: String? = null,
        /** The definition has no KFZW: its KFMIRL is checked instead. */
        val nyet: Boolean = false,
        /** KFMIRL's axes are checked in both the nyet XDF and the nyet KP (#138: counted KP records store KFMIRL's axes). */
        val kfmirlAxes: Boolean = false
    ) {
        /** The table KFZW ends up on. */
        val table: String get() = pick ?: row
    }

    // ── ME7 ───────────────────────────────────────────────────────────────
    // DAMOS C22mb31g: KFZW at 0x811C72, signed byte x 0.75 grad (95.25 - -96)/255; rpm axis SNM16ZUUB 0x8100C1 and
    // load axis SRL12ZUUB 0x8100FE, each a count byte then the breakpoints (rpm x 40, load x 0.75). File offset is
    // the address - 0x800000. Every 551M BIN used here: 0x11C72 = 22 22 1a 14 11 0a 00 00 f2 f2 f2 f2, so
    // z[0][0] = 0x22 x 0.75 = 25.5 and z[0][8] (0x11C7A) = (0xF2 - 256) x 0.75 = -10.5; 0x100C2 = 0b -> 440 rpm.
    // The edit stores -13 = 0xF3 -> -9.75.
    private val ME7_CELL = Cell(0, 8, 0x11C7A, 0xF2, "-10.5", 0xF3, "-9.75")

    /** 8-bit load axis at 0x100FF: 0x0d x 0.75 = 9.75 ... 0xff x 0.75 = 191.25. */
    private val ME7_8BIT = Kfzw("9.75", "191.25", "440", "25.5", ME7_CELL)

    /** 16-bit load axis at 0x10032 on the patched BINs: `a0 01` = 416 x 0.023438 = 9.75 ... `df 1f` = 8159 -> 191.23. */
    private val ME7_16BIT = Kfzw("9.75", "191.23", "440", "25.5", ME7_CELL)

    /** Offset and grad per signed count of the map [name] in a DAMOS file. */
    fun damosSignedMap(dam: File, name: String): Pair<Int, Double> {
        val lines = dam.readText(Charsets.ISO_8859_1).lines()
        val spz = Regex("""^\d+, /SPZ, $name, \{[^}]*\}, \d+, \$([0-9A-F]+),.*""")
        val at = lines.indexOfFirst { spz.matches(it) }
        require(at >= 0) { "no /SPZ line for $name in ${dam.name}" }
        val address = spz.matchEntire(lines[at])!!.groupValues[1].toInt(16)
        // "/SPW, <unit>, <byte count, negative when signed>, <min>, <max>;"
        val spw = lines[at + 1].removeSuffix(";").split(",").map { it.trim() }
        require(spw[0] == "/SPW" && spw[2] == "-1") { "$name: expected one signed byte, got '${lines[at + 1]}'" }
        return (address - 0x800000) to (spw[4].toDouble() - spw[3].toDouble()) / 255
    }

    // ── MED17 ─────────────────────────────────────────────────────────────
    // XDF address - 0x980000 = file offset. z signed byte x 0.75, load axis u16 LE x 0.0234375 (first `ab 01` = 427 ->
    // 10.01), rpm axis u16 LE x 0.25 (first `60 09` = 2400 -> 600).
    private const val GDI = "Ignition GDI ex cam control/std valve lift (MAIN) Gasoline 0"
    private const val GDI_PFI = "Ignition GDI+-PFI ex cam control/std valve lift (MAIN) Gasoline 0"

    /** 404H and 404L have no "GDI (MAIN)" table, so the profile's KFZW stays Undefined and the user picks it.
     *  Changed by the fix for the name-prefix match: this row used to pin the profile falling back to
     *  "Ignition GDI ex cam control/std valve lift" (XDF IgCtl_agGDIout_GM[0], not a MAIN map). */
    private val KFZW_ROW_404H_404L = "Undefined" to "-"
    private const val MED17_UNIT = "Grad KW"

    /** What Configuration says where the definition file lacks [table], the profile's KFZW. */
    private fun noKfzwTable(table: String) =
        "The profile names \"$table\". This definition file has no such table: select the KFZW map yourself."

    /** KFZW_SWITCH of the bundled MED17 profile (its JSON); neither the 404H nor the 404L XDF has any of them. */
    private val MED17_SWITCH_MAPS =
        listOf("Gasoline 0", "Ethanol 0", "Gasoline 1", "Ethanol 1", "Gasoline 2", "Ethanol 2")
            .map { "Ignition GDI ex cam control/std valve lift (MAIN) $it" }

    private fun med17(z00: String, cell: Cell) = Kfzw("10.01", null, "600", z00, cell)

    private fun med17Plan(label: String): Plan {
        val variant = label.substringBefore(' ')
        val stock = label.endsWith("stock")
        return when (variant) {
            // z 0x742C0, row 0 `1f 1d 18 15 13 10 05 02 fb ..`: 31 x 0.75 = 23.25, [0][8] = -5 x 0.75 = -3.75.
            "404A", "404E", "404G" -> Plan(
                EcuPlatform.MED17, GDI, MED17_UNIT,
                kfzw = med17("23.25", Cell(0, 8, 0x742C8, 0xFB, "-3.75", 0xFC, "-3"))
            )
            // 404J: the same map at z 0x733A0, same row 0.
            "404J" -> Plan(
                EcuPlatform.MED17, GDI, MED17_UNIT,
                kfzw = med17("23.25", Cell(0, 8, 0x733A8, 0xFB, "-3.75", 0xFC, "-3"))
            )
            // 404H calls its MAIN map "GDI+-PFI", which the profile does not name: the user picks it. z 0x6F838,
            // row 0 `22 20 1b 19 15 12 05 fe ..`: 34 x 0.75 = 25.5, [0][7] = -2 x 0.75 = -1.5.
            "404H" -> Plan(
                EcuPlatform.MED17, KFZW_ROW_404H_404L.first, KFZW_ROW_404H_404L.second, pick = GDI_PFI,
                reason = noKfzwTable(GDI), missingSwitchMaps = MED17_SWITCH_MAPS,
                kfzw = med17("25.5", Cell(0, 7, 0x6F83F, 0xFE, "-1.5", 0xFF, "-0.75"))
            )
            // 404L, z 0x70910. Stock row 0 `22 20 1b 19 15 12 08 02 ff ..`: [0][8] = -0.75.
            // OTS row 0 `22 20 1b 19 15 12 05 fe fb ..`: [0][7] = -1.5.
            "404L" -> Plan(
                EcuPlatform.MED17, KFZW_ROW_404H_404L.first, KFZW_ROW_404H_404L.second, pick = GDI_PFI,
                reason = noKfzwTable(GDI), missingSwitchMaps = MED17_SWITCH_MAPS,
                kfzw = med17(
                    "25.5",
                    if (stock) Cell(0, 8, 0x70918, 0xFF, "-0.75", 0xFE, "-1.5")
                    else Cell(0, 7, 0x70917, 0xFE, "-1.5", 0xFF, "-0.75")
                )
            )
            else -> error("no expected values for MED17 $label")
        }
    }

    // ── MED9 ──────────────────────────────────────────────────────────────
    // 1K090711S.xdf "Ignition Timing KFZW_0_A": z 0x1C8724 signed byte x 0.75; load axis u16 BE x 0.023438 at
    // 0x1CA982 (`01 ab` = 427 -> 10.01 ... `1c 56` = 7254 -> 170.019252); rpm axis u16 BE x 0.25 at 0x1C93E8
    // (`07 d0` = 2000 -> 500). z row 0 `1b 1b 1b 08 fd ..`: 27 x 0.75 = 20.25, [0][4] = -3 x 0.75 = -2.25.
    private val MED9 = Plan(
        EcuPlatform.MED9, "Ignition Timing KFZW_0_A", "Degrees",
        kfzw = Kfzw("10.01", "170.02", "500", "20.25", Cell(0, 4, 0x1C8728, 0xFD, "-2.25", 0xFC, "-3")),
        keepAxisMaxLoad = "170.019252"
    )

    // ── nyet ──────────────────────────────────────────────────────────────
    // Neither the nyet XDF nor the nyet KP defines KFZW or KFMIOP.
    private const val NO_KFZW = "Select both KFZW and KFMIOP map definitions above."

    /** KFMIRL on the nyet 5120 BIN: z u16 LE x 0.023438 at 0x14BEE, 16 x 12. [0][0] = `39 01` = 313 -> 7.34;
     *  [0][11] (0x14C04) = 8149 -> 190.996 ("191"); [8][5] (0x14CB8) = 3251 -> 76.2. */
    val NYET_KFMIRL_CELLS = listOf(Triple(0, 0, "7.34"), Triple(0, 11, "191"), Triple(8, 5, "76.2"))

    /** nyet XDF KFMIRL axes: x u16 LE x 0.001526 at 0x14BD6 (0 ... 65473 -> 99.91), y u16 LE x 0.25 at 0x14BB6 (440). */
    const val NYET_KFMIRL_X0 = "0"
    const val NYET_KFMIRL_X11 = "99.91"
    const val NYET_KFMIRL_Y0 = "440"
    const val NO_KFMIOP = "Select the KFMIOP map definition above."

    // ── Motronic ──────────────────────────────────────────────────────────
    /** 06A906018CG.xdf MLHFM: u16 LE at 0x7554, 0.125 x X - 200. Rows 0, 50, 100, 255: `40 06` = 1600 -> 0,
     *  `cb 06` = 1739 -> 17.375, `b2 08` = 2226 -> 78.25, `4b 1b` = 6987 -> 673.375 kg/h. */
    val MOTRONIC_MLHFM = listOf(0 to 0.0, 50 to 17.375, 100 to 78.25, 255 to 673.375)
    private val MOTRONIC =
        Plan(EcuPlatform.MOTRONIC, "Undefined", "-", reason = noKfzwTable("KFZW"), refusal = NO_KFZW)

    // ── which plan a pair gets ────────────────────────────────────────────

    private fun me7Plan(pair: BinPair): Plan {
        if (pair.xdfPath.contains("nyet")) {
            return Plan(
                EcuPlatform.ME7, "Undefined", "-", reason = noKfzwTable("KFZW"), refusal = NO_KFZW, nyet = true,
                kfmirlAxes = true
            )
        }
        val patched = pair.binPath.contains("16Bit")
        val axis = if (patched) ME7_16BIT else ME7_8BIT
        return when {
            // The S4 16-bit KP holds "KFZW 16" and no KFMIOP, so KFZW cannot be written from it alone.
            pair.isKp && pair.xdfPath.contains("16Bit KFZW") ->
                Plan(EcuPlatform.ME7, "KFZW 16", "grad KW", kfzw = ME7_16BIT, refusal = NO_KFMIOP)
            // 2019 KP: the profile takes the 8-bit "KFZW"; on a 16-bit BIN the user picks "KFZW 16".
            pair.isKp -> Plan(EcuPlatform.ME7, "KFZW", "grad KW", pick = "KFZW 16".takeIf { patched }, kfzw = axis)
            // The 2017 XDFs call the 16-bit load map "KFZW (16-bit load)"; on an unpatched BIN its load axis is
            // erased (0x10030.. = ff) and the ECU's 8-bit axis is the one in use.
            pair.xdfPath.contains("20170411") -> Plan(EcuPlatform.ME7, "KFZW (16-bit load)", "grad KW", kfzw = axis)
            else -> Plan(EcuPlatform.ME7, "KFZW", "grad KW", kfzw = axis)
        }
    }

    fun plan(pair: BinPair): Plan = when (pair.platform) {
        "ME7" -> me7Plan(pair)
        "MED17" -> med17Plan(pair.label)
        "MED9" -> MED9
        "Motronic" -> MOTRONIC
        else -> error("no expected values for ${pair.platform}")
    }

    /** Pull requests: one pair per platform, plus a tuned ME7 BIN with an XDF and a KP, a tuned MED17 BIN, and a
     *  pair whose user picks KFZW themselves, so a reopened app that lost the choice shows. */
    private val ALSO_QUICK =
        listOf("551M nyet 5120", "551M nyet 5120, nyet KP", "404E OTS stage-1", "551M 16-bit KFZW, 2019 KP")

    val inScope: List<BinPair>
        get() {
            if (BinSweepPairs.full) return BinSweepPairs.all
            val extra = ALSO_QUICK.map { label -> BinSweepPairs.all.single { it.label == label } }
            return BinSweepPairs.inScope + extra
        }

    // ── what a KP file must list ──────────────────────────────────────────

    /** A few maps each KP holds, read from the KP's own strings (and the 2019 KP's CSV export), and names it does
     *  not hold: what shows that the app's load of it has finished, and the picker check for the S4 KPs, which have
     *  no export. MxT lists a KP's "KFMIRL (AR 14A1C)" without the address note. */
    data class KpNames(val present: List<String>, val absent: List<String>)

    fun kpNames(kp: File): KpNames = when {
        kp.name.contains("16Bit KFZW") -> KpNames(
            listOf("KFZW 16", "KFZW2 16", "KFMIRL"),
            // "KVNPZ" and "KFFWTBR" are in the 2019 XDF, not in this KP.
            listOf("KFZW (16-bit load)", "KFFWTBR", "KFMIOP", "KVNPZ")
        )
        kp.name.contains("nyet") -> KpNames(
            // Its "KFPRG (RS4 1C226)" and "KFURL (RS4 1C2C2)" were not offered before #309 (neither a plain nor an
            // "(AR ...)" name); they are now, under the plain name, and not required here.
            listOf("KFMIRL", "KFDLULS", "KFLDRQ2", "KFPED_0_A", "DPVLMS", "LDRQ1DY"),
            listOf("KFZW", "KFZW 16", "KFMIOP", "KVNPZ")
        )
        else -> KpNames(
            listOf(
                "KFZW", "KFZW 16", "KFZW2", "KFZW2 16", "KFMIOP", "KFMIRL", "KFFWTBR",
                "KFLDIOPU", "KFPED_0_A"
            ),
            listOf("KFZW (16-bit load)")
        )
    }

    /** The uncompressed contents of a .kp (a WinOLS header followed by a zip), as text: every map name is in it. */
    fun kpText(kp: File): String {
        val raw = kp.readBytes()
        val start = (0..raw.size - 4).first {
            raw[it] == 'P'.code.toByte() && raw[it + 1] == 'K'.code.toByte() && raw[it + 2] == 3.toByte() && raw[it + 3] == 4.toByte()
        }
        val text = StringBuilder()
        ZipInputStream(ByteArrayInputStream(raw, start, raw.size - start)).use { zip ->
            while (zip.nextEntry != null) text.append(String(zip.readBytes(), Charsets.ISO_8859_1))
        }
        return text.toString()
    }

    // ── the 2019 KP's whole map list ──────────────────────────────────────

    private const val KP_2019 = "8D0907551M-20190711.kp"
    private const val KP_2019_EXPORT = "example/me7/kp/8D0907551M-20190711.csv"

    /**
     * Maps of the 2019 KP that MxT's KP reader does not offer yet (an open limitation, outside the Configuration
     * screen), by the ID WinOLS exports. Every other ID in the export must be in the picker. The maps the KP names
     * "NAME (RS4 <hex>)" are offered since #309, under the plain name, with the layout of the KP's counted record.
     */
    private val NOT_OFFERED_FROM_2019_KP: Set<String> = buildSet {
        fun ids(list: String) = addAll(list.split('|'))
        // The KP holds two entries under the ID that disagree: the export's "Scale" differs between its two rows
        // (DSLGRAD 0.03125 and 0.015625), or, for RAMPASR and LDHIA, the KP's two description texts do. MxT
        // merges definitions by name and offers neither.
        ids("DSLGRAD|DSLOFS|DPVDKDWG|DIFFMAX|PUSMAX|PUSMIN|DPVLMS|KFLAMKRL|LDEIAO|LDEIAP|LDEIAPS|LDEIAU")
        ids("UMDYLDR|DLUL|EDLDRP|DPDSVLU|PUMX|PSAPES|LDRQ1DY|LDRQ1ST|PUEBKV")
        ids("RAMPASR|LDHIA")
        // Rows of values for which the export gives no X and no Y address.
        ids("SLD04LDUB|SPU08LDUB|SDLDSUA|SNM16OPUW|SPL08LDUW|SPS08LDUW|KIFZGHG|NLDIAPU axis|STLDIA|FRLFSDP axis|ALNLS")
        // 16-bit words whose KP record does not agree with the 1x1 (NMAXOG: 2x1) size the export lists.
        ids("DFRBAF|DFRBAM|DFRVAF|DFRVAM|RKUKKUKA|TMNUUKA|TNSUUKA|TDTMMA|TDTMNP|TVCAMSR|VMINAMSR|TFMIZU|TNSC|NMAXOG")
        // IDs noted with a bare address. (The ones noted "(RS4 ...)" are offered since #309.)
        ids("MLWDSLMN (1B57A)")
        // "(AR ...)" IDs that MxT reads no layout for.
        ids("CWLAMKH (AR 10EBB)|CW_NOROMCHKRESET (AR 11F6B)|KFZW_UM  (AR 140D6)|KRFKLN or KRFKN (AR 19e03 or 19e13)")
        ids("VMAXTM (AR27F58)")
        // #138: "(AR ...)" maps whose axes WinOLS computes rather than stores in the KP, so they remain hints only.
        ids("MLHFM (AR 13974)|NMAXDVG (AR 27F06, RS4 1ECC6, 1ECB6)|KFWKSTAB (AR 14E42)")
        // Mixed-case names of patch code added to the file.
        ids("SpeedThreshold|LaunchRPM|IgnitionCutDuration|RPMThreshold|AccPedalThreshold|KFLDHBN_mBar|JumpToALNLS")
    }

    /** The names a KP's picker has to offer, and every name WinOLS knows in it. */
    data class WinOlsExport(val required: Set<String>, val all: Set<String>)

    /** WinOLS's own CSV export of [kp], read from its "ID" column; null for the private S4 KPs, which have none. */
    fun winOlsExport(kp: File): WinOlsExport? {
        if (kp.name != KP_2019) return null
        val csv = ReplayFixtures.file(KP_2019_EXPORT)
        ReplayFixtures.require(csv)
        // WinOLS leaves quotes inside descriptions unescaped, which a CSV library rejects. Each record is the line
        // that starts with its quoted ID and quoted address; continuation lines of a long value do not.
        val record = Regex("""(?m)^"([^"\n]*)","0x[0-9a-f]+",""")
        val ids = record.findAll(csv.readText(Charsets.UTF_8)).map { it.groupValues[1] }.filter { it != "-" }.toList()
        // The export has 476 records, 37 of them without an ID ("-").
        assertEquals(439, ids.size, "rows with an ID in ${csv.name}")
        assertEquals(emptySet(), NOT_OFFERED_FROM_2019_KP - ids.toSet(), "exclusions that ${csv.name} does not list")
        // "KFMIRL (AR 14A1C)" is the map KFMIRL; the note is the address in another file.
        // "KFURL (RS4 1C2C2)" likewise (#309): the picker offers the map under its plain name.
        fun name(id: String) = id.replace(Regex(""" \((?:AR|RS4) [^)]*\)$"""), "")
        return WinOlsExport(
            required = ids.filter { it !in NOT_OFFERED_FROM_2019_KP }.mapTo(LinkedHashSet(), ::name),
            all = ids.flatMapTo(HashSet()) { listOf(it, name(it)) }
        )
    }

    // ── what an XDF must list ─────────────────────────────────────────────

    /** The `<title>` of every table and constant in the XDF, read from its XML text, lower-cased. */
    fun xdfTitles(xdf: File): Set<String> {
        val bytes = xdf.readBytes()
        val text = runCatching {
            Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString()
        }.getOrElse { String(bytes, Charsets.ISO_8859_1) }
        val blocks = Regex("""<(XDFTABLE|XDFCONSTANT)\b.*?</\1>""", RegexOption.DOT_MATCHES_ALL)
        val title = Regex("""<title>(.*?)</title>""", RegexOption.DOT_MATCHES_ALL)
        return blocks.findAll(text).mapNotNull { title.find(it.value)?.groupValues?.get(1) }
            .map { unescape(it).trim().lowercase() }.toSet()
    }

    private fun unescape(s: String): String =
        Regex("""&#(x?)([0-9A-Fa-f]+);""").replace(s) {
            String(Character.toChars(it.groupValues[2].toInt(if (it.groupValues[1].isEmpty()) 10 else 16)))
        }.replace("&lt;", "<").replace("&gt;", ">").replace("&quot;", "\"").replace("&apos;", "'").replace("&amp;", "&")

    // ── preferences ───────────────────────────────────────────────────────

    /** The window menu's "Reset Preferences" (Main.kt), which lives outside [ui.navigation.MxTApp]. */
    fun resetPreferences() {
        MapPreferenceManager.clear()
        LogHeaderPreference.loadHeaders()
        XdfFilePreferences.clear()
        BinFilePreferences.clear()
        XdfFileChooserPreferences.clear()
        BinFileChooserPreferences.clear()
        KpFilePreferences.clear()
        KpFileChooserPreferences.clear()
    }

    /** Runs [block] as a user with nothing else loaded, and puts this machine's preferences back afterwards. */
    fun <T> withOwnPreferences(block: () -> T): T {
        val maps = MapPreferenceManager.snapshot()
        val platform = EcuPlatformPreference.platform
        val kp = KpFilePreferences.getStoredFile()
        val a2l = A2lFilePreferences.getStoredFile()
        val csv = WinOlsCsvFilePreferences.getStoredFile()
        try {
            A2lFilePreferences.clear()
            WinOlsCsvFilePreferences.clear()
            KfzwSwitchMapPreferences.clear()
            SharedAxisPreferences.clear()
            resetPreferences()
            return block()
        } finally {
            KfzwSwitchMapPreferences.clear()
            KpFilePreferences.clear()
            MapPreferenceManager.restore(maps)
            EcuPlatformPreference.platform = platform
            if (kp.path.isNotEmpty()) KpFilePreferences.setFile(kp)
            if (a2l.path.isNotEmpty()) A2lFilePreferences.setFile(a2l)
            if (csv.path.isNotEmpty()) WinOlsCsvFilePreferences.setFile(csv)
        }
    }

    /** Waits until the app's KP parser has published [kp]'s maps and nothing it does not hold. */
    fun awaitKpDefinitions(kp: File) {
        val names = kpNames(kp)
        fun published() = KpHintParser.definitions.value.mapTo(HashSet()) { it.name }
        val deadline = System.currentTimeMillis() + ReplayHarness.DEFAULT_TIMEOUT_MS
        while (published().let { now -> !now.containsAll(names.present) || names.absent.any { it in now } }) {
            assertTrue(
                System.currentTimeMillis() < deadline,
                "the app never published ${kp.name}'s maps; missing ${names.present - published()}"
            )
            Thread.sleep(50)
        }
    }

    /**
     * A KP opened on its own with [bin], through the preferences the Configuration screen's cards set. The
     * caller has started the app's parsers (see [ReplayTestBase]).
     */
    fun openKp(kp: File, bin: File): ReplaySession {
        ReplayFixtures.require(kp)
        ReplayFixtures.require(bin)
        ReplayHarness.ensureStarted()
        val dir = Files.createTempDirectory("mxt-replay-kp").toFile()
        val kpCopy = kp.copyTo(File(dir, kp.name))
        val binCopy = bin.copyTo(File(dir, bin.name))
        XdfFilePreferences.clear()
        // The closed XDF's definitions win over a KP's, so the BIN is not chosen while the app still holds them.
        val deadline = System.currentTimeMillis() + ReplayHarness.DEFAULT_TIMEOUT_MS
        while (XdfParser.tableDefinitions.value.isNotEmpty()) {
            assertTrue(System.currentTimeMillis() < deadline, "the app kept the closed XDF's definitions")
            Thread.sleep(50)
        }
        KpFilePreferences.setFile(kpCopy)
        awaitKpDefinitions(kp)
        // The BIN is the source of a car and the session works on its draft (see DraftSessions).
        val origin = DraftSessions.startCar(
            dir, binCopy, data.project.CarDefinitions(kp = kpCopy.absolutePath), EcuPlatformPreference.platform,
        )
        return DraftSessions.adopt(
            ReplaySession(dir, kpCopy, origin.draft.binFile, kpNames(kp).present, ReplayHarness.DEFAULT_TIMEOUT_MS), origin,
        ).also { it.awaitShownMatchesDisk() }
    }
}

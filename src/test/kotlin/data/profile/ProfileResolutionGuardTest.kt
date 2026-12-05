package data.profile

import data.parser.bin.BinParser
import data.parser.xdf.TableDefinition
import data.parser.xdf.XdfParser
import java.io.File
import java.io.FileInputStream
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertTrue
import support.GlobalTestStateSnapshot
import support.PrivateTestData
import support.RequiresPrivateTestData
import replay.ReplayFixtures

/**
 * Guard for the resolver change (Admiral condition on the mergeDefinitions +
 * ProfileManager changes): for every bundled profile on every fixture XDF, every
 * profile map reference must resolve to the same table as on master — except the
 * intended differences noted in [runGuard].
 *
 * "Master" resolution is re-implemented verbatim below (exact triple → loose
 * bidirectional name prefix → description prefix token) and compared entry by
 * entry against the new tiered resolver, with no BIN loaded (the per-BIN variant
 * choice is exercised by ProfileResolverMatrixTest). The full diff table is
 * printed for the PR body.
 */
class ProfileResolutionGuardTest {

    private val publicXdfs = listOf(
        "example/me7/xdf/8D0907551M-20190711.xdf",
        "example/me7/xdf/8D0907551M-20170411-16bit-kfzw.xdf",
        "example/med9/1K090711S.xdf",
        "example/motronic/06A906018CG.xdf"
    )

    // Installed by ./gradlew installPrivateTestData from me7-internal (#122).
    private val privateMed17Xdfs = listOf(
        "example/med17/404A/404A_normal.xdf",
        "example/med17/404E/404E_normal.xdf",
        "example/med17/404G/404G_normal.xdf",
        "example/med17/404H/404H_normal.xdf",
        "example/med17/404J/404J_normal.xdf",
        "example/med17/404L/404L_normal.xdf"
    )

    // The master MBox KFZW reference (the one intended change renamed it).
    private val masterMBoxKfzwRef =
        MapDefinitionRef("KFZW (16-bit load)", "Ignition angle map", "grad KW")

    private lateinit var state: GlobalTestStateSnapshot

    @BeforeTest fun setUp() {
        state = GlobalTestStateSnapshot.capture()
        BinParser.setMapListForTesting(emptyList()) // no BIN: pure XDF resolution
    }

    @AfterTest fun tearDown() = state.restore()

    /** Verbatim copy of master's applyProfile matching (exact → fuzzy name → fuzzy desc). */
    private fun masterResolve(ref: MapDefinitionRef, tableDefs: List<TableDefinition>): TableDefinition? {
        val exact = tableDefs.firstOrNull { def ->
            ref.tableName == def.tableName &&
                ref.tableDescription == def.tableDescription &&
                ref.unit == def.zAxis.unit
        }
        val fuzzyName = if (exact == null) {
            tableDefs.firstOrNull { def ->
                def.tableName.startsWith(ref.tableName, ignoreCase = true) ||
                    ref.tableName.startsWith(def.tableName, ignoreCase = true)
            }
        } else null
        val fuzzyDesc = if (exact == null && fuzzyName == null) {
            val refDescPrefix = ref.tableDescription.split(" ").firstOrNull()?.trim() ?: ""
            if (refDescPrefix.length >= 3) {
                tableDefs.firstOrNull { def ->
                    val defDescPrefix = def.tableDescription.split(" ").firstOrNull()?.trim() ?: ""
                    refDescPrefix.equals(defDescPrefix, ignoreCase = true) &&
                        (ref.unit.isEmpty() || def.zAxis.unit.isEmpty() || ref.unit.equals(def.zAxis.unit, ignoreCase = true))
                }
            } else null
        } else null
        return exact ?: fuzzyName ?: fuzzyDesc
    }

    private fun describe(def: TableDefinition?): String =
        def?.let { "${it.tableName} | ${it.tableDescription} | ${it.zAxis.unit}" } ?: "(unresolved)"

    @Test
    fun `every bundled profile resolves identically to master on every public fixture XDF, except the intended KFZW change`() {
        runGuard(publicXdfs.map { ReplayFixtures.file(it).also(ReplayFixtures::require) })
    }

    @Test
    @RequiresPrivateTestData
    fun `every bundled profile resolves identically to master on every private MED17 XDF`() {
        runGuard(privateMed17Xdfs.map { PrivateTestData.file(it) })
    }

    private fun runGuard(xdfFiles: List<File>) {
        val profiles = ProfileManager.loadBundledProfiles()
        assertTrue(profiles.isNotEmpty(), "bundled profiles must load")

        val diffs = mutableListOf<String>()
        val table = StringBuilder("| XDF | Profile | Key | Master | New |\n|---|---|---|---|---|\n")

        for (xdfFile in xdfFiles) {
            val xdfRel = xdfFile.path.substringAfter("example/").let { "example/" + it }
            val (_, defs) = XdfParser.parseToList(FileInputStream(xdfFile))

            for (profile in profiles) {
                val refs = profile.mapDefinitions.map { (k, v) -> k to v } +
                    (profile.multiMapDefinitions["KFZW_SWITCH"] ?: emptyList())
                        .mapIndexed { i, r -> "KFZW_SWITCH[$i]" to r }
                for ((key, ref) in refs) {
                    // Intended difference #1: the MBox KFZW reference now names the 551M
                    // 2019 XDF's real 16-bit table. Which same-titled KFZW the slot shows
                    // is decided against the parsed BIN when it is read (8-bit on the
                    // stock BIN, whatever the order of profile and parse —
                    // ProfileResolverMatrixTest, MapPreferenceLiveVariantTest). Only on
                    // the 551M XDFs.
                    val isMBoxKfzw = profile.name.contains("MBox") && key == "KFZW" &&
                        xdfRel.contains("8D0907551M")
                    val new = ProfileManager.resolveMapRef(ref, defs)
                    // Intended difference (Admiral ruling, W6): 404H and 404L have no
                    // "Ignition GDI ... (MAIN) Gasoline|Ethanol N" table, which the MED17
                    // profiles name for KFZW and the six switch maps. Master took the
                    // table named like the part before "(MAIN)", another map; the
                    // reference now stays unresolved and the tuner picks.
                    val isUnnamedGdiMain = profile.ecuPlatform == "MED17" &&
                        (key == "KFZW" || key in (0..5).map { "KFZW_SWITCH[$it]" }) &&
                        (xdfRel.endsWith("404H_normal.xdf") || xdfRel.endsWith("404L_normal.xdf")) &&
                        new == null
                    val isIntendedChange = isMBoxKfzw || isUnnamedGdiMain ||
                        // Intended difference (Admiral ruling): a reference whose triple
                        // matches nothing exactly must pick the exact-named table, not
                        // today's arbitrary loose-prefix hit. The AGU Motronic profile's
                        // KFZW ("KFZW"/"Zuendwinkelkennfeld") on the ME7 551M XDFs is the
                        // only such pairing among bundled profiles (master picked
                        // "KFZW2 (fnwue=1)"); only user-made profiles can observe this —
                        // no bundled profile has a name-only entry. Shown in the diff
                        // table either way.
                        (profile.name.contains("AGU") && key == "KFZW" && xdfRel.contains("8D0907551M"))
                    // Compare against master's behavior with master's reference values.
                    // Only the MBox KFZW reference itself was renamed; every other entry
                    // (AGU included) is compared with its own reference on both sides.
                    val masterRef = if (isMBoxKfzw) masterMBoxKfzwRef else ref
                    val old = masterResolve(masterRef, defs)
                    if (describe(old) != describe(new)) {
                        table.append("| $xdfRel | ${profile.name} | $key | ${describe(old)} | ${describe(new)} |\n")
                        if (!isIntendedChange) {
                            diffs += "$xdfRel / ${profile.name} / $key: master='${describe(old)}' new='${describe(new)}'"
                        }
                    }
                }
            }
        }

        println("PROFILE RESOLUTION DIFF (for the PR body):\n$table")
        assertTrue(
            diffs.isEmpty(),
            "Resolution changed beyond the intended differences:\n" + diffs.joinToString("\n")
        )
    }

    /**
     * Intended difference #2 (Admiral addition): the 551M 2019 XDF defines two MLHFM
     * tables over the same bytes at 0x14254 — 'Linearization of MAF voltage'
     * (kg/h, z = 0.100000 * X) and 'Linearization of MAF voltage (g/sec)'
     * (g/sec, z = 0.027778 * X). XdfParser sorts definitions by toString(), where
     * "(g/sec)" sorts before " - kg/h", so master's name-only mergeDefinitions kept
     * only the g/sec table and the MBox profile's MLHFM reference (kg/h) matched
     * nothing in the real pipeline's map list. After the triple dedupe it must
     * resolve to its own kg/h table.
     *
     * PR diff-table row: | 8D0907551M-20190711.xdf | Audi B5 S4 2.7T — MBox | MLHFM |
     * (unresolved through merged pipeline; only g/sec variant survived) |
     * MLHFM | Linearization of MAF voltage | kg/h |
     */
    @Test
    fun `MBox MLHFM resolves to its own kg-h table through the merged pipeline (intended difference)`() {
        val xdfFile = ReplayFixtures.file("example/me7/xdf/8D0907551M-20190711.xdf").also(ReplayFixtures::require)
        val (_, defs) = XdfParser.parseToList(FileInputStream(xdfFile))
        val mlhfmRef = MapDefinitionRef("MLHFM", "Linearization of MAF voltage", "kg/h")

        // Master pipeline: name-only dedupe over the toString()-sorted definitions.
        val masterMerged = run {
            val names = mutableSetOf<String>()
            defs.filter { names.add(it.tableName.lowercase()) }
        }
        val masterSurvivor = masterMerged.filter { it.tableName == "MLHFM" }
        assertTrue(
            masterSurvivor.size == 1 &&
                masterSurvivor.single().tableDescription == "Linearization of MAF voltage (g/sec)" &&
                masterSurvivor.single().zAxis.unit == "g/sec" &&
                masterSurvivor.single().zAxis.equation == "0.027778 * X",
            "master's merge kept only the g/sec MLHFM: " +
                masterSurvivor.map { "${it.tableDescription}|${it.zAxis.unit}|${it.zAxis.equation}" }
        )
        val masterEffective = masterMerged.firstOrNull {
            it.tableName == mlhfmRef.tableName &&
                it.tableDescription == mlhfmRef.tableDescription &&
                it.zAxis.unit == mlhfmRef.unit
        }
        assertTrue(masterEffective == null, "on master the kg/h MLHFM never reached the map list")

        // New pipeline: triple dedupe keeps both; the reference resolves to its own table.
        val merged = BinParser.mergeDefinitions(defs, emptyList())
        assertTrue(merged.count { it.tableName == "MLHFM" } == 2, "both MLHFM variants must survive")
        val resolved = ProfileManager.resolveMapRef(mlhfmRef, merged)
        assertTrue(resolved != null, "MLHFM must resolve")
        assertTrue(resolved!!.tableDescription == "Linearization of MAF voltage", resolved.tableDescription)
        assertTrue(resolved.zAxis.unit == "kg/h", resolved.zAxis.unit)
        assertTrue(resolved.zAxis.equation == "0.100000 * X", resolved.zAxis.equation)
        assertTrue(resolved.zAxis.address == 0x14254, "z @0x${resolved.zAxis.address.toString(16)}")
    }
}

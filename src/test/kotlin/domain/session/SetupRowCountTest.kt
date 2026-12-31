package domain.session

import data.model.EcuPlatform
import data.parser.xdf.TableDefinition
import data.project.Car
import data.project.CarContext
import di.MxTKoin
import domain.model.carcheck.CarCheckResult
import domain.model.carcheck.MapWriteBack
import domain.port.CalibrationMapSlot
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.io.TempDir
import support.TestCarFixture
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * #684: Setup's rows and their total are the same whatever is chosen; only the number written back differs. Each
 * total is the number of rows counted by hand from the definition: the platform's picker slots, the maps its steps
 * name that the definition lacks, and the step maps no slot holds.
 */
class SetupRowCountTest {
    private companion object {
        const val RKW_DNWA = "Rel fuel mass fac inj type corr HO1"
        const val IGNITION_DNWA = "Ignition GDI+-PFI ex cam control/std valve lift (MAIN)"
    }

    @TempDir
    lateinit var root: File

    private class Read(val state: CarCheckState) {
        private val inventory = requireNotNull(state.setupMaps)
        val entries = inventory.entries
        val rows = entries.map { it.title }
        val written = inventory.writtenBack
        val total = inventory.total
        val unwritten = entries.filter { it.outcome != MapWriteBack.WrittenBack }
            .map { "${it.title}=${it.definition?.tableName} ${(it.outcome as? MapWriteBack.Failed)?.reason.orEmpty()}" }
    }

    private enum class Mode { PROFILE, NONE, PICK }

    private fun read(
        family: EcuPlatform,
        bin: File,
        xdf: File,
        mode: Mode,
        picks: List<Pair<CalibrationMapSlot, String>> = emptyList(),
        profileHas: String = "",
        outcome: ((TableDefinition) -> MapWriteBack)? = null,
    ): Read {
        val dir = Files.createTempDirectory(root.toPath(), "setup-rows").toFile()
        return TestCarFixture(File(dir, "store")).use { app ->
            val profileName = app.workspace.state.value.defaultProfiles
                .first { it.ecuPlatform == family.name && profileHas in it.name }.name
            val opened = app.openCar(
                family, bin.copyTo(File(dir, "car.bin")), xdf.copyTo(File(dir, "car.xdf")),
                profileName = if (mode == Mode.PROFILE) profileName else Car.NO_PROFILE,
            )
            if (mode == Mode.PROFILE) {
                app.applyProfile(app.workspace.state.value.defaultProfiles.first { it.name == profileName })
            }
            for ((slot, title) in picks) {
                app.selectMap(slot, app.tables.first { it.first.tableName == title }.first)
            }
            val (scope, session) = MxTKoin.openCarScope(app.koin, CarContext.forCar(requireNotNull(app.openCar ?: opened.car)))
            try {
                val service = if (outcome == null) CarCheckService(session, app.controller)
                else CarCheckService(session, app.controller, writeBack = { _, steps, _ ->
                    CarCheckResult.Checked(steps.flatten().associateWith(outcome))
                })
                service.start()
                Read(runBlocking { withTimeout(120_000) { service.state.first { it.setupMaps != null } } })
            } finally {
                scope.close()
            }
        }
    }

    private fun assertSameRows(
        total: Int,
        written: List<Int>,
        family: EcuPlatform,
        bin: File,
        xdf: File,
        pick: List<Pair<CalibrationMapSlot, String>>,
        names: List<String>? = null,
    ) {
        val reads = listOf(
            read(family, bin, xdf, Mode.PROFILE),
            read(family, bin, xdf, Mode.NONE),
            read(family, bin, xdf, Mode.PICK, pick),
        )
        assertEquals(listOf(total, total, total), reads.map { it.total }, "rows: ${reads.map { it.rows }}")
        assertEquals(listOf(total, total, total), reads.map { it.rows.size })
        assertEquals(reads[0].rows, reads[1].rows, "No profile lists other rows than the profile")
        assertEquals(reads[0].rows, reads[2].rows, "A hand-picked map changes the rows")
        assertEquals(written, reads.map { it.written }, "not written with the profile: ${reads[0].unwritten}")
        if (names != null) assertEquals(names, reads[0].rows)
    }

    private val me7Bin = File("binaries/me7/8D0907551M-0002.bin")
    private val me7Xdf = File("binaries/me7/8D0907551M-0002.xdf")

    @Test
    fun `ME7 lists the same 81 rows with a profile, No profile and a hand pick no step writes`() {
        assertSameRows(
            81, listOf(75, 62, 63), EcuPlatform.ME7, me7Bin, me7Xdf,
            listOf(CalibrationMapSlot.KFWDKMSN to "KFWDKMSN"),
        )
    }

    @Test
    fun `ME7 two slots holding one map both show its result`() {
        val one = read(
            EcuPlatform.ME7, me7Bin, me7Xdf, Mode.PICK,
            listOf(CalibrationMapSlot.KFWDKMSN to "KFWDKMSN", CalibrationMapSlot.KFPBRKNW to "KFWDKMSN"),
        )
        assertEquals(81, one.total)
        assertEquals(64, one.written)
    }

    @Test
    fun `a map no step writes takes no step off the rail and puts none back`() {
        val pick = listOf(CalibrationMapSlot.KFWDKMSN to "KFWDKMSN")
        val refused = MapWriteBack.Failed("refused")
        for ((steps, setupOnly) in listOf(refused to MapWriteBack.WrittenBack, MapWriteBack.WrittenBack to refused)) {
            val checked = read(EcuPlatform.ME7, me7Bin, me7Xdf, Mode.PICK, pick) {
                if (it.tableName == "KFWDKMSN") setupOnly else steps
            }
            assertEquals(setupOnly, checked.entries.single { it.title == "KFWDKMSN" }.outcome)
            // Every step map refused keeps every step, and every step map written back fails none.
            assertEquals(emptySet(), checked.state.failedSteps)
        }
    }

    @Test
    fun `MED9 lists the same 20 rows in every mode`() {
        assertSameRows(
            20, listOf(11, 1, 2), EcuPlatform.MED9,
            File("example/med9/MED9_STOCK.bin"), File("example/med9/1K090711S.xdf"),
            listOf(CalibrationMapSlot.KFMIRL to "Specified Load (KFMIRL)"),
            // MED9's sixteen slots, the three VE maps the definition lacks, and the one map no slot holds.
            listOf(
                "KRKTE", "KFMIOP", "KFMIRL", "KFZWOP", "KFZW", "KFVPDKSD", "WDKUGDN", "KFWDKMSN", "KFLDRL", "KFLDIMX",
                "KFLDHBN", "KFLDIOPU", "KFWTBR", "KFLDRQ0", "KFLDRQ1", "KFLDRQ2", "KFURL", "KFPRG", "KFPBRK", "LDXRN",
            ),
        )
    }

    @Test
    fun `Motronic lists the same 6 rows in every mode`() {
        assertSameRows(
            6, listOf(1, 0, 1), EcuPlatform.MOTRONIC,
            File("example/motronic/06A906018CG.bin"), File("example/motronic/06A906018CG.xdf"),
            listOf(CalibrationMapSlot.MLHFM to "MLHFM"),
            listOf("MLHFM", "FGAT0", "KHFM", "TVUB", "TEMIN", "KFTLWS"),
        )
    }

    @Test
    fun `the made-up MED17 car lists the same 88 rows in every mode`() {
        val car = Med17MadeUpCar(Files.createTempDirectory(root.toPath(), "med17").toFile())
        // 74 maps no slot holds, all written back. The bundled profile adds the nine slots whose maps the car names
        // as it does (KFMIOP, KFMIRL, KFZW, KFLDRL, KFLDIMX, KFLDIOPU, KFLDRQ0 to Q2).
        assertSameRows(
            88, listOf(83, 74, 75), EcuPlatform.MED17, car.bin, car.xdf,
            listOf(CalibrationMapSlot.KFMIOP to "KFMIOP"),
        )
        // A row without a picker is named by the map's symbol, also where the DS1 title carries none. Gasoline 0's
        // ignition and fuel correction maps are picker rows, so three and four of each are left.
        val rows = read(EcuPlatform.MED17, car.bin, car.xdf, Mode.NONE).rows
        for ((symbol, count) in listOf(
            "KRKATE" to 4, "InjSys_facPrtnPfiGdiHomNrmWrm_GM" to 4, "IgCtl_agGDIout_GM" to 3,
            "InjSys_RelMCorHom1_MAP" to 4,
        )) {
            assertEquals(count, rows.count { it == symbol }, symbol)
        }
    }

    /**
     * A MED17 definition by the names of the bundled DNWA profile, which differ from the first MED17 profile's for
     * ignition and for the fuel correction. Every map shares one engine-speed axis.
     */
    private fun dnwaDefinition(): Pair<File, File> {
        val definition = Med17MadeUpDefinition()
        val rpm = definition.axis(listOf(1000, 2000, 3000, 4000), "rpm")
        val load = definition.axis(listOf(20, 60, 100, 140), "%")
        fun map(title: String, unit: String, description: String) =
            definition.map(title, load, rpm, unit, 0.1, description) { x, y -> 10.0 + x + y }
        map(RKW_DNWA, "-", "InjSys_RelMCorHom1_MAP rl_w(%) vs nmot_w(1/min) = --")
        for ((title, suffix) in listOf("" to "", " BDE op" to "GDI", " SRE op" to "PFI",
            " BDE must be able to SRE" to "GDIPFI")) {
            map(
                "Opt model ref ignition$title", "°KW",
                "ZWOPTL1_CL.TrqMod_agOpt.TrqMod_agOpt${suffix}_GM rlmdzs_w(%) vs nmot_w(1/min) = Grad KW",
            )
        }
        for (fuel in listOf("Gasoline 0", "Ethanol 0")) {
            map("$IGNITION_DNWA $fuel", "°KW", "IgCtl_agGDIPFIOut_GM_0_ $fuel rlzwgru_w(%) vs nmot_w(1/min)")
        }
        map("$IGNITION_DNWA Gasoline 1", "°KW", "$IGNITION_DNWA Gasoline 1")
        val dir = Files.createTempDirectory(root.toPath(), "dnwa").toFile()
        val bin = File(dir, "dnwa.bin")
        val xdf = File(dir, "dnwa.xdf")
        definition.write(bin, xdf)
        return bin to xdf
    }

    @Test
    fun `MED17 lists a variant profile's picker maps in their picker rows only`() {
        val (bin, xdf) = dnwaDefinition()
        val reads = listOf(
            read(EcuPlatform.MED17, bin, xdf, Mode.PROFILE, profileHas = "DNWA"),
            read(EcuPlatform.MED17, bin, xdf, Mode.NONE),
        )
        assertEquals(reads[0].rows, reads[1].rows)
        for (read in reads) {
            // Of the eight maps, KFZWOP, KFZW and rk_w each have a picker row.
            assertEquals(
                listOf(
                    "$IGNITION_DNWA Ethanol 0", "$IGNITION_DNWA Gasoline 1", "Opt model ref ignition BDE must be able to SRE",
                    "Opt model ref ignition BDE op", "Opt model ref ignition SRE op",
                ),
                read.entries.filter { it.slot == null }.mapNotNull { it.definition?.tableName }.sorted(),
            )
        }
        val held = reads[0].entries.filter { it.slot != null }.associate { it.slot to it.definition?.tableName }
        assertEquals("$IGNITION_DNWA Gasoline 0", held[CalibrationMapSlot.KFZW])
        assertEquals(RKW_DNWA, held[CalibrationMapSlot.RKW])
    }

    @Test
    fun `a MED17 row takes the ASAP2 name without its module or array index`() {
        val (bin, xdf) = dnwaDefinition()
        val symbols = read(EcuPlatform.MED17, bin, xdf, Mode.NONE).entries.filter { it.slot == null }
            .associate { it.definition?.tableName to it.title }
        assertEquals("TrqMod_agOptGDI_GM", symbols["Opt model ref ignition BDE op"])
        assertEquals("TrqMod_agOptPFI_GM", symbols["Opt model ref ignition SRE op"])
        assertEquals("TrqMod_agOptGDIPFI_GM", symbols["Opt model ref ignition BDE must be able to SRE"])
        // The description names the map; the title with no such description is a DS1 GDI+-PFI one.
        assertEquals("IgCtl_agGDIPFIOut_GM", symbols["$IGNITION_DNWA Ethanol 0"])
        assertEquals("IgCtl_agGDIPFIOut_GM", symbols["$IGNITION_DNWA Gasoline 1"])
    }

    @Test
    fun `a stock MED17 ignition row takes the symbol before its array index`() {
        val definition = Med17MadeUpDefinition()
        val rpm = definition.axis(listOf(1000, 2000, 3000, 4000), "rpm")
        val load = definition.axis(listOf(20, 60, 100, 140), "%")
        definition.map(
            "Ignition angle with the flap closed", load, rpm, "°KW", 0.1,
            "IgCtl_agGDIOutLBK_GM_0_ rlzwgru_w(%) vs nmot_w(1/min)",
        ) { x, y -> 10.0 + x + y }
        val dir = Files.createTempDirectory(root.toPath(), "stock").toFile()
        val bin = File(dir, "stock.bin")
        val xdf = File(dir, "stock.xdf")
        definition.write(bin, xdf)
        val row = read(EcuPlatform.MED17, bin, xdf, Mode.NONE).entries
            .single { it.definition?.tableName == "Ignition angle with the flap closed" }
        assertEquals("IgCtl_agGDIOutLBK_GM", row.title)
    }

    @Test
    fun `a row whose title is prose takes the symbol its description starts with`() {
        val bin = File(root, "faults.bin").apply { writeBytes(ByteArray(512)) }
        val xdf = File(root, "faults.xdf").apply {
            writeText(
                """
                <XDFFORMAT version="1.60">
                  <XDFCONSTANT>
                    <title>Minimum engine speed for the boost fault</title>
                    <description>NDLDRAPU engine speed threshold</description>
                    <EMBEDDEDDATA mmedaddress="0x100" mmedelementsizebits="16"/>
                    <MATH equation="X"><VAR id="X"/></MATH>
                  </XDFCONSTANT>
                </XDFFORMAT>
                """.trimIndent(),
            )
        }
        val rows = read(EcuPlatform.ME7, bin, xdf, Mode.NONE).entries
        assertEquals("NDLDRAPU", rows.single { it.slot == null && it.definition != null }.title)
    }
}

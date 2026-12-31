package replay

import androidx.compose.ui.geometry.Size
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import data.model.EcuPlatform
import data.project.Car
import data.profile.ConfigurationProfile
import data.profile.MapDefinitionRef
import data.project.CarSetup
import data.project.MapAssignment
import domain.port.CalibrationMapSlot
import domain.session.IGNITION_DNWA
import domain.session.med17DnwaDefinition
import org.junit.jupiter.api.io.TempDir
import replay.AxisRescalerKfzwSession.tagText
import support.TestCarFixture
import support.runReplayUiTest
import ui.navigation.MxTApp
import ui.theme.MxTTheme
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes

@OptIn(ExperimentalTestApi::class)
class SetupMapInventoryReplayTest : ReplayTestBase() {
    @TempDir
    lateinit var root: File

    private val motronicBin = File("example/motronic/06A906018CG.bin")
    private val motronicXdf = File("example/motronic/06A906018CG.xdf")

    @Test
    fun `No profile counts the unchosen Motronic MLHFM once as missing`() {
        openSetup(EcuPlatform.MOTRONIC, motronicBin, motronicXdf, profileName = Car.NO_PROFILE) {
            assertMotronicRows(0)
            assertUnchosen("MLHFM")
            onNodeWithTag("rail-sub-Fueling").performClick()
            onNodeWithTag("step-MAF").assertIsDisplayed()
        }
    }

    @Test
    fun `an unchosen Motronic MLHFM cannot add a second refusal row`() {
        openSetup(EcuPlatform.MOTRONIC, motronicBin, refusedMlhfm(), profileName = Car.NO_PROFILE) {
            assertMotronicRows(0)
            assertUnchosen("MLHFM")
            onNodeWithTag("config-map-check-failed").assertDoesNotExist()
            onNodeWithTag("rail-sub-Fueling").performClick()
            onNodeWithTag("step-MAF").assertIsDisplayed()
        }
    }

    @Test
    fun `an unchosen refused map leaves MAF available when another map passes`() {
        val xdf = refusedMlhfm().apply {
            writeText(readText().replace("</XDFFORMAT>", """
                <XDFCONSTANT>
                    <title>KFTLWS</title>
                    <EMBEDDEDDATA mmedaddress="0x6A37" mmedelementsizebits="16"/>
                    <MATH equation="X"><VAR id="X"/></MATH>
                </XDFCONSTANT>
                </XDFFORMAT>
            """.trimIndent()))
        }
        openSetup(EcuPlatform.MOTRONIC, motronicBin, xdf, profileName = Car.NO_PROFILE) {
            onNodeWithTag("rail-sub-Fueling").assertIsDisplayed().performClick()
            onNodeWithTag("step-MAF").assertIsDisplayed()
            onNodeWithTag("rail-sub-Setup").performClick()
            assertMotronicRows(1)
            assertUnchosen("MLHFM")
            onNodeWithTag("config-map-check-failed").assertDoesNotExist()
        }
    }

    @Test
    fun `a chosen Motronic MLHFM shows its refusal once in the picker row`() {
        openSetup(EcuPlatform.MOTRONIC, motronicBin, refusedMlhfm(), picks = listOf(CalibrationMapSlot.MLHFM to "MLHFM")) {
            assertMotronicRows(0)
            assertEquals("MLHFM", tagText("config-map-row-name-MLHFM"))
            onNodeWithTag("config-map-row-reason-MLHFM").performScrollTo().assertIsDisplayed()
            onNodeWithText("Refusing to write 'MLHFM'", substring = true).assertIsDisplayed()
            onNodeWithTag("config-map-check-failed").assertExists()
        }
    }

    @Test
    fun `MED17 has one Fuel Trim row and no ME7 ignition or monitor maps`() {
        val (bin, xdf) = med17InjectorFixture()
        val setup = CarSetup(maps = mapOf(
            CalibrationMapSlot.KRKTE_PFI.storageKey to MapAssignment("KRKATEPFI", null, "-"),
            CalibrationMapSlot.KRKTE_GDI.storageKey to MapAssignment("KRKATE", null, "-"),
        ))
        openSetup(EcuPlatform.MED17, bin, xdf, profileName = Car.NO_PROFILE, setup = setup) {
            assertMed17Rows(2)
            assertUnchosen("rk_w (Fuel Trim)")
        }
    }

    @Test
    fun `Motronic profile and manual MLHFM selection show the same six entries`() {
        for (mode in listOf(PickMode.PROFILE, PickMode.MANUAL)) {
            openSetup(EcuPlatform.MOTRONIC, motronicBin, motronicXdf,
                picks = listOf(CalibrationMapSlot.MLHFM to "MLHFM"), mode = mode,
            ) {
                assertMotronicRows(1)
                assertEquals("MLHFM", tagText("config-map-row-name-MLHFM"))
            }
        }
    }

    @Test
    fun `ME7 Setup counts only the chosen slots and the two named sensor constants`() {
        val bin = File("binaries/me7/8D0907551M-0002.bin")
        val xdf = thinDefinition(File("binaries/me7/8D0907551M-0002.xdf"), "MLHFM", "KRKTE", "DSLGRAD", "DSLOFS")
        val picks = listOf(CalibrationMapSlot.MLHFM to "MLHFM", CalibrationMapSlot.KRKTE to "KRKTE")
        // Four distinct maps remain in the public XDF after removing the other tables and
        // identical views: two slot-based maps and two sensor constants chosen by name.
        val rows = listOf(
            "KRKTE", "MLHFM", "KFMIOP", "KFMIRL", "KFZWOP", "KFZW", "KFVPDKSD", "WDKUGDN",
            "KFWDKMSN", "KFLDRL", "KFLDIMX", "KFPBRK", "KFPBRKNW", "KFPRG", "KFLDIOPU",
            "KFFWTBR", "KFLDRQ0", "KFLDRQ1", "KFLDRQ2", "KFURL", "KUMSRL", "KISRM",
            "MDNORM", "KFZWOP2", "KFZW2", "KFMI_UM", "KFMIZUFIL", "KFMIZUOF", "KFZW_UM",
            "LDRXN", "LDRXNZK", "KFLDHBN", "NDLDRAPU", "TDLDRA", "EDLDRP", "SDLDRL",
            "KFTARX", "KFTARXZK", "LDIATA", "FWFTBRTA", "KFZWWLNM", "DSLGRAD", "DSLOFS",
        )
        for ((mode, written) in listOf(PickMode.NONE to 2, PickMode.MANUAL to 3, PickMode.PROFILE to 4)) {
            openSetup(EcuPlatform.ME7, bin, xdf, picks = picks, mode = mode) {
                assertRows(written, rows)
                if (mode == PickMode.NONE) assertUnchosen("MLHFM")
                if (mode != PickMode.PROFILE) assertUnchosen("KRKTE")
            }
        }
    }

    @Test
    fun `MED9 Setup lists the two available slot maps and the absent family maps once`() {
        val bin = File("example/med9/MED9_STOCK.bin")
        val kfmirl = "Specified Load (KFMIRL)"
        val krkate = "Conversion of Relative Fuel Mass into Effective Injection time (KRKATE)"
        val xdf = thinDefinition(File("example/med9/1K090711S.xdf"), kfmirl, krkate)
        val picks = listOf(CalibrationMapSlot.KFMIRL to kfmirl, CalibrationMapSlot.KRKTE to krkate)
        // The two public tables each occupy one slot. MED9 has no MAF or ME7 torque-monitor maps.
        for ((mode, written) in listOf(PickMode.NONE to 0, PickMode.MANUAL to 1, PickMode.PROFILE to 2)) {
            openSetup(EcuPlatform.MED9, bin, xdf, picks = picks, mode = mode) {
                assertMed9Rows(written)
                if (mode == PickMode.NONE) assertUnchosen("KFMIRL")
                if (mode != PickMode.PROFILE) assertUnchosen("KRKTE")
            }
        }
    }

    @Test
    fun `MED9 Setup does not name ME7 torque or cam switch maps when Torque and Timing is absent`() {
        val bin = File("example/med9/MED9_STOCK.bin")
        val krkate = "Conversion of Relative Fuel Mass into Effective Injection time (KRKATE)"
        val xdf = thinDefinition(File("example/med9/1K090711S.xdf"), krkate)
        openSetup(EcuPlatform.MED9, bin, xdf, picks = listOf(CalibrationMapSlot.KRKTE to krkate), mode = PickMode.PROFILE) {
            assertMed9Rows(1)
            onNodeWithTag("rail-sub-Torque & Timing").assertDoesNotExist()
        }
    }

    private fun ComposeUiTest.assertMed9Rows(written: Int) {
        assertRows(written, listOf(
            "KRKTE", "KFMIOP", "KFMIRL", "KFZWOP", "KFZW", "KFVPDKSD", "WDKUGDN", "KFWDKMSN",
            "KFLDRL", "KFLDIMX", "KFLDHBN", "KFLDIOPU", "KFWTBR", "KFLDRQ0", "KFLDRQ1", "KFLDRQ2",
            "KFURL", "KFPRG", "KFPBRK", "LDRXN", "LDRXNZK",
        ))
    }

    @Test
    fun `MED17 leaves each unchosen injector slot in the denominator once`() {
        val (bin, xdf) = med17InjectorFixture()
        val picks = listOf(CalibrationMapSlot.KRKTE_PFI to "KRKATEPFI", CalibrationMapSlot.KRKTE_GDI to "KRKATE")
        for ((mode, written) in listOf(PickMode.NONE to 0, PickMode.MANUAL to 1, PickMode.PROFILE to 2)) {
            openSetup(EcuPlatform.MED17, bin, xdf, picks = picks, mode = mode) {
                assertMed17Rows(written)
                if (mode == PickMode.NONE) assertUnchosen("KRKATE (Port)")
                if (mode != PickMode.PROFILE) assertUnchosen("KRKATE (Direct)")
            }
        }
    }

    @Test
    fun `a row without a picker shows the map's symbol, its title and no link`() {
        val title = "Max Load (LDXRN)"
        openSetup(EcuPlatform.MED9, File("example/med9/MED9_STOCK.bin"), File("example/med9/1K090711S.xdf")) {
            onNodeWithTag("config-map-row-$title").performScrollTo().assertIsDisplayed()
            val inRow = hasAnyAncestor(hasTestTag("config-map-row-$title"))
            onNode(inRow and hasText("LDXRN")).assertIsDisplayed()
            assertEquals(title, tagText("config-map-row-name-$title"))
            onNodeWithTag("config-map-select-$title").assertDoesNotExist()
        }
    }

    @Test
    fun `a MED17 row without a picker shows the ASAP2 name on the page`() {
        val (bin, xdf) = med17DnwaDefinition(root)
        openSetup(EcuPlatform.MED17, bin, xdf, profileName = Car.NO_PROFILE) {
            for ((title, symbol) in listOf(
                "Opt model ref ignition BDE op" to "TrqMod_agOptGDI_GM",
                "$IGNITION_DNWA Ethanol 0" to "IgCtl_agGDIPFIOut_GM",
            )) {
                onNodeWithTag("config-map-row-$title").performScrollTo().assertIsDisplayed()
                val inRow = hasAnyAncestor(hasTestTag("config-map-row-$title"))
                onNode(inRow and hasText(symbol)).assertIsDisplayed()
                assertEquals(title, tagText("config-map-row-name-$title"))
            }
        }
    }

    private enum class PickMode { NONE, MANUAL, PROFILE }

    private fun thinDefinition(source: File, vararg titles: String): File {
        val table = Regex("<(XDFTABLE|XDFCONSTANT)\\b[^>]*>.*?</\\1>", RegexOption.DOT_MATCHES_ALL)
        val title = Regex("<title>(.*?)</title>")
        val kept = linkedSetOf<String>()
        return File(root, "thin.xdf").apply {
            writeText(table.replace(source.readText()) { block ->
                val name = title.find(block.value)?.groupValues?.get(1)
                if (name != null && name in titles && kept.add(name)) block.value else ""
            })
            assertEquals(titles.toSet(), kept)
        }
    }

    private fun ComposeUiTest.assertMotronicRows(written: Int) {
        // The public definition has one writable table (MLHFM). The other five
        // are the injector and Alpha-N maps named in the Motronic workflow.
        assertRows(written, listOf("MLHFM", "FGAT0", "KHFM", "TVUB", "TEMIN", "KFTLWS"))
    }

    private fun ComposeUiTest.assertMed17Rows(written: Int) {
        // The sparse fixture below has only the two injector scalars. The remaining
        // names are the MED17 workflow's picker rows and its absent step maps.
        assertRows(written, listOf(
            "KRKATE (Port)", "KRKATE (Direct)", "TVUB (Port)", "KFMIOP", "KFMIRL", "KFZWOP", "KFZW",
            "KFLDRL", "KFLDIMX", "KFLDIOPU", "KFLDRQ0", "KFLDRQ1", "KFLDRQ2", "rk_w (Fuel Trim)",
            "PFI Share", "Pressure Sensors", "MDNORM", "LDRXN", "LDRXNZK", "KFLDHBN",
            "LDIATA", "BstCtl_rIntglLimAmbT_M", "KFRLXTSRN",
        ))
    }

    private fun ComposeUiTest.assertRows(written: Int, titles: List<String>) {
        val inPlate = hasAnyAncestor(hasTestTag("config-maps-in-definition"))
        val nodes = onAllNodes(inPlate, useUnmergedTree = true).fetchSemanticsNodes()
        val actualTitles = nodes.mapNotNull { it.config.getOrNull(SemanticsProperties.TestTag) }
            .filter { it.startsWith("config-map-row-name-") }
            .map { it.removePrefix("config-map-row-name-") }
        assertEquals(
            "${written} of ${titles.size} read and written back",
            tagText("config-map-count"),
            "Setup rows: $actualTitles",
        )
        assertEquals(titles.sorted(), actualTitles.sorted())
        val count = onNodeWithTag("config-map-count").performScrollTo().assertIsDisplayed()
        val layouts = mutableListOf<TextLayoutResult>()
        count.performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
        val layout = layouts.single()
        assertTrue(!layout.multiParagraph.didExceedMaxLines && (0 until layout.lineCount).all { line ->
            !layout.isLineEllipsized(line) && layout.getLineRight(line) <= layout.size.width + 1f &&
                layout.getLineBottom(line) <= layout.size.height + 1f
        }, "The Setup count must fit at 1440 px")
    }

    private fun ComposeUiTest.assertUnchosen(title: String) {
        onNodeWithTag("config-map-row-$title").performScrollTo().assertIsDisplayed()
        val inRow = hasAnyAncestor(hasTestTag("config-map-row-$title"))
        onNode(inRow and hasText("Not found")).assertIsDisplayed()
        onNodeWithTag("config-map-select-$title").assertIsDisplayed()
    }

    private fun openSetup(
        family: EcuPlatform,
        bin: File,
        xdf: File,
        profileName: String? = null,
        setup: CarSetup = CarSetup(),
        picks: List<Pair<CalibrationMapSlot, String>> = emptyList(),
        mode: PickMode = if (picks.isEmpty()) PickMode.NONE else PickMode.MANUAL,
        assertSetup: ComposeUiTest.() -> Unit,
    ) {
        assertTrue(bin.isFile && xdf.isFile, "Setup replay needs the fixture BIN and XDF")
        val store = Files.createTempDirectory(root.toPath(), "inventory-store").toFile()
        TestCarFixture(store).use { app ->
            app.openCar(family, bin.copyTo(File(store, "replay.bin")), xdf.copyTo(File(store, "replay.xdf")),
                profileName = profileName ?: Car.NO_PROFILE, setup = setup)
            when (mode) {
                PickMode.NONE -> Unit
                PickMode.MANUAL -> {
                    val (slot, title) = picks.first()
                    app.selectMap(slot, app.tables.single { it.first.tableName == title }.first)
                }
                PickMode.PROFILE -> {
                    val profile = ConfigurationProfile(
                        name = "Setup inventory profile", ecuPlatform = family.name,
                        mapDefinitions = picks.associate { (slot, title) ->
                            slot.profileKeys.first() to MapDefinitionRef(tableName = title)
                        },
                    )
                    app.controller.profileCatalog.addUserProfile(profile)
                    assertNull(app.applyProfile(profile))
                }
            }
            runReplayUiTest(size = Size(1440f, 1100f), testTimeout = 2.minutes) {
                setContent { app.ProvideKoin { MxTTheme(darkTheme = false) { MxTApp() } } }
                onNodeWithTag("rail-sub-Setup").performClick()
                waitUntil(timeoutMillis = 30_000) {
                    tagText("config-map-count").endsWith("read and written back")
                }
                assertSetup()
            }
        }
    }

    private fun refusedMlhfm(): File = File(root, "non-invertible.xdf").apply {
        val equation = Regex("""(id="z".*?<MATH equation=")[^"]*""", RegexOption.DOT_MATCHES_ALL)
        val original = motronicXdf.readText()
        assertTrue(equation.containsMatchIn(original))
        writeText(equation.replace(original) { it.groupValues[1] + "Math.sqrt(X)" })
    }

    private fun med17InjectorFixture(): Pair<File, File> {
        val bin = File(root, "med17.bin").apply { writeBytes(ByteArray(4096)) }
        val xdf = File(root, "med17.xdf").apply {
            writeText("""
                <XDFFORMAT version="1.60">
                  <XDFTABLE>
                    <title>KRKATEPFI</title>
                    <XDFAXIS id="z">
                      <EMBEDDEDDATA mmedaddress="0x100" mmedelementsizebits="16" mmedrowcount="1" mmedcolcount="1"/>
                      <MATH equation="X"><VAR id="X"/></MATH>
                    </XDFAXIS>
                  </XDFTABLE>
                  <XDFTABLE>
                    <title>KRKATE</title>
                    <XDFAXIS id="z">
                      <EMBEDDEDDATA mmedaddress="0x102" mmedelementsizebits="16" mmedrowcount="1" mmedcolcount="1"/>
                      <MATH equation="X"><VAR id="X"/></MATH>
                    </XDFAXIS>
                  </XDFTABLE>
                </XDFFORMAT>
            """.trimIndent())
        }
        return bin to xdf
    }

}

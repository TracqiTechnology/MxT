package replay

import androidx.compose.ui.geometry.Size
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import data.model.EcuPlatform
import data.project.Car
import data.project.CarDefinitions
import data.project.CarSetup
import data.project.MapAssignment
import di.CarScopeOwner
import domain.model.carcheck.CarCheckResult
import domain.model.carcheck.checkCarSteps
import domain.port.CalibrationMapSlot
import domain.session.CarCheckService
import kotlinx.coroutines.CompletableDeferred
import org.koin.dsl.module
import domain.session.CarFlowHistory
import ecu.api.EcuWorkflowDescriptor.CalibrationStepId
import org.junit.jupiter.api.io.TempDir
import replay.AxisRescalerKfzwSession.tagText
import support.TestCarFixture
import support.runReplayUiTest
import ui.navigation.MxTApp
import ui.navigation.NavigationState
import ui.theme.MxTTheme
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes

@OptIn(ExperimentalTestApi::class)
class DefinitionDrivenStepsReplayTest : ReplayTestBase() {
    @TempDir
    lateinit var root: File
    private val bin = File("example/me7/bin/8D0907551M-0002.bin")
    private val xdf = File("example/me7/xdf/8D0907551M-20190711.xdf")
    private val motronicBin = File("example/motronic/06A906018CG.bin")
    private val motronicXdf = File("example/motronic/06A906018CG.xdf")

    @Test
    fun `Motronic Setup explains why Air Model is absent`() {
        TestCarFixture(File(root, "store")).use { app ->
            app.openCar(EcuPlatform.MOTRONIC, motronicBin, motronicXdf)
            runReplayUiTest(size = Size(1440f, 1100f), testTimeout = 2.minutes) {
                setContent { app.ProvideKoin { MxTTheme { MxTApp() } } }
                onNodeWithTag("rail-sub-Setup").performClick()
                waitUntil(timeoutMillis = 30_000) {
                    app.koin.get<CarFlowHistory>().activeCheck.value?.state?.value?.result is CarCheckResult.Checked
                }
                onNodeWithTag("rail-sub-Air Model").assertDoesNotExist()
                onNodeWithTag("config-map-row-KFTLWS").performScrollTo().assertIsDisplayed()
                val inRow = hasAnyAncestor(hasTestTag("config-map-row-KFTLWS"))
                onNode(inRow and hasText("KFTLWS")).assertIsDisplayed().assertTextFits()
                onNode(inRow and hasText("Not found")).assertIsDisplayed().assertTextFits()
                onNodeWithTag("config-map-select-KFTLWS").assertDoesNotExist()
                onNodeWithText("1 of 6 read and written back").assertIsDisplayed().assertTextFits()
            }
        }
    }

    @Test
    fun `MED9 Setup counts its missing KFWDKMSN map`() {
        TestCarFixture(File(root, "store")).use { app ->
            app.openCar(EcuPlatform.MED9, File("example/med9/MED9_STOCK.bin"), File("example/med9/1K090711S.xdf"))
            runReplayUiTest(size = Size(1440f, 1100f), testTimeout = 2.minutes) {
                setContent { app.ProvideKoin { MxTTheme { MxTApp() } } }
                onNodeWithTag("rail-sub-Setup").performClick()
                waitUntil(timeoutMillis = 30_000) {
                    app.koin.get<CarFlowHistory>().activeCheck.value?.state?.value?.result is CarCheckResult.Checked
                }
                onNodeWithTag("config-map-row-name-KFWDKMSN").assertIsDisplayed()
                onNodeWithTag("config-map-select-KFWDKMSN").assertIsDisplayed()
                // The definition gives 11 writable maps. Six picker slots and all three VE maps are absent.
                assertEquals("11 of 20 read and written back", tagText("config-map-count"))
                onNodeWithText("11 of 20 read and written back").assertIsDisplayed().assertTextFits()
                for (name in listOf("KFURL", "KFPRG", "KFPBRK")) {
                    onNodeWithTag("config-map-row-name-$name").performScrollTo().assertIsDisplayed().assertTextFits()
                    onNodeWithTag("config-map-select-$name").assertDoesNotExist()
                }
                assertSetupCountMatchesRows()
            }
        }
    }

    @Test
    fun `Setup reports the only checked map's refusal and keeps MAF accessible`() {
        val bad = File(root, "non-invertible.xdf").apply {
            val original = motronicXdf.readText()
            val equation = Regex("""(id="z".*?<MATH equation=")[^"]*""", RegexOption.DOT_MATCHES_ALL)
            assertTrue(equation.containsMatchIn(original))
            writeText(equation.replace(original) { it.groupValues[1] + "Math.sqrt(X)" })
        }
        TestCarFixture(File(root, "store")).use { app ->
            app.openCar(EcuPlatform.MOTRONIC, motronicBin, bad)
            runReplayUiTest(size = Size(1440f, 1100f), testTimeout = 2.minutes) {
                setContent { app.ProvideKoin { MxTTheme { MxTApp() } } }
                onNodeWithTag("rail-sub-Setup").performClick()
                waitUntil(timeoutMillis = 30_000) {
                    app.koin.get<CarFlowHistory>().activeCheck.value?.state?.value?.result != null
                }
                onNodeWithText("Refusing to write 'MLHFM'", substring = true).performScrollTo().assertIsDisplayed()
                onNodeWithText("0 of 6 read and written back").assertIsDisplayed().assertTextFits()
                onNodeWithTag("rail-sub-Air Model").assertIsDisplayed()
                onNodeWithTag("rail-sub-Fueling").performClick()
                onNodeWithTag("step-MAF").assertIsDisplayed()
            }
        }
    }

    @Test
    fun `Air Model leaves the rail when its only step fails and MLHFM passes`() {
        val xdf = File(root, "bad-kftlws.xdf").apply {
            writeText(motronicXdf.readText().replace("</XDFFORMAT>", """
                <XDFTABLE>
                  <title>KFTLWS</title>
                  <XDFAXIS id="z">
                    <EMBEDDEDDATA mmedaddress="0x6A37" mmedelementsizebits="16" mmedrowcount="1" mmedcolcount="1"/>
                    <MATH equation="Math.sqrt(X)"><VAR id="X"/></MATH>
                  </XDFAXIS>
                </XDFTABLE>
                </XDFFORMAT>
            """.trimIndent()))
        }
        val setup = CarSetup(maps = mapOf(
            CalibrationMapSlot.WDKUGDN.storageKey to MapAssignment("KFTLWS", null, "-"),
        ))
        TestCarFixture(File(root, "store")).use { app ->
            app.openCar(EcuPlatform.MOTRONIC, motronicBin, xdf, setup = setup)
            runReplayUiTest(size = Size(1440f, 1100f), testTimeout = 2.minutes) {
                setContent { app.ProvideKoin { MxTTheme { MxTApp() } } }
                waitUntil(timeoutMillis = 30_000) {
                    app.koin.get<CarFlowHistory>().activeCheck.value?.state?.value?.failedSteps
                        ?.contains(CalibrationStepId.ALPHA_N) == true
                }
                onNodeWithTag("rail-sub-Air Model").assertDoesNotExist()
                onNodeWithTag("rail-sub-Fueling").performClick()
                onNodeWithTag("step-MAF").assertIsDisplayed()
            }
        }
    }

    @Test
    fun `with none of a step's maps it leaves its tabs and an empty group leaves the rail`() {
        val modified = editedDefinition("thin.xdf") { title ->
            title.startsWith("DSLGRAD") || title.startsWith("DSLOFS") ||
                title.startsWith("NMAX") || title in setOf(
                    "DNMAXH", "VNMX", "ITNMXH", "TNMXH", "TMOTNMX", "CWNMAXMD", "KFTSRL", "FTOMN", "NLLM", "NFSM",
                )
        }
        TestCarFixture(File(root, "store")).use { app ->
            app.openCar(EcuPlatform.ME7, bin.copyTo(File(root, "stock.bin")), modified, profileName = Car.NO_PROFILE)
            runReplayUiTest(size = Size(1440f, 960f), testTimeout = 2.minutes) {
                setContent { app.ProvideKoin { MxTTheme { MxTApp() } } }
                waitUntil(timeoutMillis = 30_000) {
                    val state = app.koin.get<CarFlowHistory>().activeCheck.value?.state?.value
                    state?.result is CarCheckResult.Checked
                }
                onNodeWithTag("rail-sub-Engine Speed").assertDoesNotExist()
                onNodeWithTag("rail-sub-Air Model").performClick()
                onNodeWithTag("step-MAP_SENSOR").assertDoesNotExist()
                onNodeWithTag("step-VE_MODEL").assertExists()
            }
        }
    }

    @Test
    fun `a partial definition keeps Boost Request and the page names its missing map`() {
        val modified = editedDefinition("no-knock-limit.xdf") { it.startsWith("LDRXNZK") }
        TestCarFixture(File(root, "store")).use { app ->
            app.openCar(EcuPlatform.ME7, bin.copyTo(File(root, "stock.bin")), modified, profileName = Car.NO_PROFILE)
            runReplayUiTest(size = Size(1440f, 960f), testTimeout = 2.minutes) {
                setContent { app.ProvideKoin { MxTTheme { MxTApp() } } }
                waitUntil(timeoutMillis = 30_000) {
                    app.koin.get<CarFlowHistory>().activeCheck.value?.state?.value?.result is CarCheckResult.Checked
                }
                onNodeWithTag("rail-sub-Boost").performClick()
                onNodeWithTag("step-BOOST_REQUEST").assertExists().performClick()
                onNodeWithText("LDRXNZK is not in this definition", substring = true).assertExists()
                onNodeWithTag("rail-sub-Fueling").performClick()
                onNodeWithTag("step-MAF").assertExists()
                assertEquals(emptyMap(), app.openCar!!.setup.maps, "Discovering maps for an explicit No profile car does not assign slots")
            }
        }
    }

    @Test
    fun `a car without a BIN opens with the family groups still on the rail`() {
        TestCarFixture(File(root, "store")).use { app ->
            val owner = app.ensureCustomer()
            val car = app.controller.createCarWithoutBin(
                customerId = owner.id, name = "No BIN yet", family = EcuPlatform.ME7, workingBin = null,
                definitions = CarDefinitions(), profileName = Car.NO_PROFILE, partNumber = null,
            )
            app.controller.openCar(car.id)
            val nav = NavigationState()
            runReplayUiTest(size = Size(1440f, 960f), testTimeout = 2.minutes) {
                setContent { app.ProvideKoin { MxTTheme { MxTApp(nav) } } }
                waitUntil(timeoutMillis = 30_000) {
                    app.koin.get<CarFlowHistory>().activeCheck.value?.state?.value?.result is CarCheckResult.Unavailable
                }
                for (item in listOf("Fueling", "Air Model", "Torque & Timing", "Boost", "Engine Speed", "Drivetrain")) {
                    onNodeWithTag("rail-sub-$item").assertExists()
                }
                onNodeWithTag("rail-sub-Setup").performClick()
                onNodeWithText("No readable BIN is loaded.").assertExists()
            }
        }
    }

    @Test
    fun `a manually chosen map brings its step back without a profile`() {
        val custom = editedDefinition("hand-selection.xdf") { it.startsWith("KFVPDKSE") }
        custom.writeText(custom.readText().replace("<title>KFVPDKSD</title>", "<title>Throttle transition hand selection</title>"))
        assertTrue("Throttle transition hand selection" in custom.readText())
        TestCarFixture(File(root, "store")).use { app ->
            app.openCar(EcuPlatform.ME7, bin.copyTo(File(root, "stock.bin")), custom, profileName = Car.NO_PROFILE)
            runReplayUiTest(size = Size(1440f, 960f), testTimeout = 2.minutes) {
                setContent { app.ProvideKoin { MxTTheme { MxTApp() } } }
                waitUntil(timeoutMillis = 30_000) {
                    app.koin.get<CarFlowHistory>().activeCheck.value?.state?.value?.missingSteps
                        ?.contains(CalibrationStepId.THROTTLE_HANDOFF) == true
                }
                onNodeWithTag("rail-sub-Boost").performClick()
                onNodeWithTag("step-THROTTLE_HANDOFF").assertDoesNotExist()
                onNodeWithTag("rail-sub-Setup").performClick()
                val target = app.tables.single { it.first.tableName == "Throttle transition hand selection" }.first
                onNodeWithTag("config-map-select-KFVPDKSD").performScrollTo().performClick()
                onNode(hasSetTextAction() and hasText("Filter")).performTextReplacement(target.tableName)
                onNodeWithTag("map-picker-item-${target.tableName}").performClick()
                onNodeWithTag("map-picker-set").performClick()
                waitUntil(timeoutMillis = 30_000) {
                    app.koin.get<CarFlowHistory>().activeCheck.value?.state?.value?.mapsByStep
                        ?.get(CalibrationStepId.THROTTLE_HANDOFF)?.contains(target) == true
                }
                onNodeWithTag("rail-sub-Boost").performClick()
                onNodeWithTag("step-THROTTLE_HANDOFF").assertExists()
            }
        }
    }

    @Test
    fun `a definition for a different BIN warns once and keeps the family groups`() {
        val truncated = File(root, "truncated.bin").apply { writeBytes(ByteArray(64)) }
        TestCarFixture(File(root, "store")).use { app ->
            app.openCar(EcuPlatform.ME7, truncated, xdf.copyTo(File(root, "551m.xdf")), profileName = Car.NO_PROFILE)
            runReplayUiTest(size = Size(1440f, 960f), testTimeout = 2.minutes) {
                setContent { app.ProvideKoin { MxTTheme { MxTApp() } } }
                waitUntil(timeoutMillis = 30_000) {
                    app.koin.get<CarFlowHistory>().activeCheck.value?.state?.value?.result is CarCheckResult.Unavailable
                }
                for (item in listOf("Fueling", "Air Model", "Torque & Timing", "Boost", "Engine Speed", "Drivetrain")) {
                    onNodeWithTag("rail-sub-$item").assertExists()
                }
                onNodeWithTag("rail-sub-Setup").performClick()
                onNodeWithTag("config-map-check-unavailable").assertExists()
            }
        }
    }

    @Test
    fun `a failed check leaves the open page in place until the tuner leaves it`() {
        val bad = editedDefinition("bad-maf.xdf") { title ->
            listOf("KFKHFM", "KFMLDMX", "MLMAX").any(title::startsWith)
        }
        val mlhfm = Regex("<XDFTABLE\\b[^>]*>\\s*<title>MLHFM</title>.*?</XDFTABLE>", RegexOption.DOT_MATCHES_ALL)
        val zMath = Regex("""(id="z".*?<MATH equation=")[^"]*""", RegexOption.DOT_MATCHES_ALL)
        assertTrue(mlhfm.containsMatchIn(bad.readText()))
        bad.writeText(mlhfm.replace(bad.readText()) { block ->
            zMath.replace(block.value) { it.groupValues[1] + "Math.sqrt(X)" }
        })
        val gate = CompletableDeferred<Unit>()
        val pausedCheck = module {
            scope<CarScopeOwner> {
                scoped {
                    CarCheckService(get(), get(), get(), writeBack = { file, definitions, writer ->
                        gate.await()
                        checkCarSteps(file, definitions, writer)
                    })
                }
            }
        }
        TestCarFixture(File(root, "store"), extraModules = listOf(pausedCheck)).use { app ->
            app.openCar(EcuPlatform.ME7, bin.copyTo(File(root, "stock.bin")), bad, profileName = Car.NO_PROFILE)
            runReplayUiTest(size = Size(1440f, 960f), testTimeout = 2.minutes) {
                setContent { app.ProvideKoin { MxTTheme { MxTApp() } } }
                waitUntil(timeoutMillis = 30_000) {
                    app.koin.get<CarFlowHistory>().activeCheck.value?.state?.value?.mapsByStep
                        ?.get(CalibrationStepId.MAF)?.isNotEmpty() == true
                }
                onNodeWithTag("rail-sub-Fueling").performClick()
                onNodeWithTag("step-MAF").assertExists().performClick()
                onNodeWithTag("maf-tab-0").assertExists()

                gate.complete(Unit)
                waitUntil(timeoutMillis = 30_000) {
                    app.koin.get<CarFlowHistory>().activeCheck.value?.state?.value?.failedSteps
                        ?.contains(CalibrationStepId.MAF) == true
                }
                onNodeWithTag("step-MAF").assertDoesNotExist()
                onNodeWithTag("maf-tab-0").assertExists()
                onNodeWithTag("step-map-check-reason").assertExists()
                onNodeWithText("non-invertible equation", substring = true).assertExists()

                onNodeWithTag("rail-sub-Setup").performClick()
                onNodeWithTag("config-map-check-reason").assertExists()
                onNodeWithTag("rail-sub-Fueling").performClick()
                onNodeWithTag("maf-tab-0").assertDoesNotExist()
                onNodeWithTag("step-INJECTORS").assertExists()
            }
        }
    }

    private fun editedDefinition(name: String, omit: (String) -> Boolean): File {
        assertTrue(xdf.isFile)
        val table = Regex("<(XDFTABLE|XDFCONSTANT)\\b[^>]*>.*?</\\1>", RegexOption.DOT_MATCHES_ALL)
        val title = Regex("<title>(.*?)</title>")
        return File(root, name).apply {
            writeText(table.replace(xdf.readText()) {
                if (omit(title.find(it.value)?.groupValues?.get(1).orEmpty())) "" else it.value
            })
        }
    }
}

@OptIn(ExperimentalTestApi::class)
private fun androidx.compose.ui.test.SemanticsNodeInteraction.assertTextFits() {
    val layouts = mutableListOf<TextLayoutResult>()
    performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
    val layout = layouts.single()
    // Compose reports fractional paragraph metrics inside integer-pixel layout bounds.
    val fits = !layout.multiParagraph.didExceedMaxLines && (0 until layout.lineCount).all { line ->
        !layout.isLineEllipsized(line) &&
            layout.getLineRight(line) <= layout.size.width + 1f &&
            layout.getLineBottom(line) <= layout.size.height + 1f
    }
    assertTrue(fits, "Setup text must fit its row (${layout.size}, paragraph ${layout.multiParagraph.width} × ${layout.multiParagraph.height})")
}

@OptIn(ExperimentalTestApi::class)
internal fun ComposeUiTest.assertSetupCountMatchesRows() {
    val count = tagText("config-map-count")
    val values = assertNotNull(Regex("""(\d+) of (\d+) read and written back""").matchEntire(count),
        "Setup must show a completed write-back count")
    val (written, total) = values.destructured
    val inPlate = hasAnyAncestor(hasTestTag("config-maps-in-definition"))
    val missing = onAllNodes(hasText("Not found") and inPlate, useUnmergedTree = true).fetchSemanticsNodes().size
    val failed = onAllNodes(hasTestTag("config-map-check-failed") and inPlate, useUnmergedTree = true)
        .fetchSemanticsNodes().size
    assertTrue(total.toInt() - written.toInt() == missing + failed, "Setup's count must agree with its missing and failed rows")
}

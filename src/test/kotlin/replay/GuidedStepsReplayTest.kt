package replay

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.toAwtImage
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.ComposeTimeoutException
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.SkikoComposeUiTest
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextReplacement
import data.logs.ImportResult
import data.model.EcuPlatform
import data.project.MapSensorPoints
import data.project.draft.DraftCar
import domain.model.fueltrim.FuelTrimBulkApply
import domain.port.CalibrationMapSlot
import domain.port.CarLogLibraryRepository.ToolLogChoice
import domain.session.CarFlow
import domain.session.CarFlowClosing
import domain.session.CarFlowHistory
import domain.session.FlowStop
import domain.session.StepStatus
import ecu.api.EcuWorkflowDescriptor.CalibrationStepId
import ecu.api.EcuWorkflowDescriptor.CalibrationStepId.ALPHA_N
import ecu.api.EcuWorkflowDescriptor.CalibrationStepId.THROTTLE_HANDOFF
import ecu.api.EcuWorkflowDescriptor.CalibrationStepId.MAF
import ecu.api.EcuWorkflowDescriptor.CalibrationStepId.FUEL_TRIM
import ecu.api.EcuWorkflowDescriptor.CalibrationStepId.INJECTORS
import ecu.api.EcuWorkflowDescriptor.CalibrationStepId.MAP_SENSOR
import ecu.api.EcuWorkflowDescriptor.CalibrationStepId.PFI_SHARE
import ecu.api.EcuWorkflowDescriptor.CalibrationStepId.RANGE
import ecu.api.EcuWorkflowDescriptor.CalibrationStepId.TORQUE_TIMING
import ecu.registry.EcuModules
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Tag
import replay.ComposeInteractions.editCell
import replay.FuelingBandTestHelpers.writeButtonMatcher
import support.PrivateTestData
import support.RealWiringTestBase
import support.RequiresPrivateTestData
import support.runReplayUiTest
import ui.components.LocalFileChooser
import ui.navigation.CarSection
import ui.navigation.MxTApp
import ui.navigation.NavigationState
import ui.navigation.groupOf
import ui.navigation.label
import ui.screens.logs.LogTool
import ui.screens.logs.resolveToolLogs
import ui.theme.MxTTheme
import java.io.File
import javax.imageio.ImageIO
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes

@OptIn(ExperimentalTestApi::class)
class GuidedStepsReplayTest {
    @Nested
    @Tag("replay")
    inner class Me7 : GuidedCar(EcuPlatform.ME7, ME7_XDF, ME7_BIN, ME7_PROFILE, "KRKTE") {
        @Test
        fun `follow injector, MAF and MAP Sensor dots through Finish and Import`() {
            fixture.settings.updateHardware {
                it.copy(injectorCcMin = 550.0, mapSensor = MapSensorPoints(0.40, 200.0, 4.65, 3000.0))
            }
            val (definition, _) = requireNotNull(selectedMap(CalibrationMapSlot.KRKTE))
            val (maf, curve) = requireNotNull(selectedMap(CalibrationMapSlot.MLHFM))
            val stock = stockBinCopy.readBytes()
            val closed = addLog(File(ClosedOpenLoopW8.ME7_LOG))
            selectTools(mapOf(LogTool.MAF to setOf(closed)))
            val log = File("example/me7/logs/me7/me7logger.csv")
            guided(dark = true, logToImport = log) {
                val band = "krkte-write-band"
                follow(INJECTORS, "KRKTE")
                capture("me7-ready-dark")
                write(band, hasText("Yes") and hasClickAction()) {
                    val address = definition.zAxis.address
                    assertEquals(556, u16(it, address))
                }
                dot("fueling-tab-krkte", written)
                follow(MAF, "MLHFM")
                write("maf-write-band") { bytes ->
                    val start = maf.zAxis.address
                    val end = start + curve.zAxis.sumOf { it.size } * (maf.zAxis.sizeBits / 8)
                    assertTrue((start until end).any { stock[it] != bytes[it] }, "MAF must change the MLHFM bytes")
                }
                dot("step-MAF", written)
                writeManualTorqueTarget()
                follow(MAP_SENSOR)
                write("map-sensor-write-band", hasTestTag("write-confirm-yes")) { bytes ->
                    val slope = 2800.0 / 4.25
                    assertEquals(slope, u16(bytes, 0x13DEC) * 0.015625, 0.016)
                    assertEquals(200.0 - 0.40 * slope, u16(bytes, 0x13DEE).toShort() * 0.039063, 0.040)
                }
                dot("step-MAP_SENSOR", written)
                onNodeWithTag("rail-sub-Fueling").performClick()
                onNodeWithTag("step-INJECTORS").performClick()
                finishInjectorAndImport("Guided fueling", log)
                assertContentEquals(stock, fixture.store.revisionBin(carId, 0).readBytes())
                capture("me7-card-dark")
            }
        }

        @Test
        fun `Throttle Handoff offers Finish when both calculated maps are stored`() {
            fixture.settings.updateHardware { it.copy(injectorCcMin = 550.0) }
            val logs = ThrottleW10.ME7_LOGS.map { addLog(File(it)) }.toSet()
            selectTools(mapOf(LogTool.KFVPDKSD to logs))
            val log = File("example/me7/logs/me7/log_typical_20201016_211141.csv")
            guided(dark = true, logToImport = log) {
                writeInjector()
                follow(THROTTLE_HANDOFF)
                val band = "kfvpdksd-write-band"
                val stock = stockBinCopy.readBytes()
                val bytes = write(band, hasTestTag("write-confirm-yes")) { writtenBin ->
                    val tableAddresses = mapOf("KFVPDKSD" to ThrottleW10.KFVPDKSD_Z, "KFVPDKSE" to ThrottleW10.KFVPDKSE_Z)
                    for ((name, address) in tableAddresses) {
                        val end = address + 12 * 12 * Short.SIZE_BYTES
                        assertTrue((address until end).any { stock[it] != writtenBin[it] }, "$name words must change")
                    }
                }
                dot("step-THROTTLE_HANDOFF", written)
                val scanned = awaitScan()
                assertEquals(CarFlowClosing.Finish(1), scanned.closing, scanned.stops.toString())
                onNode(writeButtonMatcher(band)).assertDoesNotExist()
                finishAndImport(band, "Throttle handoff", log, "repair-throttle-dark")
                assertContentEquals(bytes, fixture.store.revisionBin(carId, 1).readBytes())
            }
        }

        @Test
        fun `invalid KRKTE text refuses Write and cannot hide behind Finish`() {
            fixture.settings.updateHardware { it.copy(injectorCcMin = 550.0) }
            selectTools(emptyMap())
            val log = File(ThrottleW10.ME7_LOGS.last())
            guided(dark = false, logToImport = log) {
                writeInjector()
                val band = "krkte-write-band"
                assertEquals(CarFlowClosing.Finish(1), awaitScan().closing)
                val finish = hasAnyAncestor(hasTestTag(band)) and hasText("Finish Rev. 1")
                onNode(writeButtonMatcher(band)).assertIsDisplayed().assertIsEnabled()
                onNode(finish).assertDoesNotExist()
                onNode(hasTestTag("draft-finish") and hasText("Finish Rev. 1") and isEnabled()).assertIsDisplayed()
                val before = tempBinFile.readBytes()
                val commits = fixture.binWriter.commitCount.value
                var prior = "550.0"
                for (invalid in listOf("0", "-550", "abc", "")) {
                    InjectionW7.run { fieldHolding(prior) }.performTextReplacement(invalid)
                    waitForIdle()
                    onNode(writeButtonMatcher(band)).assertIsNotEnabled()
                    onNode(hasAnyAncestor(hasTestTag(band)) and
                        hasText("Enter positive values for the injector calculation.")).assertExists()
                    onNode(finish).assertDoesNotExist()
                    assertEquals(commits, fixture.binWriter.commitCount.value)
                    assertContentEquals(before, tempBinFile.readBytes())
                    prior = invalid
                }
                capture("repair-krkte-refused-light")
                InjectionW7.run { fieldHolding(prior) }.performTextReplacement("550.0")
                finishInjectorAndImport("Injector", log, "repair-krkte-light")
            }
        }

        @Test
        fun `read-only Alpha-N pills offer Finish without a Write button`() {
            fixture.settings.updateHardware { it.copy(injectorCcMin = 550.0) }
            selectTools(emptyMap())
            val log = File(ThrottleW10.ME7_LOGS.last())
            guided(dark = true, logToImport = log) {
                writeInjector()
                assertEquals(CarFlowClosing.Finish(1), awaitScan().closing)
                val group = requireNotNull(EcuModules.forPlatform(EcuPlatform.ME7).workflow.groupOf(ALPHA_N))
                onNodeWithTag("rail-sub-${group.label}").performClick()
                onNodeWithTag("step-$ALPHA_N").performClick()
                val band = "alphan-write-band"
                for (pill in listOf("kfmsnwdk", "kfwdkmsn")) {
                    onNodeWithTag("alphan-view-$pill").performClick()
                    onNode(writeButtonMatcher(band)).assertDoesNotExist()
                    onNode(hasAnyAncestor(hasTestTag(band)) and hasText("Finish Rev. 1") and isEnabled()).assertIsDisplayed()
                }
                finishAndImport(band, "Injector", log, "repair-alpha-n-dark") {
                    val history = fixture.koin.get<CarFlowHistory>()
                    waitUntil(timeoutMillis = DEFAULT_TIMEOUT_MS) {
                        history.scans.value[carId]?.closing == CarFlowClosing.ImportLogs(1)
                    }
                    // Opening the finished BIN selects the default, writable Alpha-N pill.
                    onNodeWithTag("alphan-view-kfwdkmsn").performClick()
                    onNode(writeButtonMatcher(band)).assertDoesNotExist()
                }
            }
        }

        private fun SkikoComposeUiTest.finishInjectorAndImport(
            name: String,
            log: File,
            capturePrefix: String = "me7",
        ) {
            val importBand = "alphan-write-band"
            finishAndImport(importBand, name, log, capturePrefix, finishScope = hasTestTag("draft-finish")) {
                val group = requireNotNull(EcuModules.forPlatform(EcuPlatform.ME7).workflow.groupOf(ALPHA_N))
                onNodeWithTag("rail-sub-${group.label}").performClick()
                onNodeWithTag("step-$ALPHA_N").performClick()
                onNodeWithTag("alphan-view-kfwdkmsn").performClick()
                onNode(writeButtonMatcher(importBand)).assertDoesNotExist()
            }
        }

        private fun SkikoComposeUiTest.writeInjector() {
            val (definition, _) = requireNotNull(selectedMap(CalibrationMapSlot.KRKTE))
            follow(INJECTORS, "KRKTE")
            write("krkte-write-band", hasText("Yes") and hasClickAction()) {
                assertEquals(556, u16(it, definition.zAxis.address))
            }
        }

        private fun SkikoComposeUiTest.writeManualTorqueTarget() {
            // The configured sensor already has a torque proposal, even before its transfer line is written.
            val group = requireNotNull(EcuModules.forPlatform(EcuPlatform.ME7).workflow.groupOf(TORQUE_TIMING))
            val rail = "rail-sub-${group.label}"
            val step = "step-$TORQUE_TIMING"
            follow(TORQUE_TIMING, "KFMIOP")
            onNodeWithTag("kfmiop-target-boost-pressure").performTextReplacement("2500")
            editCell("kfmiop-output-y_cell_0_15", "7000")
            write("torque-timing-write-band", hasTestTag("write-confirm-yes")) { bytes ->
                assertEquals(28000, u16(bytes, Me7SessionW5.IOP.y.at + 30), "KFMIOP's last RPM point")
            }
            dot(step, written)
            dot(rail, written)
        }

        private fun u16(bytes: ByteArray, address: Int): Int =
            (bytes[address].toInt() and 255) + ((bytes[address + 1].toInt() and 255) shl 8)
    }

    @Nested
    @Tag("replay")
    @RequiresPrivateTestData
    inner class Med17 : GuidedCar(EcuPlatform.MED17, MED17_XDF, MED17_BIN, MED17_PROFILE, KFMIOP_TITLE) {
        @Test
        fun `follow Fuel Trim again for a newer log then finish and import`() {
            fixture.settings.saveFuelTrimSettings(fixture.settings.loadFuelTrimSettings().copy(targetMapSwitch = 0))
            val first = PrivateTestData.file(FuelTrimW3.WARM_LOG)
            val second = PrivateTestData.file(FuelTrimW3.REGRESSION_LOG)
            val finalLog = PrivateTestData.file(FuelTrimW3.COLD_LOG)
            val firstId = addLog(first)
            selectTools(mapOf(LogTool.FUEL_TRIM to setOf(firstId), LogTool.RANGE to setOf(firstId)))
            guided(dark = false, logToImport = finalLog) {
                val band = "fuel-trim-write-band"
                val firstRange = writeRangeIfReady()
                follow(FUEL_TRIM)
                capture("med17-ready-light")
                val firstBin = write(band) { assertFuelTrimBytesChanged(it) }
                dot("step-FUEL_TRIM", written)
                assertTrue(!hasEnabledWrite(band))
                assertContentEquals(firstBin, tempBinFile.readBytes())

                val latestId = addLog(second)
                selectTools(mapOf(LogTool.FUEL_TRIM to setOf(latestId), LogTool.RANGE to setOf(firstId, latestId)))
                val secondRange = writeRangeIfReady()
                follow(FUEL_TRIM)
                val secondBin = write(band) { assertFuelTrimBytesChanged(it) }
                assertTrue(!firstBin.contentEquals(secondBin))
                dot("step-FUEL_TRIM", written)
                val completed = completeReadyStops()
                assertTrue(firstRange || secondRange || RANGE in completed, "The drive must lead to a Range write")
                onNodeWithTag("rail-sub-Fueling").performClick()
                onNodeWithTag("step-FUEL_TRIM").performClick()
                finishAndImport(band, "Guided Fuel Trim", finalLog)
                capture("med17-card-light")
            }
        }

        private fun SkikoComposeUiTest.writeRangeIfReady(): Boolean {
            if (awaitScan().status(RANGE) != StepStatus.READY) return false
            follow(RANGE)
            write("range-write-band", hasTestTag("write-confirm-yes")) {
                assertContentEquals(stockBinCopy.readBytes(), fixture.store.revisionBin(carId, 0).readBytes())
            }
            dot("step-RANGE", written)
            return true
        }

        private fun assertFuelTrimBytesChanged(bytes: ByteArray) {
            val stock = stockBinCopy.readBytes()
            assertTrue(FuelTrimBulkApply.enumerateRkwTables(fixture.tables).any { table ->
                val axis = table.tableDefinition.zAxis
                val size = table.map.zAxis.sumOf { it.size } * (axis.sizeBits / 8)
                (axis.address until (axis.address + size).coerceAtMost(bytes.size)).any { stock[it] != bytes[it] }
            }, "Fuel Trim must change a switched fuel table")
            assertContentEquals(stock, fixture.store.revisionBin(carId, 0).readBytes())
        }

        private fun SkikoComposeUiTest.completeReadyStops(): Set<CalibrationStepId> {
            val completed = mutableSetOf<CalibrationStepId>()
            val bands = mapOf(
                FlowStop(INJECTORS, "Port Injector") to "med17-port-write-band",
                FlowStop(INJECTORS, "Direct Injector") to "med17-direct-write-band",
                FlowStop(INJECTORS, "Dead Time") to "med17-tvub-write-band",
                FlowStop(PFI_SHARE) to "med17-pfi-share-write-band",
                FlowStop(FUEL_TRIM) to "fuel-trim-write-band",
                FlowStop(RANGE) to "range-write-band",
            )
            repeat(8) {
                val stop = awaitScan().stops.entries.firstOrNull { it.value == StepStatus.READY }?.key ?: return completed
                follow(stop.step, stop.view)
                val band = checkNotNull(bands[stop]) { "No write interaction for $stop" }
                val confirm = hasTestTag("write-confirm-yes").takeIf { stop.step == RANGE }
                write(band, confirm) { bytes ->
                    if (stop.step == FUEL_TRIM) assertFuelTrimBytesChanged(bytes)
                    assertContentEquals(stockBinCopy.readBytes(), fixture.store.revisionBin(carId, 0).readBytes())
                }
                completed += stop.step
            }
            error("The selected stops must settle after writing: ${awaitScan().stops.filterValues { it == StepStatus.READY }.keys}")
        }
    }

    abstract class GuidedCar(
        private val family: EcuPlatform,
        xdf: String,
        bin: String,
        profile: String,
        probe: String,
    ) : RealWiringTestBase(family, xdf, bin, profile, probe) {
        protected val carId get() = requireNotNull(fixture.openCar).id
        protected val written = SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "Written")
        private val ready = SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "Ready to write")

        protected fun addLog(log: File): String = assertIs<ImportResult.Imported>(
            fixture.logLibrary.import(requireNotNull(fixture.openCar), 0, listOf(log)).single(),
        ).log.id

        protected fun selectTools(picks: Map<LogTool, Set<String>>) {
            val car = requireNotNull(fixture.openCar)
            val tools = LogTool.entries.filter { it.appliesTo(car.family) }.groupBy { it.choiceKey }
            for ((key, views) in tools) {
                val tool = views.firstOrNull { it in picks } ?: views.first()
                val selection = resolveToolLogs(car, tool, fixture.logLibrary)
                // The MAF page holds a second selection, open loop's, beside its own.
                (listOf(key) + tool.mirrorKeys).forEach {
                    fixture.logLibrary.setChoice(car.id, it, ToolLogChoice(selection.choiceRevision, picks[tool].orEmpty()))
                }
            }
        }

        protected fun guided(dark: Boolean, logToImport: File, flow: SkikoComposeUiTest.() -> Unit) {
            val chooser = FakeFileChooser().apply { queueOpenMultiple(listOf(logToImport)) }
            val nav = NavigationState().apply { navigateToCar(CarSection.Revisions) }
            runReplayUiTest(size = Size(1100f, 950f), testTimeout = 10.minutes, paint = true) {
                setFixtureContent {
                    CompositionLocalProvider(LocalFileChooser provides chooser) { MxTTheme(darkTheme = dark) { MxTApp(nav) } }
                }
                flow()
                assertEquals(listOf("Import logs into Rev. 1"), chooser.openTitles)
            }
        }

        protected fun SkikoComposeUiTest.follow(step: CalibrationStepId, view: String? = null) {
            val rail = "rail-sub-${requireNotNull(EcuModules.forPlatform(family).workflow.groupOf(step)).label}"
            dot(rail, ready)
            onNodeWithTag(rail).performClick()
            dot("step-$step", ready)
            onNodeWithTag("step-$step").performClick()
            if (view != null) {
                val pill = hasText(view) and ready and hasClickAction()
                await(pill)
                onNode(pill).performClick()
            }
        }

        protected fun SkikoComposeUiTest.dot(tag: String, state: SemanticsMatcher) {
            await(hasTestTag(tag) and state)
            onNodeWithTag(tag).assert(state)
        }

        protected fun SkikoComposeUiTest.hasEnabledWrite(band: String): Boolean =
            onAllNodes(writeButtonMatcher(band) and isEnabled()).fetchSemanticsNodes().isNotEmpty()

        protected fun SkikoComposeUiTest.write(
            band: String,
            confirm: SemanticsMatcher? = null,
            verify: (ByteArray) -> Unit,
        ): ByteArray {
            val before = tempBinFile.readBytes()
            val count = fixture.binWriter.commitCount.value
            val history = fixture.koin.get<CarFlowHistory>()
            val prior = history.scans.value[carId]
            val action = writeButtonMatcher(band) and isEnabled()
            await(action)
            onNode(action).performClick()
            if (confirm != null) {
                await(confirm and isEnabled())
                onNode(confirm).performClick()
            }
            waitUntil(timeoutMillis = DEFAULT_TIMEOUT_MS) { fixture.binWriter.commitCount.value == count + 1 }
            val after = tempBinFile.readBytes()
            assertTrue(!before.contentEquals(after), "The $band write must change the draft BIN")
            verify(after)
            waitUntil(timeoutMillis = DEFAULT_TIMEOUT_MS) {
                val scan = history.scans.value[carId]
                scan != null && scan !== prior && scan.settled
            }
            return after
        }

        protected fun SkikoComposeUiTest.awaitScan(): CarFlow {
            val history = fixture.koin.get<CarFlowHistory>()
            waitUntil(timeoutMillis = DEFAULT_TIMEOUT_MS) { history.scans.value[carId]?.settled == true }
            return history.scans.value.getValue(carId)
        }

        protected fun SkikoComposeUiTest.finishAndImport(
            band: String,
            name: String,
            log: File,
            capturePrefix: String = family.name.lowercase(),
            finishScope: SemanticsMatcher = hasAnyAncestor(hasTestTag(band)),
            afterFinish: SkikoComposeUiTest.() -> Unit = {},
        ) {
            val id = carId
            val draftCar = DraftCar(id, fixture.store.carDir(id))
            val before = tempBinFile.readBytes()
            val finish = finishScope and hasText("Finish Rev. 1") and isEnabled()
            awaitClosing(finish, "Finish")
            onNode(finish).assertIsDisplayed()
            capture("$capturePrefix-finish")
            onNode(finish).performClick()
            onNodeWithTag("draft-finish-name").performTextReplacement(name)
            await(hasTestTag("draft-finish-confirm") and isEnabled())
            onNodeWithTag("draft-finish-confirm").performClick()
            waitUntil(timeoutMillis = DEFAULT_TIMEOUT_MS) {
                fixture.openCar?.latestRevision?.number == 1 && fixture.drafts.draftOf(draftCar) == null
            }
            // Leave the completed steps' logs unchecked so this scenario can proceed to Import. Rev. 0 has been the one
            // on the car since its first log, so its logs still offer to Rev. 1. A tick belongs to the open revision.
            waitUntil(timeoutMillis = DEFAULT_TIMEOUT_MS) {
                fixture.logLibrary.defaultRevision(requireNotNull(fixture.openCar))?.number == 1
            }
            selectTools(emptyMap())
            afterFinish()
            val import = hasAnyAncestor(hasTestTag(band)) and hasText("Import logs into Rev. 1…") and isEnabled()
            awaitClosing(import, "Import")
            onNode(import).assertIsDisplayed()
            assertEquals(null, fixture.drafts.draftOf(draftCar))
            assertContentEquals(before, fixture.store.revisionBin(id, 1).readBytes())
            capture("$capturePrefix-import")
            onNode(import).performClick()
            waitUntil(timeoutMillis = DEFAULT_TIMEOUT_MS) {
                val car = requireNotNull(fixture.openCar)
                fixture.logLibrary.listCarCached(car).byRevision[1].orEmpty().any { it.originalName == log.name }
            }
            // The first log of the finished BIN puts it on the car, with no button pressed.
            waitUntil(timeoutMillis = DEFAULT_TIMEOUT_MS) {
                fixture.store.cars.value.single { it.id == id }.revisions.filter { it.onTheCar }.map { it.number } ==
                    listOf(1)
            }
            val history = fixture.koin.get<CarFlowHistory>()
            waitUntil(timeoutMillis = DEFAULT_TIMEOUT_MS) {
                history.scans.value[id]?.let { flow ->
                    flow.settled && flow.closing == null && flow.stops.values.none { it == StepStatus.READY }
                } == true
            }
            onNodeWithTag("rail-all-cars").performClick()
            await(hasTestTag("car-card-next-$id") and hasText("Up to date"), unmerged = true)
            assertContentEquals(before, fixture.store.revisionBin(id, 1).readBytes())
        }

        protected fun SkikoComposeUiTest.capture(name: String) {
            val path = File("build/reports/guided-flow/$name.png").apply { parentFile.mkdirs() }
            ImageIO.write(onRoot().captureToImage().toAwtImage(), "png", path)
        }

        private fun SkikoComposeUiTest.await(matcher: SemanticsMatcher, unmerged: Boolean = false) {
            waitUntil(timeoutMillis = DEFAULT_TIMEOUT_MS) {
                onAllNodes(matcher, useUnmergedTree = unmerged).fetchSemanticsNodes().isNotEmpty()
            }
        }

        private fun SkikoComposeUiTest.awaitClosing(matcher: SemanticsMatcher, label: String) {
            try {
                waitUntil(timeoutMillis = 20_000) { onAllNodes(matcher).fetchSemanticsNodes().isNotEmpty() }
            } catch (timeout: ComposeTimeoutException) {
                capture("${family.name.lowercase()}-${label.lowercase()}-blocked")
                val flow = fixture.koin.get<CarFlowHistory>().scans.value[carId]
                throw AssertionError(
                    "$label did not appear. Closing=${flow?.closing}, card=${flow?.card}, " +
                        "ready=${flow?.stops?.filterValues { it == StepStatus.READY }?.keys}", timeout,
                )
            }
        }
    }
}

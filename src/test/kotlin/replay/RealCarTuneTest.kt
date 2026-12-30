package replay

import replay.AxisRescalerKfzwSession.tagText
import replay.ClosedOpenLoopW8.hasMafCorrection
import domain.model.optimizer.OptimizerCalculator
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.SkikoComposeUiTest
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import ecu.api.EcuWorkflowDescriptor.CalibrationStepId
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.isRoot
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performMouseInput
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextReplacement
import domain.math.map.Map3d
import domain.port.CalibrationMapSlot
import org.junit.jupiter.api.Tag
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ArgumentsSource
import replay.ComposeInteractions.bandWriteButton
import replay.ComposeInteractions.clickBandWrite
import replay.ComposeInteractions.editCell
import replay.ComposeInteractions.setMe7MapRange
import domain.model.me7.Me7ProtectionMaps
import domain.model.me7.Me7ProtectionMaps.Me7MapSpec
import replay.FuelingBandTestHelpers.bandHasText
import replay.FuelingBandTestHelpers.clickFuelingBandWrite
import replay.FuelingBandTestHelpers.isBandWriteEnabled
import replay.FuelingBandTestHelpers.fgat0Shown
import replay.FuelingBandTestHelpers.krkteBinNumber
import replay.FuelingBandTestHelpers.krkteHasWritten
import replay.FuelingBandTestHelpers.krkteResultString
import replay.LdrpidW4Interactions.awaitCleared
import replay.OptimizerW9Interactions.exportSelected
import replay.OptimizerW9Interactions.offeredExports
import replay.OptimizerW9Interactions.uncheckExport
import replay.RevisionLogsInteractions.importOnTool
import replay.RevisionLogsInteractions.toolLogsLabel
import replay.TunerSession404e.allTexts
import replay.TunerSession404e.analyzedPressures
import replay.TunerSession404e.listedSharers
import replay.TunerSession404e.textUnder
import ui.components.ChartSeriesKey
import java.io.File
import java.util.Locale
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.sign
import kotlin.math.sqrt
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * One complete tune of one real car, through the screens a tuner uses: choose the BIN and its definition, read
 * the stock values off the screen, change injectors, fuel, boost, load and ignition, run Signal Chain on real
 * logs, write each result, simulate the tune against stock, finish and export it, and open it again after a restart.
 *
 * Runs for every car of [RealCars] in both directions, more and less. What the screen showed is compared with
 * the BIN's bytes through [RawXdf], which shares no code with MxT's parser and writer; see [TuneProof].
 */
@OptIn(ExperimentalTestApi::class)
@Tag("real-tune")
abstract class RealCarTuneTest : ProjectReplayTest() {

    private companion object {
        val WINDOW = Size(1800f, 2200f)
        const val LOGS_MS = 30_000L
        const val DIALOG_MS = 15_000L


        /** Real pulls for each ECU family, as a tuner would log them. */
        fun logsOf(platform: String): List<File> = when (platform) {
            "ME7" -> listOf("log_typical_20180722_131032.csv", "log_typical_20200922_105012.csv").map { ReplayFixtures.file("example/me7/logs/me7/$it") }
            "MED17" -> listOf("2024-05-19_00.38.06_log.csv", "2024-10-25_17.50.39_log.csv", "2025-01-21_16.24.32_log(1).csv").map(ReplayFixtures::med17Log)
            "MED9" -> ReplayFixtures.file("example/med9/logs").listFiles()!!.filter { it.extension == "csv" }.sorted()
            "Motronic" -> listOf(File(ClosedOpenLoopW8.ME7_LOG))
            else -> emptyList()
        }

        /**
         * Copies of [logs] in which the learned fuel correction (fra_w) is scaled so that the total correction
         * fr_w x fra_w averages [asked]: the same recorded engine, needing more or less fuel than its BIN gives it.
         */
        fun asking(logs: List<File>, asked: Double): List<File> {
            val dir = java.nio.file.Files.createTempDirectory("mxt-tune-logs").toFile().also { it.deleteOnExit() }
            return logs.map { log ->
                val lines = log.readLines(Charsets.ISO_8859_1)
                fun column(cells: List<String>, signal: String) = cells.indexOfFirst { it.trim() == signal || "($signal)" in it }
                val header = lines.indexOfFirst { column(it.split(','), "fra_w") >= 0 }
                if (header < 0) return@map log.copyTo(File(dir, log.name)).also { it.deleteOnExit() }
                val names = lines[header].split(',')
                val learned = column(names, "fra_w"); val short = column(names, "fr_w").takeIf { it >= 0 } ?: column(names, "frm_w")
                fun value(line: String, i: Int) = line.split(',').getOrNull(i)?.trim()?.toDoubleOrNull()
                val total = lines.drop(header + 1).mapNotNull { l -> value(l, learned)?.let { it * ((if (short >= 0) value(l, short) else null) ?: 1.0) } }.filter { it in 0.5..1.6 }
                val factor = asked / total.average()
                val out = lines.mapIndexed { i, l ->
                    val v = if (i <= header) null else value(l, learned)
                    if (v == null) l else l.split(',').toMutableList().also { it[learned] = "%.5f".format(Locale.ROOT, v * factor) }.joinToString(",")
                }
                File(dir, log.name).also { it.writeText(out.joinToString("\n"), Charsets.ISO_8859_1); it.deleteOnExit() }
            }
        }
    }

    @ParameterizedTest(name = "{0}")
    @ArgumentsSource(RealCars.DealtSessions::class)
    fun tune(session: RealCars.Session) {
        val drive = Drive(session.pair, session.tune)
        val private = PublicLog.public && drive.med17
        try { if (private) PublicLog.only(listOf("STEP ", "TUNED ")) { drive.run() } else drive.run() } catch (e: Throwable) { throw if (private) drive.public(e) else e }
    }

    private inner class Drive(val pair: BinPair, val tune: Tune) {
        val xdf = RealCars.referenceXdf(pair)
        val proof = TuneProof(pair, tune, xdf)
        val chooser = FakeFileChooser()
        val med17 get() = pair.platform == "MED17"
        val stock: ByteArray = pair.bin.readBytes()

        /** The recorded logs, as the engine this tune is for logs them: its learned correction asks for 15 % more fuel, or 13 % less. */
        val asked = if (tune == Tune.MORE) 1.15 else 0.87
        val logs: List<File> by lazy { asking(logsOf(pair.platform), asked) }
        val oracle by lazy { LogOracle(proof, logs, pressureUnit()) }

        /** A 5120 BIN counts pressure in halves, on KFLDIMX's own axis too unless the definition shows it doubled again. The logs are from a stock sensor. */
        private fun pressureUnit(): Double {
            val axis = projectFixture!!.findMap(CalibrationMapSlot.KFLDIMX)?.let { table(CalibrationMapSlot.KFLDIMX).otherAxis(stock) }
            return if (halved && axis != null && axis.oneCount(stock) < 0.05) 0.5 else 1.0
        }

        /** A BIN whose pressures are halved so that a sensor beyond 2560 hPa fits. */
        private val halved = "5120" in pair.toString()

        lateinit var draft: File
        private var imported = false
        private var request: List<Pair<Double, Double>> = emptyList()

        /** Boost over the pull (mbar) with the tune as it was before Boost Control was fitted to the logs. */
        private var unfitted: List<Pair<Double, Double>>? = null
        private val failures = mutableListOf<AssertionError>()
        lateinit var carId: String
        fun bin(): ByteArray = draft.readBytes()
        val name get() = "$pair ${tune.word}"

        fun run() {
            val dir = tempDir("mxt-tune")
            val userBin = pair.bin.copyTo(File(dir, pair.bin.name))
            val definition = pair.xdf.copyTo(File(dir, pair.xdf.name))
            val storeRoot = tempDir("mxt-tune-store")
            val store = firstStart(storeRoot)
            val exported = File(tempDir("mxt-tune-out"), "tuned.bin")
            lateinit var finished: ByteArray

            OptimizerW9Interactions.withDefaultParameters {
                app(chooser, window = WINDOW) {
                    addCustomer("Real Car")
                    carId = try { openCar(userBin, definition) } catch (e: Throwable) { throw AssertionError("$name: the car could not be made.${onScreen()}", e) }
                    assertContentEquals(stock, store.revisionBin(carId, 0).readBytes(), "$name: R0 is the chosen BIN")
                    openSection("Setup")
                    waitUntil(timeoutMillis = WAIT_MS) { projectFixture!!.tables.isNotEmpty() }
                    pickMaps()
                    val fixture = projectFixture!!
                    if (halved && fixture.calibration.state.value.platformPair.binary == domain.model.platform.CalibrationPlatform.CANNOT_TELL) {
                        // A timing-only definition has no pressure-map evidence. Exercise legacy revision fallback.
                        store.setHack5120(carId, true)
                    }
                    assertEquals(halved, fixture.settings.hack5120.value, "$name: resolved BIN pressure scale")
                    openStep(CalibrationStepId.INJECTORS)
                    waitForTag("draft-bar")
                    click("draft-create")
                    waitForTag("draft-banner")
                    draft = File(store.carDir(carId), "draft/R1.bin")
                    waitUntil(timeoutMillis = WAIT_MS) { projectFixture!!.calibration.state.value.mapSource?.canonicalFile == draft.canonicalFile && projectFixture!!.tables.isNotEmpty() }
                    waitForIdle()

                    step("injectors") { injectors() }
                    step("injector dead times") { deadTimes() }
                    step("shortest injection") { shortestInjection() }
                    step("port and direct injectors") { dualInjection() }
                    step("fuel trims") { fuelTrims() }
                    step("unthrottled angle") { throttleAngle() }
                    step("air mass meter") { airMassMeter() }
                    step("fuel supply correction") { fuelSupply() }
                    step("throttle pressure ratio") { throttleRatio() }
                    step("boost ceiling") { boostTorque() }
                    step("load request") { loadRequest() }
                    step("the monitor follows the torque model") { torqueMonitor() }
                    step("requested load limit") { requestLimit(Me7MapSpec.LDRXN, "plsol-ldrxn", 1 + tune.by(0.15), tune.sign) }
                    step("pressure ratio limit") { requestLimit(Me7MapSpec.KFLDHBN, "plsol-ceiling", 1 + tune.by(0.10), tune.sign) }
                    step("load limit under knock") { requestLimit(Me7MapSpec.LDRXNZK, "plsol-ldrxnzk", 1 + tune.by(0.15), tune.sign) }
                    step("overboost limit") { limit("KFDLULS", "protection", "me7-prot", 1 + tune.by(0.10), tune.sign) }
                    step("load and boost in cold air") { coldAir() }
                    step("full-load fuel") { lambdaTarget() }
                    step("protection fuel") { limit("KFLBTS", "fueling", "me7-fuelmap", 1 - tune.by(0.05), -tune.sign) }
                    step("protection temperature") { limit("TABGBTS", "fueling", "me7-fuelmap", 1 + tune.by(0.05), tune.sign) }
                    step("boost sensor") { boostSensor() }
                    step("map-switch ignition") { switchIgnition() }
                    if (pair.platform != "MED17") step("optimal ignition") { ignition(CalibrationMapSlot.KFZWOP) }
                    step("the monitor follows optimal timing") { timingMonitor() }
                    step("ignition") { ignition(CalibrationMapSlot.KFZW) }
                    step("Simulate the tune") { simulate() }
                    step("boost control") { boostControl() }
                    step("boost control gains") { boostGains() }
                    step("Signal Chain") { optimize() }
                    val fitted = "KFLDRL" in proof.maps // MED9's logs hold too little boost data for LDRPID
                    step("Simulate the result") { simulate(calibrated = fitted) }
                    step("open loop") { if (openLoop()) simulate(calibrated = fitted, mixtureMoved = true) }
                    step("feed-forward boost control") { feedForward() }
                    step("MED17 pressure sensors") { med17PressureSensors() }

                    failures.firstOrNull()?.let { first -> failures.drop(1).forEach(first::addSuppressed); throw first }
                    finished = bin()
                    click("draft-finish")
                    waitForTag("draft-finish-name")
                    typeInto("draft-finish-name", "${tune.word} of everything")
                    click("draft-finish-confirm")
                    waitForTag("draft-bar")
                    openSection("Revisions")
                    waitForTag("revision-export-1")
                    chooser.queueSave(exported)
                    click("revision-export-1")
                    waitUntil(timeoutMillis = WAIT_MS) { exists("export-status") }
                    assertTrue(text("export-status").contains("Exported Rev. 1"), "$name: ${text("export-status")}")
                }
            }

            assertContentEquals(finished, exported.readBytes(), "$name: the exported BIN is the tune that was simulated")
            assertContentEquals(stock, store.revisionBin(carId, 0).readBytes(), "$name: R0 is untouched")
            assertContentEquals(stock, userBin.readBytes(), "$name: the user's own BIN is untouched")
            proof.assertOnlyWrittenMapsDiffer(stock, finished)
            proof.assertDid(*RealCars.required(pair, tune).toTypedArray())
            proof.save()
            reopen(storeRoot, finished)
        }

        /**
         * [e] as a log anyone can read may show it. CI logs and reports of this repository are public and the MED17 files
         * are not, so there a MED17 car's failure names the step, the map and the cell, and leaves every value out.
         */
        fun public(e: Throwable): Throwable =
            AssertionError(public(e.message.orEmpty())).also { it.stackTrace = e.stackTrace; e.suppressed.forEach { s -> it.addSuppressed(public(s)) } }

        fun public(text: String): String = if (PublicLog.public && med17) PublicLog.blank(text, name, pair.toString()) else text

        /** Runs one step. A failure is kept with what the screen said, and the session goes on, so one run shows every step that is wrong. */
        private fun SkikoComposeUiTest.step(what: String, block: () -> Unit) {
            val started = System.currentTimeMillis()
            try {
                block()
            } catch (e: Throwable) {
                val shown = onScreen()
                val at = e.stackTrace.firstOrNull { it.className.startsWith("replay.RealCarTuneTest") || it.className.startsWith("replay.TuneProof") }
                failures += AssertionError("$name: $what: ${e.message} ($at)$shown", e)
                println("STEP FAILED $name: $what: ${public(e.message.orEmpty())} ($at)$shown")
                return
            }
            println("STEP $name: $what ${System.currentTimeMillis() - started} ms")
        }

        /** What the screen says, for a failure on the tuner's own machine. CI logs are public, and MED17 screens show private data. */
        private fun SkikoComposeUiTest.onScreen(): String =
            if (System.getenv("CI") != null) "" else "\nOn screen: " + runCatching { allTexts().filter { it.length > 25 }.joinToString(" | ").take(2000) }.getOrDefault("")

        private fun SkikoComposeUiTest.openCar(userBin: File, definition: File): String {
            click("customer-home-new-car")
            chooser.queueOpen(userBin)
            click("new-car-choose-bin")
            waitUntil("$name: the BIN is identified", timeoutMillis = DIALOG_MS) { exists("new-car-family-chip") || exists("new-car-no-family") }
            waitForIdle()
            if (pair.isKp) { // MxT finds an XDF next to the BIN by itself; a KP is chosen
                if (!exists("new-car-kp-browse")) press("new-car-change")
                chooser.queueOpen(definition)
                press("new-car-kp-browse")
                waitForTag("new-car-kp-${definition.name}")
            } else assertTrue(definition.name in text("new-car-detection"), "$name: New car must pick up ${definition.name}: ${text("new-car-detection")}")
            if (exists("new-car-no-family")) { // nothing in this BIN or its XDF names the ECU: the user picks it
                if (!exists("new-car-family-${pair.platform.uppercase()}")) press("new-car-change")
                press("new-car-family-${pair.platform.uppercase()}")
            }
            waitUntil("$name: the definitions are checked", timeoutMillis = WAIT_MS) { allTexts().none { it.startsWith("Checking definitions") } } // seconds for an 11 MB XDF
            if (RealCars.isBig(pair)) {
                val profileChoice = if (tune == Tune.MORE) "new-car-profile-option-0" else "new-car-profile-none"
                if (!exists(profileChoice)) press("new-car-change")
                click(profileChoice)
            } else if (exists("new-car-profile-option-0")) {
                click("new-car-profile-option-0")
            }
            waitForTag("new-car-name")
            typeInto("new-car-name", "Tune ${tune.word}")
            press("new-car-create")
            waitForTag("revisions-title")
            return projectFixture!!.openCar?.id ?: fail("$name: no car is open")
        }

        /** Check profile assignments on a stock MED17 tune-up and exercise the picker for manual assignments. */
        private fun SkikoComposeUiTest.pickMaps() {
            for ((row, bosch) in RealCars.picks(pair)) {
                val wanted = proof.xdf.tables.filter { it.name == bosch || it.name.split(' ', '.').last() == bosch }
                assertTrue(wanted.isNotEmpty(), "$name: ${pair.xdf.name} has no map called $bosch")
                if (RealCars.isBig(pair) && tune == Tune.MORE) {
                    val expected = wanted.first()
                    assertEquals(expected.name, textUnder("config-map-row-name-$row"), "$name: the profile assigns $row")
                    if (bosch == "KFMIOP") {
                        val actual = assertNotNull(projectFixture!!.findMap(CalibrationMapSlot.KFMIOP)).first
                        assertEquals(expected.x?.address, actual.xAxis?.address, "$name: assigned KFMIOP X address")
                        assertEquals(expected.y?.address, actual.yAxis?.address, "$name: assigned KFMIOP Y address")
                    }
                    continue
                }
                assertEquals("Not found", textUnder("config-map-row-name-$row"), "$name: $row before it is picked")
                press("config-map-select-$row")
                onNode(hasSetTextAction() and hasText("Filter")).performTextReplacement(bosch)
                waitForTag("map-picker-item-${wanted.first().name}")
                onAllNodesWithTag("map-picker-item-${wanted.first().name}")[0].performClick() // listed twice where the definition has it in two units
                waitForIdle()
                press("map-picker-set")
                waitUntil("$name: $row is $bosch", timeoutMillis = DIALOG_MS) { wanted.first().name in textUnder("config-map-row-name-$row") }
            }
        }

        // ── the steps ─────────────────────────────────────────────────────

        /** Another injector and a few percent of fuel: bigger injectors open for less time, more fuel for more. */
        private fun SkikoComposeUiTest.injectors() {
            val slot = listOf(CalibrationMapSlot.KRKTE_PFI, CalibrationMapSlot.KRKTE).firstOrNull { projectFixture!!.findMap(it) != null } ?: return
            tab("FUELING")
            if (pair.platform == "Motronic") return motronicInjector()
            if (med17) return med17Injectors()
            val table = table(slot)
            val before = bin()
            val held = table.z.values(before)[0][0]
            assertEquals(held, krkteBinNumber()!!, 5.1e-7, "$name: the screen's ${table.name} against the BIN")

            val fitted = fieldBeside("Injector Size")
            val oldSize = number(valueOf(fitted))
            val oldResult = number(krkteResultString())
            val newSize = oldSize * (1 + tune.by(0.25))
            fitted.performScrollTo().performTextReplacement("%.1f".format(Locale.ROOT, newSize))
            waitForIdle()
            val offset = tune.by(5.0)
            onAllNodes(SemanticsMatcher("a slider") { SemanticsActions.SetProgress in it.config })[0]
                .performScrollTo().performSemanticsAction(SemanticsActions.SetProgress) { it(offset.toFloat()) }
            waitForIdle()
            val result = number(krkteResultString())
            val sizeShown = number(valueOf(fieldBeside("Injector Size")))
            assertEquals(oldResult * oldSize / sizeShown * (1 + offset / 100), result, oldResult * 0.002, "$name: open time is inverse to injector size, plus the fuel offset")

            clickText("Write", startsWith = true)
            confirmWrite()
            waitUntil("$name: KRKTE written", timeoutMillis = WAIT_MS) { krkteHasWritten() }
            val after = bin()
            assertEquals(result, table.z.values(after)[0][0], table.z.oneCount(after) * 0.51 + 5.1e-5, "$name: ${table.name} in the BIN against the screen's result")
            val kvb = proof.xdf.tables.firstOrNull { it.name == "KVB" }
            val kvbChanged = kvb?.takeIf { it.z.values(before) != it.z.values(after) }
            if (kvb != null && sizeShown <= kvb.z.value(255.0)) {
                assertEquals(sizeShown, kvb.z.values(after)[0][0], kvb.z.oneCount(after) * 1.01, "$name: KVB follows injector flow")
            }
            proof.wrote("Injectors ${"%+.0f".format(Locale.ROOT, tune.by(25.0))} %, fuel ${"%+.0f".format(Locale.ROOT, offset)} %",
                "KRKTE", table, before, after, direction = (table.z.values(after)[0][0] - held).sign.toInt(), shares = listOfNotNull(kvbChanged))
            awaitApp(slot)
        }

        /** MED17: another port injector, written to all 20 map-switch slots on DS1 (never native) or the single native constant on stock. */
        private fun SkikoComposeUiTest.med17Injectors() {
            showInjectorsView("port")
            val table = table(CalibrationMapSlot.KRKTE_PFI)
            val primaryTable = proof.slots("KRKATEPFI", "Gasoline").firstOrNull() ?: table
            val before = bin()
            val held = primaryTable.z.values(before)[0][0]
            assertBandBefore("med17-port-write-band", primaryTable, before)
            assertFormula("med17-port-write-band", referenceBar = 3.0)

            val oldSize = number(valueOf(onNodeWithTag("med17-injector-flow")))
            val oldResult = number(writeBandAfter("med17-port-write-band").first())
            typeInjectorField("med17-injector-flow", "%.1f".format(Locale.ROOT, oldSize * (1 + tune.by(0.25))))
            val (e0, e100) = offered("med17-port-write-band")
            val sizeShown = number(valueOf(onNodeWithTag("med17-injector-flow")))
            assertEquals(oldResult * oldSize / sizeShown, e0, oldResult * 0.002, "$name: open time is inverse to injector size")

            writeInjectorBand(if (RealCars.isBig(pair)) "KRKATE_PFI" else "KRKATE_PFI × 20")
            val after = bin()
            assertEquals(e0, primaryTable.z.values(after)[0][0], primaryTable.z.oneCount(after) * 0.51 + 5.1e-5, "$name: ${primaryTable.name} in the BIN against the screen's result")
            proof.injectorWrite("Injectors ${"%+.0f".format(Locale.ROOT, tune.by(25.0))} %", "KRKATEPFI", table, before, after, e0, e100, direction = (primaryTable.z.values(after)[0][0] - held).sign.toInt())
            awaitApp(CalibrationMapSlot.KRKTE_PFI)
        }

        /**
         * What the band would write: E0 and E100 for the gasoline and ethanol slots. The big definitions have no
         * slots, so the page offers the one native constant, for the fuel its own density and AFR fields hold.
         */
        private fun SkikoComposeUiTest.offered(band: String): Pair<Double, Double?> {
            val values = writeBandAfter(band).map(::number)
            assertEquals(if (RealCars.isBig(pair)) 1 else 2, values.size, "$name: the page offers E0, and E100 where there are ethanol slots")
            return values[0] to values.getOrNull(1)
        }

        /**
         * The E0 and E100 the page offers against the Funktionsrahmen's KRKATE worked out here from what its fields
         * hold: air 1.2929 g/dm3 x cylinder volume / (100 x 1/60000 min/ms x AFR x cc/min x density), times the
         * square root of rated over reference pressure. MxT takes 1.6667e-5 for 1/60000, 2e-5 apart.
         */
        private fun SkikoComposeUiTest.assertFormula(band: String, referenceBar: Double) {
            fun field(tag: String) = number(valueOf(onNodeWithTag(tag)))
            val cylinder = field("med17-displacement") / field("med17-cylinders")
            val flow = field("med17-injector-flow")
            val rated = field("med17-injector-rated-pressure")
            val (e0, e100) = offered(band)
            val fuels = if (RealCars.isBig(pair)) {
                val density = 0.7135
                assertEquals(density to 14.7, field("med17-fuel-density") to field("med17-fuel-afr"), "$name: the project's fuel")
                listOf(Triple("fuel", density, 14.7))
            } else {
                listOf(Triple("E0", 0.7135, 14.7), Triple("E100", 0.789, 9.0))
            }
            for ((value, fuel) in listOfNotNull(e0, e100).zip(fuels)) {
                val (label, density, afr) = fuel
                val formula = 1.2929 * cylinder / (100 * (1.0 / 60000) * afr * flow * density) * sqrt(rated / referenceBar)
                assertEquals(formula, value, formula * 1e-4 + 5e-7, "$name: $label KRKATE for $flow cc/min rated at $rated bar")
            }
        }

        private fun SkikoComposeUiTest.assertBandBefore(band: String, table: RawXdf.Table, bin: ByteArray) {
            waitUntil("$name: the page reads ${table.name}", timeoutMillis = DIALOG_MS) { writeBandBefore(band).isNotEmpty() }
            assertEquals(table.z.values(bin)[0][0], number(writeBandBefore(band).first()), 5.1e-7, "$name: the screen's ${table.name} against the BIN")
        }

        /** MED17's port dead times: every voltage of the BIN's table is typed in longer or shorter by [share]. */
        private fun SkikoComposeUiTest.med17DeadTimes(share: Double) {
            tab("FUELING")
            showInjectorsView("dead-time")
            val table = table(CalibrationMapSlot.TVUB_PFI)
            val before = bin()
            val volts = listOfNotNull(table.x, table.y).first { it.values(before).flatten().size > 1 }.values(before).flatten()
            val typed = table.z.values(before).map { row -> row.map { "%.3f".format(Locale.ROOT, it * (1 + tune.by(share))) } }
            assertEquals(volts.size, typed.flatten().size, "$name: ${table.name} has one time per voltage")
            proof.assertShows("TVUB_PFI on opening", table.z, before, cells("med17-tvub-original"))
            typeInjectorField("med17-tvub-pairs", volts.zip(typed.flatten()).joinToString(", ") { (v, t) -> "%.4f:%s".format(Locale.ROOT, v, t) })
            writeInjectorBand("TVUB_PFI")
            proof.wrote("Dead times ${"%+.0f".format(Locale.ROOT, tune.by(share * 100))} %", "TVUB", table, before, bin(), typed, tune.sign)
            awaitApp(CalibrationMapSlot.TVUB_PFI)
            showInjectorsView("port")
        }

        /** Motronic still shows the input and calculator, with its own constant read-only. */
        private fun SkikoComposeUiTest.motronicInjector() {
            val before = bin()
            assertFgat0Shown(before)
            val size = fieldBeside("Injector Size")
            val oldSize = number(valueOf(size))
            val oldResult = number(krkteResultString())
            val fitted = "%.1f".format(Locale.ROOT, oldSize * (1 + tune.by(0.25)))
            size.performScrollTo().performTextReplacement(fitted)
            waitForIdle()
            val newResult = number(krkteResultString())
            assertEquals(oldResult * oldSize / fitted.toDouble(), newResult, 0.0002, "$name: the calculator follows injector size")
            assertTrue(!isBandWriteEnabled("krkte-write-band"), "$name: FGAT0 stays read-only")
            assertContentEquals(before, bin(), "$name: nothing was written")
            proof.saw("Injector size", "FGAT0 read-only", oldSize, fitted.toDouble())
        }

        private fun SkikoComposeUiTest.assertFgat0Shown(bytes: ByteArray) {
            val table = table(CalibrationMapSlot.KRKTE)
            assertEquals("FGAT0", table.name, "$name: Motronic's table in the KRKTE slot")
            assertTrue(allTexts().any { it == "FGAT0" }, "$name: the primary view must name FGAT0")
            assertEquals(table.z.values(bytes)[0][0], assertNotNull(fgat0Shown(), "$name: the primary view shows no FGAT0"), 5.1e-7, "$name: FGAT0 on screen against the BIN")
        }

        /** The BIN before and after the torque page's one write, and the load requests the page showed for it. */
        private var torqueWrite: Pair<ByteArray, ByteArray>? = null
        private var requestsShown: List<List<String>> = emptyList()

        /** KFMIOP / KFLMIOP for a higher or lower boost ceiling: its load axis must follow. KFMIRL / KFLMIRL goes into the file with it. */
        private fun SkikoComposeUiTest.boostTorque() {
            if (projectFixture!!.findMap(CalibrationMapSlot.KFMIOP) == null) return
            tab("KFMIOP")
            val table = table(CalibrationMapSlot.KFMIOP)
            val before = bin()
            proof.assertShows("KFMIOP on opening", table.z, before, cells("kfmiop-output"))
            if (pair.platform == "MED17") {
                med17MaxLoad(table, before)
                return
            }
            val analyzed = analyzedPressures()
            assertEquals(2, analyzed.size, "$name: KFMIOP shows the sensor's and the boost maximum")
            // The sensor limit moves a little further than the boost, so 100 % torque stays inside the table. A staged
            // tune asks for up to 400 % load, far over what its turbo gives: less boost there starts at 200 %.
            val ceiling = table.otherAxis(before).values(before).flatten().last()
            val factor = if (tune == Tune.MORE) 1.10 else if (ceiling > 300) 200 / ceiling else 0.85
            val fileSensorPressure = if (pair.platform == "ME7") {
                val fullTorqueLoad = ceiling * 100 / table.z.values(before).flatten().max()
                (fullTorqueLoad / 0.096925 + 71.175) / 1.016
            } else number(analyzed[0])
            // ME7 takes a range that the file's own sensor can read for that sensor's: a larger one reads past its 5 V.
            val fileReach = sensorConstants()?.let { (slope, offset) -> (slope.ecu(before) * 5 + offset.ecu(before)) / (if (halved) 0.5 else 1.0) }
            val sensor = maxOf(factor + 0.05, fileReach?.takeIf { tune == Tune.MORE }?.let { (it + 20) / fileSensorPressure } ?: 0.0)
            val newSensor = "%.0f".format(Locale.ROOT, fileSensorPressure * sensor)
            if (pair.platform == "ME7") setMe7MapRange(newSensor)
            else onNodeWithTag("kfmiop-target-map-pressure").performTextReplacement(newSensor)
            onNodeWithTag("kfmiop-target-boost-pressure").performTextReplacement("%.0f".format(Locale.ROOT, number(analyzed[1]) * factor))
            waitForIdle()
            val shownLoad = axis("kfmiop-shared-x")
            val shown = cells("kfmiop-output")
            val requests = projectFixture!!.findMap(CalibrationMapSlot.KFMIRL)?.let { table(CalibrationMapSlot.KFMIRL) }
            if (requests != null) {
                tab("KFMIRL")
                awaitApp(CalibrationMapSlot.KFMIRL)
                requestsShown = cells("kfmirl-calculated")
                tab("KFMIOP")
            }
            val listed = writeTorquePage()
            val after = bin()
            torqueWrite = before to after
            val step = "Boost ceiling x ${"%.2f".format(Locale.ROOT, factor)}"
            val perLoad = proof.assertTorqueRescaled(step, table, before, after, sensor)
            proof.wrote(step, "KFMIOP", table, before, after, shown, direction = 0, shares = listOfNotNull(requests) + writtenWithTarget(), listed = listed, movesAxes = true, torqueScale = perLoad.takeIf { pair.platform == "ME7" })
            // A timing map takes KFMIOP's new load target on its axis: where the axis stays, so does the map.
            // Two listings can stand over one map (an 8-bit and a 16-bit KFZW): an axis of either moves it.
            val onAMovedAxis = proof.xdf.tables.filter { t -> listOfNotNull(t.x, t.y).any { it.address != null && it.values(before) != it.values(after) } }.map { it.z.address }.toSet()
            for (timing in writtenWithTarget() - monitorCopies("KFMI_UM", "KFZW_UM").toSet()) {
                if (timing.z.address !in onAMovedAxis) {
                    assertEquals(timing.z.values(before), timing.z.values(after), "$name: ${timing.name} changed and no axis of it moved")
                }
            }
            proof.wroteAxis(step, "KFMIOP load axis", table.otherAxis(before), before, after, shownLoad, tune.sign)
            awaitApp(CalibrationMapSlot.KFMIOP)
        }

        private fun SkikoComposeUiTest.med17MaxLoad(table: RawXdf.Table, before: ByteArray) {
            val load = table.otherAxis(before)
            val ceiling = load.values(before).flatten().last()
            val factor = if (tune == Tune.MORE) 1.10 else {
                val rawRequest = Med17RawTorqueRequest(xdf, before)
                val conditions = oracle.med17PullConditions()
                check(conditions.isNotEmpty()) { "the logs must include full-pedal pull speeds" }
                if (conditions.all { (rpm, gear) -> rawRequest.limitAt(rpm, gear) >= rawRequest.maximumTorque - 0.01 }) {
                    // A staged tune can ask for far more load than its turbo gives: less boost there starts at 200 %.
                    if (ceiling > 300) 200 / ceiling else 0.85
                } else {
                    val stockFloor = conditions.minOf { (rpm, gear, temperature) ->
                        minOf(rawRequest.at(rpm, gear), rawRequest.simulatorLimitAt(rpm, gear, temperature))
                    }
                    minOf(0.85, 0.95 * stockFloor / ceiling)
                }
            }
            val target = med17MaxLoadTarget(proof.xdf, table, before, factor)
            onNodeWithTag("med17-max-load").performTextReplacement(target.toString())
            // Exercise the tuner choice to write the torque request first while retaining ignition and the monitor.
            for (tag in listOf("med17-ignition-axis-tick", "med17-monitor-tick")) {
                val toggled = onAllNodesWithTag(tag).fetchSemanticsNodes().any {
                    it.config.getOrNull(SemanticsProperties.ToggleableState) == androidx.compose.ui.state.ToggleableState.On
                }
                if (toggled) click(tag)
            }
            val shownLoad = axis("kfmiop-shared-x")
            val shown = cells("kfmiop-output")
            val requests = projectFixture!!.findMap(CalibrationMapSlot.KFMIRL)?.let { table(CalibrationMapSlot.KFMIRL) }
            if (requests != null) {
                tab("KFMIRL")
                requestsShown = cells("kfmirl-calculated")
                tab("KFMIOP")
            }
            writeTorquePage()
            val after = bin()
            torqueWrite = before to after
            val step = "Max Load"
            val md = proof.xdf.med17TorqueTable("MDNORM").z
            val normBefore = md.values(before).single().single()
            val normAfter = md.values(after).single().single()
            assertEquals(target, load.values(after).flatten().last(), load.oneCount(before) / 2 + 1e-6)
            assertEquals(normBefore * target / ceiling, normAfter, md.oneCount(before) / 2 + 1e-6)
            proof.assertTorqueRescaled(step, table, before, after, normAfter / normBefore)
            proof.wrote(step, "KFMIOP", table, before, after, shown, direction = 0,
                shares = listOfNotNull(requests) + proof.xdf.med17TorqueFollowers(), movesAxes = true)
            proof.wroteAxis(step, "KFMIOP load axis", load, before, after, shownLoad, tune.sign)
            awaitApp(CalibrationMapSlot.KFMIOP)
        }

        /** KFMIOP is on another torque scale now: ME7's monitor has its own copy, KFMI_UM, and the same write took it along. */
        private fun SkikoComposeUiTest.torqueMonitor() {
            if (pair.platform != "ME7" || projectFixture!!.findMap(CalibrationMapSlot.KFMIOP) == null) return
            tab("KFMIOP")
            if (projectFixture!!.tables.none { it.first.tableName.trim() == "KFMI_UM" }) {
                assertTrue(!exists("kfmiop-monitor-warning"), "$name: ${textUnder("kfmiop-monitor-warning-text")}")
                return
            }
            torqueWrite?.let { (before, after) ->
                val monitor = proof.xdf.tables.first { it.name == "KFMI_UM" }
                monitor.assertFollows(table(CalibrationMapSlot.KFMIOP), before, after, name)
                proof.saw("Torque monitor", "KFMI_UM", monitor.z.values(before).flatten().average(), monitor.z.values(after).flatten().average())
            }
            assertTrue(!exists("kfmiop-monitor-warning") || "KFMI_UM" !in textUnder("kfmiop-monitor-warning-text"), "$name: ${textUnder("kfmiop-monitor-warning-text")}")
            if (!exists("torque-timing-pill-torque_monitor")) return
            press("torque-timing-pill-torque_monitor")
            fun offered() = onAllNodes(pageWriteMatcher and isEnabled()).fetchSemanticsNodes().isNotEmpty()
            for (map in listOf("KFMI_UM", "KFMIZUFIL", "KFMIZUOF")) {
                if (!exists("torque-monitor-$map")) continue
                click("torque-monitor-$map")
                if (!offered()) {
                    assertEquals("$map fits.", textUnder("torque-monitor-note"), name)
                    assertEquals(cells("torque-monitor-input"), cells("torque-monitor-output"), "$name: $map changes and cannot be written")
                    continue
                }
                assertTrue(map != "KFMI_UM", "$name: KFMI_UM did not follow KFMIOP in its write")
                val before = bin()
                val table = proof.shownTable(map, before, cells("torque-monitor-input"))
                val shown = cells("torque-monitor-output")
                clickPageWrite()
                confirmWrite()
                awaitPageWriteStatus()
                assertEquals("Written successfully", pageStatus(), "$name: $map write status")
                proof.wrote("Torque monitor", map, table, before, bin(), shown, direction = 0)
                waitUntil("$name: the page has read the $map it wrote", timeoutMillis = WAIT_MS) { !offered() }
            }
            tab("KFMIOP")
            assertTrue(!exists("kfmiop-monitor-warning"), "$name: ${textUnder("kfmiop-monitor-warning-text")}")
        }

        /** KFZWOP and KFZWOP2 have other values now: the monitor's own optimal timing, KFZW_UM, went with them. */
        private fun SkikoComposeUiTest.timingMonitor() {
            if (pair.platform != "ME7" || projectFixture!!.findMap(CalibrationMapSlot.KFZWOP) == null) return
            tab("KFZWOP")
            assertTrue(!exists("kfzwop-monitor-warning"), "$name: ${textUnder("kfzwop-monitor-warning-text")}")
            val table = proof.xdf.tables.firstOrNull { it.name == "KFZW_UM" && it.x?.address != null && it.y?.address != null && proof.defines("KFZW_UM") } ?: return
            val optimal = listOfNotNull(table(CalibrationMapSlot.KFZWOP), secondOptimal())
            val now = bin()
            /** By how much each cell is off what the monitor has to allow for. */
            val distances = table.otherAxis(now).values(now).flatten().flatMap { load ->
                table.speedAxis(now).values(now).flatten().map { rpm -> table.at(now, load, rpm) - optimal.maxOf { it.at(now, load, rpm) } }
            }
            // A KFZW_UM the page wrote is held to the closer limits; one it left as the file had it only warns past the wider ones.
            val allowed = if (table.z.values(now) != table.z.values(stock)) -0.76..4.51 else -0.80..4.55
            assertTrue(distances.all { it in allowed }, "$name: KFZW_UM is off optimal timing ($allowed): $distances")
        }

        private fun SkikoComposeUiTest.secondOptimal(): RawXdf.Table? =
            if (exists("torque-timing-pill-kfzwop2")) proof.xdf.tables.first { Regex("^KFZWOP2(?![A-Z0-9_])").containsMatchIn(it.name) } else null

        /** What else the page's one write takes along for a new torque target: the timing maps and the monitor's copies. */
        private fun writtenWithTarget(): List<RawXdf.Table> =
            listOf(CalibrationMapSlot.KFZWOP, CalibrationMapSlot.KFZW).filter { projectFixture!!.findMap(it) != null }.map { table(it) } +
                proof.xdf.tables.filter { Regex("^KFZW(OP)?2(?![A-Z0-9_])").containsMatchIn(it.name) && proof.defines(it.name) } +
                // MED9's KFZW is three switch maps, which the page writes together ("KFZW × 3"). Its definitions end a
                // description of each with the DAMOS name.
                proof.xdf.tables.filter { Regex("(?<![A-Z0-9])KFZW_[0-9]_A(?![A-Z0-9_])").containsMatchIn(it.name) } +
                monitorCopies("KFMI_UM", "KFZW_UM")

        /** The torque monitor's maps of [names] that the definition gives the car: a write that moves what they stand for takes them along. */
        private fun monitorCopies(vararg names: String): List<RawXdf.Table> =
            names.mapNotNull { name -> proof.xdf.tables.firstOrNull { it.name == name && proof.defines(name) } }

        /**
         * KFMIRL / KFLMIRL is the inverse of the torque map it was written with: the requested load follows the boost. Then
         * one request is typed over and the visible KFMIRL and its coupled KFMIOP are checked against the BIN.
         */
        private fun SkikoComposeUiTest.loadRequest() {
            if (projectFixture!!.findMap(CalibrationMapSlot.KFMIRL) == null || projectFixture!!.findMap(CalibrationMapSlot.KFMIOP) == null) return
            val table = table(CalibrationMapSlot.KFMIRL)
            val (before, after) = torqueWrite ?: fail("$name: KFMIOP was not written")
            // The file as it would be with KFMIRL alone written, its checksums too: the write itself was checked with KFMIOP.
            val withRequests = SweepOracles.expectedChecksummedImage(before.copyOf().also { image -> for (at in table.z.bytes!!) image[at] = after[at] })
            for (axis in listOfNotNull(table.x, table.y)) assertEquals(axis.values(before), axis.values(after), "$name: KFMIRL's axes stay")
            proof.wrote("Load request", "KFMIRL", table, before, withRequests, requestsShown, direction = 0)
            proof.inverse("Load request", table, table(CalibrationMapSlot.KFMIOP), after, before)
            awaitApp(CalibrationMapSlot.KFMIRL)

            tab("KFMIRL")
            val offered = cells("kfmirl-calculated")
            val row = offered.size / 2; val column = offered[row].lastIndex
            val typed = "%.1f".format(Locale.ROOT, number(offered[row][column]) * (1 + tune.by(0.01)))
            val held = bin()
            editCell("kfmirl-calculated-cell-$row-$column", typed)
            val shown = cells("kfmirl-calculated")
            assertEquals(number(typed), number(shown[row][column]), table.z.oneCount(held) / 2 + 0.005, "$name: the typed load request")
            for (r in offered.indices) for (c in offered[r].indices) {
                if (r != row || c != column) assertEquals(offered[r][c], shown[r][c], "$name: other load requests stay unchanged")
            }
            tab("KFMIOP")
            val iop = table(CalibrationMapSlot.KFMIOP)
            val shownTorque = cells("kfmiop-output")
            val listed = writeTorquePage()
            val edited = bin()
            proof.wrote("Load request typed", "KFMIRL", table, held, edited, shown, direction = 0,
                shares = listOf(iop) + monitorCopies("KFMI_UM"), listed = listed)
            proof.assertShows("Coupled KFMIOP", iop.z, edited, shownTorque, rounding = true)
            awaitApp(CalibrationMapSlot.KFMIRL)
        }

        /**
         * The listing of [spec] the app reads; null only where the definition has none. The 551M's XDFs list LDRXN
         * as LDRXN_1_A.
         */
        private fun limitTable(spec: Me7MapSpec): RawXdf.Table? {
            if (!proof.defines(spec.name) && !proof.defines("${spec.name}_1_A")) return null
            val def = Me7ProtectionMaps.resolve(projectFixture!!.tables, spec)?.first
                ?: fail("$name: the definition has ${spec.name} and the app finds no map for it")
            assertTrue(def.tableName.contains(spec.name, ignoreCase = true), "$name: ${spec.name} is taken from the table '${def.tableName}'")
            val listed = proof.xdf.tables.filter { !pair.isKp && it.title == def.tableName && it.z.address == def.zAxis.address }
            return listed.firstOrNull { it.z.equation == def.zAxis.equation } ?: proof.table(def.tableName, def.zAxis.address)
        }

        /**
         * Boost Request: every cell of [spec] is typed at [factor] times what the BIN holds. LDRXN takes LDRXNZK
         * with it in the same write. Cells that would pass what the map stores, or for a load the end of KFMIOP's
         * load axis, are refused first and then typed at the largest value that fits.
         */
        private fun SkikoComposeUiTest.requestLimit(spec: Me7MapSpec, prefix: String, factor: Double, direction: Int) {
            if (pair.platform != "ME7") return
            val table = limitTable(spec) ?: return
            val knock = if (spec == Me7MapSpec.LDRXN) limitTable(Me7MapSpec.LDRXNZK) else null
            openStep(CalibrationStepId.BOOST_REQUEST)
            waitUntil("$name: $spec is on Boost Request", timeoutMillis = WAIT_MS) { exists("$prefix-cell-0-0") }
            // The curves sit in one sideways scroll of their own; the ceiling is a table by itself.
            onNodeWithTag(if (spec == Me7MapSpec.KFLDHBN) "$prefix-root" else "$prefix-scroll").performScrollTo()
            val before = bin()
            val stored = table.z.values(before)
            // The page shows engine speed across; ME7 stores KFLDHBN with it down.
            val curve = spec != Me7MapSpec.KFLDHBN
            val acrossAlready = curve || table.speedAxis(before) === table.x
            fun <T> turned(values: List<List<T>>) = if (acrossAlready) values else List(values[0].size) { c -> List(values.size) { r -> values[r][c] } }
            val old = if (curve) listOf(stored.flatten()) else turned(stored)

            val step = table.z.oneCount(before)
            val zero = table.z.value(0.0)
            fun asWritten(value: Double) = zero + floor((value - zero) / step + 1e-6) * step
            val most = table.z.largest()
            val axisEnd = if (spec == Me7MapSpec.KFLDHBN || projectFixture!!.findMap(CalibrationMapSlot.KFMIOP) == null) null
            else table(CalibrationMapSlot.KFMIOP).otherAxis(before).values(before).flatten().max()
            val limit = minOf(most, axisEnd ?: most)
            fun typedValue(value: Double) = "%.3f".format(Locale.ROOT, value * factor)
            fun past(was: Double) = typedValue(was).toDouble().let { it > most + 1e-6 || (it > limit + 1e-6 && it > was) }
            val endHolds = axisEnd != null && axisEnd < most

            val over = mutableListOf<Pair<Int, Int>>()
            old.forEachIndexed { r, row ->
                row.forEachIndexed { c, value ->
                    if (past(value)) over += r to c
                    editCell("$prefix-cell-$r-$c", typedValue(value))
                }
            }
            if (over.isNotEmpty()) {
                val named = "%.${if (spec == Me7MapSpec.KFLDHBN) 2 else 1}f".format(Locale.ROOT, limit)
                val refusal = textUnder("plsol-write-band")
                assertTrue(onAllNodes(bandWriteButton("plsol-write-band") and isEnabled()).fetchSemanticsNodes().isEmpty(), "$name: $spec past $named can be written")
                assertTrue(named in refusal, "$name: the refusal of $spec does not name $named: $refusal")
                if (endHolds) assertTrue("KFMIOP" in refusal, "$name: the refusal of $spec does not name KFMIOP: $refusal")
                assertContentEquals(before, bin(), "$name: a refused $spec changed the file")
                for ((r, c) in over) editCell("$prefix-cell-$r-$c", "%.6f".format(Locale.ROOT, maxOf(old[r][c], asWritten(limit))))
            }
            val shown = turned(cells(prefix))
            writeBand("plsol-write-band", "plsol-write-band")
            val after = bin()
            proof.wrote(
                "${spec.name} x ${"%.2f".format(Locale.ROOT, factor)}", spec.name, table, before, after, shown,
                direction, shares = listOfNotNull(knock)
            )
            if (over.isEmpty() || !endHolds) proof.assertScaled(spec.name, table, before, after, factor)
            else {
                // Held at the load axis' end, below what the map stores: assertScaled knows only the latter. A load
                // is one row on the page and in [old], in the order the file stores it.
                println("$name: ${spec.name} held at the end of KFMIOP's load axis in ${over.size} cells")
                val held = over.map { it.second }.toSet()
                val new = table.z.values(after).flatten()
                val last = (1L shl (table.z.bits - if (table.z.signed) 1 else 0)) - 1
                val columns = stored[0].size
                stored.flatten().forEachIndexed { i, was ->
                    val cell = "$name: ${table.name}[$i], $was x $factor"
                    if (i in held) {
                        if (was > axisEnd!!) assertEquals(was, new[i], 1e-9, "$cell: above the axis end already, so kept")
                        else assertTrue(new[i] <= axisEnd + 1e-9 && axisEnd - new[i] <= step + 1e-9, "$cell: not at the axis end $axisEnd, ${new[i]}")
                    } else {
                        val want = was * factor
                        val full = table.z.raw(after, i / columns, i % columns) == last && table.z.value(last.toDouble()) < want
                        if (!full) assertEquals(want, new[i], step * 1.01 + abs(want) * 0.002, cell)
                    }
                }
            }
            waitUntil("$name: the app reads the written $spec", timeoutMillis = WAIT_MS) {
                !projectFixture!!.calibration.state.value.let { it.isReading || it.isRereadPending }
            }
            waitForIdle()
        }

        /** Fueling -> Lambda Target: sets ME7 LAMFA full-load lambda target and writes it into the draft. */
        private fun SkikoComposeUiTest.lambdaTarget() {
            if (pair.platform != "ME7" || !proof.defines("LAMFA")) return
            tab("LAMBDA_TARGET")
            waitForTag("lambda-target-lamfa-cell-0-0")
            val before = bin()
            val opened = cells("lambda-target-lamfa")
            val table = proof.shownTable("LAMFA", before, opened)
            val baseTarget = opened.last().last().toDouble()
            val typed = "%.3f".format(Locale.ROOT, baseTarget * (1 - tune.by(0.05)))
            onNodeWithTag("lambda-target-input").performTextReplacement(typed)
            waitForIdle()
            val shown = cells("lambda-target-lamfa")
            clickBandWrite("lambda-target-write-band")
            waitUntil("$name: LAMFA written", timeoutMillis = WAIT_MS) { bandHasText("lambda-target-write-band", "Written successfully") }
            val after = bin()
            proof.wrote("LAMFA full-load $typed", "LAMFA", table, before, after, shown, -tune.sign)
            waitForIdle()
        }

        /** Tools -> Limit Maps: the table behind [spec] is scaled by [factor], or typed in where it is one value. */
        private fun SkikoComposeUiTest.limit(spec: String, group: String, prefix: String, factor: Double, direction: Int) {
            if (pair.platform != "ME7") return
            tab("LIMIT_MAPS")
            click("me7-maps-tab-$group")
            click("me7-spec-${spec.lowercase()}")
            if ("(N/A)" in textUnder("me7-spec-${spec.lowercase()}")) return
            val title = allTexts().firstNotNullOfOrNull { Regex("XDF table: (.*?)  \\|  Unit:.*").matchEntire(it)?.groupValues?.get(1) } ?: fail("$name: $spec names no table")
            assertTrue(title.contains(spec, ignoreCase = true), "$name: $spec is shown from the table '$title'")
            val before = bin()
            val single = exists("$prefix-scalar-input")
            val held = allTexts().firstNotNullOfOrNull { Regex("Current BIN: (-?[\\d.]+) .*").matchEntire(it)?.groupValues?.get(1) }
            val opened = if (single) listOf(listOf(held ?: fail("$name: $spec does not say what the BIN holds"))) else cells("$prefix-table")
            val table = proof.shownTable(title, before, opened)
            val shown = if (single) {
                val typed = "%.3f".format(Locale.ROOT, table.z.values(before)[0][0] * factor)
                onNodeWithTag("$prefix-scalar-input").performTextReplacement(typed)
                waitForIdle()
                listOf(listOf(typed))
            } else {
                onNodeWithTag("$prefix-scale-input").performTextReplacement("%.2f".format(Locale.ROOT, factor))
                click("$prefix-scale-apply")
                cells("$prefix-table")
            }
            writeBand("$prefix-write-band", "$prefix-status")
            val after = bin()
            proof.wrote("$spec x ${"%.2f".format(Locale.ROOT, factor)}", spec, table, before, after, shown, direction)
            proof.assertScaled(spec, table, before, after, factor)
            waitForIdle()
        }

        /** KFZW and KFZWOP, then KFZW2 and KFZWOP2 where the page has them: ±1.5° in the high-load cells of three engine speeds, typed into the cells. */
        private fun SkikoComposeUiTest.ignition(slot: CalibrationMapSlot) {
            if (projectFixture!!.findMap(slot) == null) return
            val map = slot.name; val prefix = map.lowercase()
            tab(map)
            // A definition with several ignition maps opens on the page that rescales them all.
            val refusal = if (map == "KFZW" && pair.platform == "ME7") ConfigurationW6.plan(pair).refusal else null
            if (refusal != null) { // the small KPs hold no KFMIOP, which this screen needs: it must say so and not write
                assertTrue(allTexts().any { it == refusal }, "$name: $map must say '$refusal'")
                assertTrue(onAllNodes(pageWriteMatcher and isEnabled()).fetchSemanticsNodes().isEmpty(), "$name: $map refuses to write, but the button is on")
                return
            }
            if (exists("$prefix-mode-single-map")) press("$prefix-mode-single-map")
            val table = table(slot)
            typeTiming(map, prefix, table)
            awaitApp(slot)
            // The ME7's map for the switched cam. The small KPs don't have it on the same breakpoints, and then the page shows KFZW alone.
            val second = proof.xdf.tables.filter { t ->
                pair.platform == "ME7" && Regex("^${map}2(?![A-Z0-9_])").containsMatchIn(t.name) && t.x?.address == table.x?.address && t.y?.address == table.y?.address
            }
            val pill = "torque-timing-pill-${prefix}2"
            if (!pair.isKp) assertEquals(second.isNotEmpty(), exists(pill), "$name: $map offers the map for the switched cam")
            if (!exists(pill)) return
            click(pill)
            typeTiming("${map}2", "${prefix}2", second.firstOrNull() ?: fail("$name: the definition has no ${map}2 beside $map"))
        }

        private fun SkikoComposeUiTest.typeTiming(map: String, prefix: String, table: RawXdf.Table) {
            val before = bin()
            val opened = cells("$prefix-calculated")
            proof.assertShows("$map on opening", table.z, before, opened)
            val rows = opened.size; val cols = opened[0].size
            val edited = (rows - 4..rows - 2).flatMap { r -> (cols - 3 until cols).map { c -> r to c } }
            for ((r, c) in edited) {
                typeCell("$prefix-calculated", r, c, "%.2f".format(Locale.ROOT, number(opened[r][c]) + tune.by(1.5)))
            }
            val typed = cells("$prefix-calculated")
            for (r in 0 until rows) for (c in 0 until cols) {
                val want = number(opened[r][c]) + if (r to c in edited) tune.by(1.5) else 0.0
                assertEquals(want, number(typed[r][c]), 0.0051, "$name: $map[$r][$c] on screen after typing")
            }
            val listed = writeTorquePage()
            val after = bin()
            val copies = if (map.startsWith("KFZWOP")) monitorCopies("KFZW_UM") else emptyList()
            proof.wrote("Ignition ${"%+.1f".format(Locale.ROOT, tune.by(1.5))}°", map, table, before, after, typed, tune.sign, shares = copies, listed = listed)
            val stored = table.z.values(before).let { a -> table.z.values(after).let { b -> a.indices.sumOf { r -> a[r].indices.count { c -> a[r][c] != b[r][c] } } } }
            assertEquals(edited.size, stored, "$name: only the typed $map cells change")
            awaitApp(table) { projectFixture!!.tables.firstOrNull { (def, _) -> def.zAxis.address == table.z.address }?.second }
        }

        /** Dead times: every voltage of the BIN's own table is typed in 10 % longer or shorter. */
        private fun SkikoComposeUiTest.deadTimes() {
            if (med17) return med17DeadTimes(0.10)
            // The screen finds TVUB by its name in the definition.
            val table = proof.xdf.tables.firstOrNull { it.name == "TVUB" && proof.defines("TVUB") } ?: return
            tab("FUELING")
            click("fueling-tab-tvub")
            val before = bin()
            val volts = (listOfNotNull(table.x, table.y).firstOrNull { it.values(before).flatten().size > 1 }
                ?: fail("$name: ${table.name} has no voltages")).values(before).flatten()
            val times = table.z.values(before)
            proof.assertShows("TVUB on opening", table.z, before, cells("tvub-original"))
            val typed = times.map { row -> row.map { "%.3f".format(Locale.ROOT, it * (1 + tune.by(0.10))) } }
            assertEquals(volts.size, typed.flatten().size, "$name: ${table.name} has one time per voltage")
            for ((r, row) in typed.withIndex()) for ((c, value) in row.withIndex()) {
                typeCell("tvub-calculated", r, c, value)
            }
            clickFuelingBandWrite("fueling-write-tvub")
            confirmWrite()
            awaitWritten("fueling-write-tvub")
            proof.wrote("Dead times ${"%+.0f".format(Locale.ROOT, tune.by(10.0))} %", "TVUB", table, before, bin(), typed, tune.sign)
            awaitApp(table) { projectFixture!!.tables.firstOrNull { (def, _) -> def.tableName.trim() == table.title.trim() && def.zAxis.address == table.z.address }?.second }
        }

        /** TEMIN, the shortest time an injector opens: a bigger one at idle opens for less. TEMINVA goes with it. */
        private fun SkikoComposeUiTest.shortestInjection() {
            if (pair.platform != "ME7" || !proof.defines("TEMIN")) return
            tab("FUELING")
            click("fueling-tab-temin")
            val names = listOf("TEMIN", "TEMINVA").filter { proof.defines(it) }
            val tables = names.map { n -> proof.xdf.tables.single { it.name == n } }
            val before = bin()
            val held = tables.map { it.z.values(before)[0][0] }
            val input = onNodeWithTag("fueling-temin-input")
            assertEquals(held[0], number(valueOf(input)), 5.1e-4, "$name: TEMIN on screen against the BIN")
            val typed = "%.3f".format(Locale.ROOT, held[0] * (1 - tune.by(0.10)))
            input.performScrollTo().performTextReplacement(typed)
            waitForIdle()
            val beforeTexts = writeBandBefore("fueling-write-temin")
            for ((ix, value) in beforeTexts.withIndex()) {
                assertEquals(held[ix], number(value), 5.1e-4, "$name: ${names[ix]} on screen against the BIN")
            }
            clickFuelingBandWrite("fueling-write-temin")
            confirmWrite()
            awaitWritten("fueling-write-temin")
            val after = bin()
            proof.wrote("Shortest injection", "TEMIN", tables[0], before, after, listOf(listOf(typed)), -tune.sign, shares = tables.drop(1))
            for (t in tables) assertEquals(typed.toDouble(), t.z.values(after)[0][0], t.z.oneCount(after) * 1.01, "$name: ${t.name} is what was typed")
            for (t in tables) awaitApp(t) { projectFixture!!.tables.firstOrNull { (def, _) -> def.zAxis.address == t.z.address }?.second }
        }

        /** Another port and another direct injector, rated at another fuel pressure (flow goes with its square root), with the map-switch slots. */
        private fun SkikoComposeUiTest.dualInjection() {
            if (!med17) return
            val flow = 1 + tune.by(0.20); val pressure = 1 + tune.by(0.10)
            val factor = sqrt(pressure) / flow
            for (port in listOf(true, false)) {
                val slot = if (port) CalibrationMapSlot.KRKTE_PFI else CalibrationMapSlot.KRKTE_GDI
                if (projectFixture!!.findMap(slot) == null) continue
                tab("FUELING")
                showInjectorsView(if (port) "port" else "direct")
                val band = if (port) "med17-port-write-band" else "med17-direct-write-band"
                val native = if (port) "KRKATEPFI" else "KRKATE"
                val table = table(slot)
                val primaryTable = proof.slots(native, "Gasoline").firstOrNull() ?: table
                val before = bin()
                val held = primaryTable.z.values(before)[0][0]
                assertBandBefore(band, primaryTable, before)
                assertFormula(band, referenceBar = if (port) 3.0 else 100.0)
                // The constant comes from the injector size, so the change is measured on what the page offers for the one entered.
                val (baseE0, baseE100) = offered(band)
                val size = number(valueOf(onNodeWithTag("med17-injector-flow")))
                val rated = number(valueOf(onNodeWithTag("med17-injector-rated-pressure")))
                typeInjector("%.2f".format(Locale.ROOT, size * flow), "%.2f".format(Locale.ROOT, rated * pressure))
                val (e0, e100) = offered(band)
                assertEquals(baseE0 * factor, e0, baseE0 * 1e-4 + 1e-6, "$name: ${table.name} for ${"%.0f".format(size * flow)} cc at ${rated * pressure} bar")
                if (baseE100 != null) assertEquals(baseE100 * factor, assertNotNull(e100), baseE100 * 1e-4 + 1e-6, "$name: ${table.name} on ethanol")
                val writeBase = if (port) "KRKATE_PFI" else "KRKATE"
                writeInjectorBand(if (RealCars.isBig(pair)) writeBase else "$writeBase × 20")
                val after = bin()
                proof.injectorWrite("Port and direct injectors", native, table, before, after, e0, e100, direction = (primaryTable.z.values(after)[0][0] - held).sign.toInt())
                assertEquals(e0, primaryTable.z.values(after)[0][0], primaryTable.z.oneCount(after) * 0.51 + 5.1e-5, "$name: ${primaryTable.name} holds the value the page offers")
                // Against the page's own value before the change: without a car profile the page starts at another injector size than the BIN's.
                assertEquals(-tune.sign, (primaryTable.z.values(after)[0][0] - baseE0).sign.toInt(), "$name: a bigger injector needs a smaller ${primaryTable.name}")
                awaitApp(slot)
                if (port) med17DeadTimes(0.05)
            }
        }

        /** Fuel Trim on real logs: what the engine asks for is applied to every rk_w table at once. */
        private fun SkikoComposeUiTest.fuelTrims() {
            if (!med17 || projectFixture!!.findMap(CalibrationMapSlot.RKW) == null) return
            tab("FUEL_TRIM")
            useLogs()
            waitUntil("$name: Fuel Trim reads ${logs.size} logs", timeoutMillis = LOGS_MS) { "Loaded ${logs.size} file(s)" in textUnder("fuel-trim-status") && idle() }
            val before = bin()
            val status = writeAllFuelTrimTables()
            val tables = Regex("✓ Applied corrections to (\\d+) table\\(s\\)").matchEntire(status)?.groupValues?.get(1)?.toInt() ?: fail("$name: Fuel Trim: $status")
            proof.trimmed("Fuel Trim from ${logs.size} logs", before, bin(), tables, asked)
            showView("draft")
            val seen = byTag(Regex("fuel-trim-grid-cell-(\\d+)-(\\d+)"))
            assertTrue(seen.size >= 100, "$name: Fuel Trim's grid shows ${seen.size} cells")
            proof.showsATrim(bin(), cells("fuel-trim-grid"))
        }

        /** WDKUGDN from the engine's filling maps. A definition that lists one twice, for two MAP sensors, makes the tuner choose. */
        private fun SkikoComposeUiTest.throttleAngle() {
            if (pair.platform != "ME7" || !proof.defines("WDKUGDN") || !proof.defines("KFURL")) return
            tab("WDKUGDN")
            val doubled = "5120" in pair.toString() // the BIN stores pressures for a sensor of twice the range
            // Where both views are listed, the one for the doubled sensor has KFURL's smaller scale and KFPRG's larger one.
            val chosen = listOf("KFURL" to !doubled, "KFPRG" to doubled).map { (map, larger) ->
                val listed = proof.xdf.tables.filter { it.name == map }
                val wanted = if (larger) listed.maxBy { it.z.oneCount(stock) } else listed.minBy { it.z.oneCount(stock) }
                if (exists("wdkugdn-${map.lowercase()}-picker"))
                    press(listed.indices.map { "wdkugdn-${map.lowercase()}-option-$it" }.first { "(${wanted.z.equation})" in textUnder(it) })
                wanted
            }
            waitUntil("$name: WDKUGDN is calculated: ${allTexts().filter { "WDKUGDN" in it }}", timeoutMillis = DIALOG_MS) { exists("wdkugdn-calculated-cell-0-0") }
            val table = proof.xdf.tables.first { it.name == "WDKUGDN" }
            val before = bin()
            val shown = cells("wdkugdn-calculated")
            val want = LogOracle.unthrottledAngle(proof.xdf, before, table, chosen[0], chosen[1], halved)
            // Without KLAF or KUMSRL in the KP, MxT takes constants for them.
            if (listOf("KLAF", "KUMSRL", "KFWDKMSN").all { proof.defines(it) }) for ((i, w) in want.withIndex()) assertEquals(w, number(shown[0][i]), 0.006 + w * 0.002, "$name: WDKUGDN[$i] from the engine's filling maps")
            clickText("Write WDKUGDN", startsWith = true)
            confirmWrite()
            awaitWritten("wdkugdn-write-status")
            proof.wrote("Unthrottled angle", "WDKUGDN", table, before, bin(), shown, direction = 0)
        }

        /** KFVPDKSD from the pressure ratios the turbo reached in the logs; KFVPDKSE reads the same ratio axis and must follow. */
        private fun SkikoComposeUiTest.throttleRatio() {
            if (pair.platform != "ME7" || !proof.defines("KFVPDKSD")) return
            tab("KFVPDKSD")
            click("kfvpdksd-pill-primary")
            useLogs()
            waitUntil("$name: a suggested KFVPDKSD", timeoutMillis = LOGS_MS) { exists("kfvpdksd-calculated-cell-11-11") && idle() }
            val table = proof.xdf.tables.first { it.name == "KFVPDKSD" }
            val before = bin()
            proof.assertShows("KFVPDKSD on opening", table.z, before, cells("kfvpdksd-original"))
            val shown = cells("kfvpdksd-calculated")
            // Both maps go in the one write where the definition has the steady one.
            val steady = proof.xdf.tables.firstOrNull { it.name == "KFVPDKSE" }?.takeIf { proof.defines("KFVPDKSE") }
            clickText("Write ", startsWith = true)
            val listed = confirmWrite()
            awaitWritten("kfvpdksd-write-status")
            val after = bin()
            proof.wrote("Throttle pressure ratio from ${logs.size} logs", "KFVPDKSD", table, before, after, shown, direction = 0, shares = listOfNotNull(steady), listed = listed, movesAxes = true)
            // The logs' highest boost is what the steady map lets go at; the dynamic one may let go earlier.
            oracle.throttled(steady ?: table, after)
        }

        /** The air mass meter curve from closed-loop trims: an engine asking for more fuel breathes more air than the curve says. */
        private fun SkikoComposeUiTest.airMassMeter() {
            val slot = CalibrationMapSlot.MLHFM
            if (med17 || pair.platform == "MED9" || projectFixture!!.findMap(slot) == null) return
            tab("CLOSED_LOOP")
            useLogs()
            with(RevisionLogsInteractions) { awaitSettledControl("cl-configure-filter", noProgress = true) } // the logs may still be arriving
            click("cl-configure-filter")
            waitForTag("cl-filter-tps")
            typeInto("cl-filter-tps", "2.0"); typeInto("cl-filter-rpm", "1000"); typeInto("cl-filter-maxdt", "40")
            click("cl-filter-apply")
            click("maf-tab-0")
            waitUntil("$name: a corrected curve", timeoutMillis = LOGS_MS) { hasMafCorrection() && idle() }
            click("maf-tab-0")
            waitForTag("mlhfm-calculated-cell-0-0")
            val table = table(slot)
            val before = bin()
            val shown = cells("mlhfm-calculated")
            clickFuelingBandWrite("maf-write-band")
            waitUntil("$name: MLHFM written", timeoutMillis = WAIT_MS) { bandHasText("maf-write-band", "Written successfully") }
            val after = bin()
            proof.wrote("Air mass meter from ${logs.size} logs", "MLHFM", table, before, after, shown, direction = 0, shares = mafCompanions())
            assertLimitsNotLowered(before, after)
            oracle.airMass(table, before, after, throttle = 2.0, rpm = 1000.0, steepest = 40.0)
            awaitApp(slot)
        }

        /** FKKVS, the fuel supply correction, from the same trims: an engine asking for more fuel gets longer injections where it was measured. */
        private fun SkikoComposeUiTest.fuelSupply() {
            if (pair.platform != "ME7" || !proof.defines("FKKVS")) return
            tab("FUELING")
            click("fueling-tab-fkkvs")
            if (!imported) importOnTool(chooser, logs)
            imported = true
            with(RevisionLogsInteractions) { keepOnly(*logs.map { it.name }.toTypedArray()) }
            waitUntil("$name: FKKVS is calculated", timeoutMillis = LOGS_MS) {
                exists("fkkvs-summary") && isBandWriteEnabled("fkkvs-write-band") && idle()
            }
            val table = proof.xdf.tables.first { it.name == "FKKVS" }
            val before = bin()
            proof.assertShows("FKKVS on opening", table.z, before, cells("fkkvs-original"))
            val shown = cells("fkkvs-calculated")
            clickFuelingBandWrite("fkkvs-write-band")
            confirmWrite()
            waitUntil("$name: FKKVS written", timeoutMillis = WAIT_MS) { bandHasText("fkkvs-write-band", "Written successfully") }
            val after = bin()
            proof.wrote("Fuel supply from ${logs.size} logs", "FKKVS", table, before, after, shown, direction = 0)
            oracle.fuelSupply(table, before, after)
        }

        /**
         * Intake Temp: the load to ask for in cold air, on top of the load limits just scaled, with one cell of it set by hand:
         * 3 % above what the page proposes, which it has to warn about, or 3 % below. Then a write for every map that changes.
         */
        private fun SkikoComposeUiTest.coldAir() {
            if (pair.platform != "ME7" || !proof.defines("KFTARX")) return
            tab("INTAKE_TEMP")
            useLogs()
            val maps = listOf("FWFTBRTA", "KFTARX", "KFLDRL", "LDIATA")
            fun offered(map: String) = onAllNodes(hasText("Write $map to Rev.", substring = true) and hasClickAction() and isEnabled()).fetchSemanticsNodes().isNotEmpty()
            waitUntil("$name: the load in cold air is worked out", timeoutMillis = LOGS_MS) { exists("iat-target-cell-0-0") && idle() }
            val target = cells("iat-target")
            fun header(axis: String, i: Int) = number(textUnder("iat-target-$axis-$i"))
            val row = target.indices.minBy { abs(header("y", it) - 5000) }
            val column = target[row].indices.minBy { header("x", it) }
            val byHand = "%.1f".format(Locale.ROOT, number(target[row][column]) * (1 + tune.by(0.03)))
            typeCell("iat-target", row, column, byHand)
            waitUntil("$name: the page takes $byHand % over", timeoutMillis = LOGS_MS) { idle() && exists("iat-reset") && cells("iat-target")[row][column].toDouble() == byHand.toDouble() }
            val (rpm, tans) = header("y", row) to header("x", column)
            assertEquals(tune == Tune.MORE, exists("iat-over-limit") && "${rpm.toInt()} rpm" in textUnder("iat-over-limit"), "$name: a load of $byHand % set by hand for ${target[row][column]} % proposed")

            val limits = mutableMapOf<Double, List<String>>()
            for (map in maps) {
                if (!offered(map)) {
                    assertTrue(map != "KFTARX", "$name: cold air changes nothing: ${textUnder("iat-note")}")
                    if (!proof.defines(map)) continue
                    val reason = onAllNodes(
                        hasTestTag("write-target-reason") and hasAnyAncestor(hasTestTag("iat-band-$map")),
                        useUnmergedTree = true,
                    ).fetchSemanticsNodes().singleOrNull()?.config?.getOrNull(SemanticsProperties.Text)
                        ?.joinToString(" ") { it.text }.orEmpty()
                    println("    $name: $map stays: $reason")
                    assertTrue(reason.startsWith("Unchanged: "), "$name: $map cannot be written, and the page gives the reason '$reason'")
                    if (map == "LDIATA") oracle.noDutyInMildAir(proof.xdf.tables.first { it.name == "KFTARX" }, bin())
                    if (exists("iat-$map-calculated-cell-0-0")) assertEquals(cells("iat-$map-original"), cells("iat-$map-calculated"), "$name: $map changes and cannot be written")
                    continue
                }
                if (map == "KFTARX") {
                    click("iat-view-5")
                    val asked = proof.xdf.tables.first { it.name == "KFTARX" }.speedAxis(bin()).values(bin()).flatten().filter { it >= 2000 }
                        .associateWith { rpm -> Regex("(-?\\d+\\.\\d) psi").findAll(textUnder("iat-request-${rpm.toInt()}")).map { it.groupValues[1].toDouble() }.toList() }
                    oracle.coldRequests(proof.xdf.tables.first { it.name == "KFTARX" }, bin(), asked)
                    byTag(Regex("iat-limit-(\\d+)-(\\d+)")).entries.groupBy({ it.key.first.toDouble() }, { it.key.second to it.value }).mapValuesTo(limits) { (_, v) -> v.sortedBy { it.first }.map { it.second } }
                }
                val before = bin()
                val table = proof.shownTable(map, before, cells("iat-$map-original"))
                val shown = cells("iat-$map-calculated")
                clickText("Write $map to Rev.", startsWith = true)
                confirmWrite()
                awaitWritten("iat-write-status-$map", "$map written")
                proof.wrote("Cold air", map, table, before, bin(), shown, direction = 0)
                waitUntil("$name: the page has read the $map it wrote", timeoutMillis = LOGS_MS) { idle() && !offered(map) }
                if (map == "KFTARX") oracle.coldAir(table, before, bin(), limits, Triple(rpm, tans, byHand.toDouble()))
            }
            assertTrue(maps.none(::offered), "$name: every map is written, and the page still offers ${maps.filter(::offered)}")
        }

        private fun SkikoComposeUiTest.med17PressureSensors() {
            if (!med17 || pair.label !in setOf("404E stock", "404H stock")) return
            val analog = pair.label == "404H stock"
            val before = bin()
            val edits = sensorEdits(proof.xdf, before, analog)
            val words = edits.flatMap { it.words }
            openStep(CalibrationStepId.PRESSURE_SENSORS)
            waitForTag("pressure-sensors-card-manifold")
            typeSensors(edits)
            writeBand("pressure-sensors-write-band", "pressure-sensors-write-band")
            val after = bin()
            assertSensorWords(words, before, after)
            val written = words.map { it.first }
            val changed = written.first { it.z.raw(before, 0, 0) != it.z.raw(after, 0, 0) }
            proof.wrote("Pressure sensors", "MED17 pressure sensors", changed, before, after, direction = 0,
                shares = written - changed)
        }

        private inner class SensorConstant(val table: RawXdf.Table, val count: Double) {
            fun ecu(b: ByteArray): Double = table.z.raw(b, 0, 0) * count
        }

        /** DSLGRAD and DSLOFS in the ECU's own units, whichever of its two scales the definition lists: 1/64 hPa per volt, and 10/256 hPa. */
        private fun sensorConstants(): List<SensorConstant>? =
            if (pair.platform != "ME7" || !proof.defines("DSLGRAD") || !proof.defines("DSLOFS")) null
            else listOf("DSLGRAD" to 1 / 64.0, "DSLOFS" to 10 / 256.0).map { (n, count) ->
                SensorConstant(proof.xdf.tables.filter { it.name == n }.let { all -> all.firstOrNull { abs(it.z.oneCount(stock) / count - 1) < 0.01 } ?: all.first() }, count)
            }

        /** The boost sensor (DSLGRAD, DSLOFS): two points of the data sheet of one with 5 % more or less range. A 5120 BIN stores half. */
        private fun SkikoComposeUiTest.boostSensor() {
            val tables = sensorConstants() ?: return
            tab("MAP_SENSOR")
            val unit = if (halved) 0.5 else 1.0
            fun ecu(b: ByteArray) = tables.map { it.ecu(b) }
            val before = bin()
            val (slope, offset) = ecu(before)
            val newSlope = slope * (1 + tune.by(0.05)); val newOffset = offset * (1 + tune.by(0.05))
            assertEquals(halved, projectFixture!!.settings.hack5120.value, "$name: MAP Sensor uses the BIN pressure scale")
            // The write band shows, per map, the value in the revision, an arrow and the value to write.
            fun banded() = Regex("DSLGRAD · In .*? (-?[\\d.]+) → (-?[\\d.]+) hPa/V DSLOFS · In .*? (-?[\\d.]+) → (-?[\\d.]+) hPa")
                .find(textUnder("map-sensor-write-band"))?.groupValues?.drop(1)
            val current = banded() ?: fail("$name: the sensor page does not show the BIN's sensor: ${textUnder("map-sensor-write-band")}")
            assertEquals(slope, current[0].toDouble(), slope * 1e-3, "$name: the BIN's DSLGRAD on screen")
            assertEquals(offset, current[2].toDouble(), 0.02, "$name: the BIN's DSLOFS on screen")
            for ((point, volts) in listOf("1" to 0.5, "2" to 4.5)) {
                typeInto("map-wizard-v$point", "%.2f".format(Locale.ROOT, volts))
                typeInto("map-wizard-p$point", "%.2f".format(Locale.ROOT, (newOffset + newSlope * volts) / unit))
            }
            waitForIdle()
            val offered = banded() ?: fail("$name: the sensor page offers no values: ${textUnder("map-sensor-write-band")}")
            // The band shows what the file will hold: a stored count, at most one from the two points.
            val shownRounding = 0.006
            assertEquals(newSlope, offered[1].toDouble(), tables[0].count + shownRounding, "$name: DSLGRAD through the two points")
            assertEquals(newOffset, offered[3].toDouble(), tables[1].count + shownRounding, "$name: DSLOFS through the two points")
            writeBand("map-sensor-write-band", "map-wizard-status")
            val after = bin()
            assertEquals(ecu(after)[0], offered[1].toDouble(), shownRounding, "$name: DSLGRAD in the file is the band's")
            assertEquals(ecu(after)[1], offered[3].toDouble(), shownRounding, "$name: DSLOFS in the file is the band's")
            proof.wrote("Boost sensor ${"%+.0f".format(Locale.ROOT, tune.by(5.0))} %", "DSLGRAD", tables[0].table, before, after, direction = tune.sign, shares = listOf(tables[1].table))
            for ((i, want) in listOf(newSlope, newOffset).withIndex()) assertEquals(want, ecu(after)[i], tables[i].count * 0.51 + 0.02, "$name: ${tables[i].table.name} in the ECU's units")
        }

        /** Every ignition map of the map switch at once, for a higher or lower load: each keeps its angles, on the new load axis. */
        private fun SkikoComposeUiTest.switchIgnition() {
            if (!med17 || projectFixture!!.findMap(CalibrationMapSlot.KFZW) == null) return
            tab("KFZW")
            if (!exists("kfzw-switch-active-map")) { if (exists("kfzw-mode-multi-switch")) press("kfzw-mode-multi-switch") else return }
            if (exists("kfzw-switch-discover-all")) press("kfzw-switch-discover-all")
            val maps = number(textUnder("kfzw-switch-coverage-note")).toInt()
            assertTrue(textUnder("kfzw-switch-coverage-note").startsWith("$maps of $maps "), "$name: not every switch map is active: ${textUnder("kfzw-switch-coverage-note")}")
            val before = bin()
            val originalAxis = axis("kfzw-switch-x").map(::number)
            val column = if (tune == Tune.MORE) originalAxis.lastIndex else originalAxis.lastIndex - 1
            val point = originalAxis[column]
            val target = maxOf(point * (1 + tune.by(0.10)), (originalAxis[column - 1] + point) / 2)
            val typed = "%.2f".format(Locale.ROOT, target)
            editCell("kfzw-switch-x_cell_0_$column", typed)
            val shown = axis("kfzw-switch-x")
            val warned = exists("kfzw-switch-upward-extrap-warning")
            val listed = writeTorquePage()
            proof.rescaledCopies("Map-switch ignition", before, bin(), maps, column, typed.toDouble(), shown, listed, warned)
            awaitApp(CalibrationMapSlot.KFZW)
        }

        /** The boost controller's gains, from how the logged boost overshot or lagged. */
        private fun SkikoComposeUiTest.boostGains() {
            if (logs.isEmpty() || projectFixture!!.findMap(CalibrationMapSlot.KFLDRL) == null) return
            openView("PID gains")
            val before = bin()
            // Every gain the definition has is on the page at once: the maps side by side, ME7's curves over engine speed above them.
            val gains = tagsOf(Regex("ldrpid-pid-([a-z0-9_]+)-calculated-cell-0-0")).map { symbol ->
                val prefix = "ldrpid-pid-$symbol"
                val slot = CalibrationMapSlot.entries.firstOrNull { it.name.equals(symbol, ignoreCase = true) }
                val listed = slot?.let { projectFixture!!.findMap(it) }?.first?.tableName ?: symbol.uppercase()
                // Side by side there is room for the result alone; otherwise the file's own values say which of two listings the page reads.
                val table = if (byTag(Regex("$prefix-original-cell-(\\d+)-(\\d+)")).isEmpty()) table(checkNotNull(slot) { "$name: PID gains shows $symbol without the file's values" })
                    else proof.shownTable(listed, before, cells("$prefix-original"))
                table to cells("$prefix-calculated")
            }
            if (gains.isEmpty()) {
                val defined = listOf(CalibrationMapSlot.KFLDRQ0, CalibrationMapSlot.KFLDRQ1, CalibrationMapSlot.KFLDRQ2).filter { projectFixture!!.findMap(it) != null }
                assertTrue(defined.isEmpty() && !proof.defines("LDRQ0DY"), "$name: PID gains shows no gain, and the definition has $defined")
                return
            }
            val write = hasClickAction() and isEnabled() and hasText("Write", substring = true) and
                hasAnyAncestor(hasTestTag("ldrpid-pid-write-band"))
            if (onAllNodes(write).fetchSemanticsNodes().isEmpty()) return
            onNode(write).performClick()
            waitForIdle()
            mainClock.autoAdvance = false // the success line goes after 3 s
            try {
                onNodeWithText("Yes").performClick()
                mainClock.advanceTimeBy(500)
                assertTrue(
                    onAllNodes(hasText("Written successfully")).fetchSemanticsNodes().isNotEmpty(),
                    "$name: the gains' write reports success"
                )
            } finally {
                mainClock.autoAdvance = true
                waitForIdle()
            }
            val after = bin()
            for ((table, shown) in gains.filter { (t, _) -> t.z.values(before) != t.z.values(after) }) {
                proof.wrote("Boost control gains", "KFLDRQ", table, before, after, shown, direction = 0, shares = gains.map { it.first })
                proof.assertBounded("Boost control gains", table, before, after, 0.75, 1.30)
            }
        }

        /** The air mass meter from a wideband on a full-throttle pull: the engine measures 10 % leaner or richer than the recorded one. */
        private fun SkikoComposeUiTest.openLoop(): Boolean {
            val slot = CalibrationMapSlot.MLHFM
            if (pair.platform != "ME7" || projectFixture!!.findMap(slot) == null || pair.isKp) return false
            openStep(CalibrationStepId.INJECTORS)
            tab("OPEN_LOOP")
            val pull = ReplayFixtures.file("example/me7/logs/me7/log_typical_20181230_101420.csv") // recorded with zeitronix.csv
            val lambda = 1 + tune.by(0.10)
            val dir = java.nio.file.Files.createTempDirectory("mxt-tune-wideband").toFile().also { it.deleteOnExit() }
            val wideband = File(dir, "zeitronix.csv").also { out ->
                out.deleteOnExit()
                out.writeText(ReplayFixtures.file("example/me7/logs/ziet/zeitronix.csv").readLines(Charsets.ISO_8859_1).joinToString("\n") { l ->
                    val c = l.split(','); val afr = c.getOrNull(1)?.toDoubleOrNull()
                    if (c.size < 7 || afr == null) l else (listOf(c[0], "%.3f".format(Locale.ROOT, afr * lambda)) + c.drop(2)).joinToString(",")
                }, Charsets.ISO_8859_1)
            }
            importOnTool(chooser, listOf(pull, wideband))
            with(RevisionLogsInteractions) { keepOnly(pull.name) }
            click("maf-tab-0")
            waitUntil("$name: open loop calculates a correction", timeoutMillis = LOGS_MS) { hasMafCorrection() && tagText("maf-open-percent").endsWith("%") && idle() }
            click("maf-tab-0")
            waitForTag("mlhfm-calculated-cell-0-0")
            val table = table(slot)
            val before = bin()
            val shown = cells("mlhfm-calculated")
            clickFuelingBandWrite("maf-write-band")
            waitUntil("$name: Open Loop MLHFM written", timeoutMillis = WAIT_MS) { bandHasText("maf-write-band", "Written successfully") }
            val after = bin()
            proof.wrote("Open loop from a wideband log", "MLHFM (open loop)", table, before, after, shown, direction = 0, shares = mafCompanions())
            assertLimitsNotLowered(before, after)
            val ratio = table.z.values(before).flatten().zip(table.z.values(after).flatten()).filter { (a, b) -> a != b && abs(a) > 20 }.map { (a, b) -> b / a }.average()
            assertTrue((ratio - 1) * tune.sign > 0.03, "$name: the wideband reads 10 % ${if (tune == Tune.MORE) "leaner" else "richer"}, but the air mass went x $ratio")
            awaitApp(slot)
            return true
        }

        /** LDRPID on real logs: the boost table is the logs' mean, and the duty tables follow from it by Bosch's own procedure. */
        private fun SkikoComposeUiTest.boostControl() {
            if (logs.isEmpty()) return
            openStep(CalibrationStepId.INJECTORS)
            tab("LDRPID")
            useLogs()
            openView("Measured")
            // The oracle means the logged rows, so the boost is read as recorded.
            with(LdrpidW4Interactions) { readBoostAsLogged() }
            if (projectFixture!!.findMap(CalibrationMapSlot.KFLDRL) == null) { // the definition has none: the app must name what is missing
                waitUntil("$name: LDRPID names the missing map", timeoutMillis = LOGS_MS) { "KFLDRL is not in this definition" in allTexts() }
                assertTrue(!with(LdrpidW4Interactions) { ldrpidWriteOffered() }, "$name: LDRPID offers to write a KFLDRL the definition does not have")
                return
            }
            boostTables()
            // LDRPID needs two duty readings with rising boost at one engine speed. The MED9 logs hold none: then the app
            // must say so and write nothing.
            if (speedsWithoutBoost().size == cells("ldrpid-nonlinear").size) {
                assertEquals("MED9", pair.platform, "$name: LDRPID can use no engine speed of these logs: ${boostNotes()}")
                val before = bin()
                val refusal = with(LdrpidW4Interactions) { refusedWrite("KFLDRL") }
                assertTrue("no RPM row of these logs can be linearized" in refusal, "$name: LDRPID has nothing to write and says '$refusal'")
                assertContentEquals(before, bin(), "$name: a refused LDRPID write must leave the BIN alone")
                return
            }
            val drl = table(CalibrationMapSlot.KFLDRL)
            val curve = cells("ldrpid-nonlinear")
            val usable = oracle.boostTable(drl, bin(), curve)
            for (map in listOf("KFLDRL" to CalibrationMapSlot.KFLDRL, "KFLDIMX" to CalibrationMapSlot.KFLDIMX)) {
                if (projectFixture!!.findMap(map.second) == null) continue
                openView(map.first)
                val table = table(map.second)
                val before = bin()
                val shown = cells("ldrpid-${map.first.lowercase()}-calculated")
                val load = if (map.first == "KFLDIMX") axis("ldrpid-kfldimx-x") else null
                with(LdrpidW4Interactions) { pressWrite(map.first) }
                mainClock.autoAdvance = false // the success line goes after 3 s
                val listed = try {
                    val affected = confirmWrite()
                    mainClock.advanceTimeBy(500)
                    assertEquals("Written", with(LdrpidW4Interactions) { writeStatus() }, "$name: the ${map.first} write")
                    affected
                } finally {
                    mainClock.autoAdvance = true
                    waitForIdle()
                }
                val after = bin()
                val copy = lowLift(map.first)
                proof.wrote("Boost control from ${logs.size} logs", map.first, table, before, after, shown, direction = 0, shares = listOfNotNull(copy), listed = listed, movesAxes = map.first == "KFLDIMX")
                copy?.let { proof.copied("Boost control from ${logs.size} logs", it, table, before, after) }
                if (load != null) proof.wroteAxis("Boost control from ${logs.size} logs", "KFLDIMX load axis", table.otherAxis(before), before, after, load, 0)
                if (map.first == "KFLDRL") oracle.linearized(table, before, after, curve, usable) else oracle.limited(table, drl, before, after, stock, curve, usable)
                awaitCleared()
                with(RevisionLogsInteractions) { reloadTool() }
                openView("Measured")
                boostTables()
            }
        }

        private fun SkikoComposeUiTest.boostTables() =
            waitUntil(timeoutMillis = LOGS_MS) { exists("ldrpid-nonlinear-cell-0-0") && cells("ldrpid-nonlinear").flatten().any { it.isNotBlank() && number(it) != 0.0 } && idle() }

        private fun SkikoComposeUiTest.boostNotes(): String = allTexts().filter { it.startsWith("Kept from the BIN") }.joinToString(" | ")

        /** The engine speeds LDRPID says it leaves as the BIN has them. */
        private fun SkikoComposeUiTest.speedsWithoutBoost(): List<Int> =
            boostNotes().split(" | ").flatMap { note -> Regex("\\d+").findAll(note.substringAfterLast(":")).map { it.value.toInt() } }

        /** Signal Chain reads the same logs, and what its steps offer for the draft is written and checked in the file. */
        private fun SkikoComposeUiTest.optimize() {
            if (!offersSignalChain()) return
            openStep(CalibrationStepId.SIGNAL_CHAIN)
            if (!imported) useLogs()
            if (projectFixture!!.findMap(CalibrationMapSlot.KFLDRL) == null) {
                waitUntil("$name: Signal Chain names the missing map", timeoutMillis = LOGS_MS) { exists("sc-missing-KFLDRL") }
                return
            }
            chainJudged()
            // The steady-duty KFLDIMX is the tuner's option on Boost Control; Bosch PID alone linearizes.
            openStep(CalibrationStepId.BOOST_CONTROL)
            openView("KFLDIMX") // the gains, left open by an earlier step, have no such option
            useLogs()
            with(OptimizerW9Interactions) { steadyDutyOnBoostControl() }
            if (tune == Tune.MORE) { // the option for a car whose KFLDRL is linearized, as this one's is now
                press("ldrpid-options-toggle")
                press("ldrpid-invert-kfldrl")
                press("ldrpid-options-toggle")
            }
            openStep(CalibrationStepId.SIGNAL_CHAIN)
            chainJudged()
            val offered = offeredExports()
            assertTrue(offered.isNotEmpty(), "$name: Signal Chain has nothing to write from ${logs.size} real logs: ${allTexts()}")
            val throughKfldrl = tune == Tune.MORE
            val overlap = offered.map { offeredTable(it) }.let { t -> t.indices.any { i -> t.indices.any { j -> i < j && t[i].z.bytes!!.intersect(t[j].z.bytes!!).isNotEmpty() } } }
            if (overlap) { // a definition that lists two maps in one place: writing both would leave one of them wrong
                val before = bin()
                onNode(bandWriteButton("sc-write-band")).performClick()
                waitForIdle()
                val starts = offered.map { offeredTable(it).z.bytes!!.first() }
                // Two maps at one address are named by the band; a partial overlap is the writer's refusal.
                val expected = if (starts.distinct().size < starts.size) "would write different values at" else "conflicting bytes"
                val status = textUnder("sc-write-band")
                assertTrue(expected in status, "$name: two of $offered share bytes in the definition, and Signal Chain said '$status'")
                assertContentEquals(before, bin(), "$name: a refused Signal Chain write must leave the BIN alone")
                return
            }
            // One of the two tunes writes KFLDIMX with Boost Control's own button, the other with everything else.
            val alone = if (tune == Tune.MORE) offered.filter { it == "kfldimx" } else emptyList()
            if (alone.isNotEmpty()) {
                openStep(CalibrationStepId.BOOST_CONTROL)
                openView("KFLDIMX")
                waitUntil("$name: Boost Control proposes KFLDIMX", timeoutMillis = LOGS_MS) { exists("ldrpid-write-kfldimx-tick") && idle() }
                val before = bin()
                val shown = cells("ldrpid-kfldimx-calculated")
                val copy = lowLift("KFLDIMX")
                assertEquals("Written", with(LdrpidW4Interactions) { write("KFLDIMX", copy?.symbol) }, "$name: Boost Control's write")
                val after = bin()
                val map = table(CalibrationMapSlot.KFLDIMX)
                proof.wrote("Signal Chain's Boost Control", "KFLDIMX (Optimizer)", map, before, after, shown, direction = 0, shares = listOfNotNull(copy))
                copy?.let { proof.copied("Signal Chain's Boost Control", it, map, before, after) }
                fromLogs(mapOf("KFLDIMX" to map), before, after, throughKfldrl)
                awaitApp(CalibrationMapSlot.KFLDIMX)
                openStep(CalibrationStepId.SIGNAL_CHAIN)
                chainJudged()
                for (key in offeredExports()) if (key in alone) uncheckExport(key)
            }
            val before = bin()
            val together = offeredExports() - alone.toSet()
            assertEquals(offered - alone.toSet(), together, "$name: writing $alone alone changed what else Signal Chain offers")
            if (together.isEmpty()) {
                torqueJudged(emptyMap(), before, before)
                return torqueAtItsCeiling(before)
            }
            var question = ""
            val status = exportSelected(together.size, draftNumber = 1) { question = it }
            assertTrue(status.startsWith("Written") || status.startsWith("✓") || "written" in status.lowercase(), "$name: Signal Chain's write: $status")
            val after = bin()
            val tables = together.map { offeredTable(it) }
            val changed = together.zip(tables).filter { (_, t) -> t.z.values(before) != t.z.values(after) }
            assertEquals(together, changed.map { it.first }, "$name: Signal Chain said '$status', but not every map it offered changed in the BIN")
            // The torque monitor's copy goes with KFMIOP, as on Torque & Timing, and the question names it.
            val monitor = if ("kfmiop" in together) monitorCopies("KFMI_UM") else emptyList()
            for (copy in monitor) {
                copy.assertFollows(table(CalibrationMapSlot.KFMIOP), before, after, "$name: Signal Chain", mustMove = false)
                if (copy.z.values(before) != copy.z.values(after)) assertTrue(copy.name in question, "$name: Signal Chain wrote ${copy.name} and asked '$question'")
            }
            // The low-valve-lift copies go with their maps, as on Boost Control, and the question names them.
            val copies = changed.mapNotNull { (key, t) -> lowLift(key.uppercase())?.let { it to t } }
            for ((copy, t) in copies) {
                proof.copied("Signal Chain", copy, t, before, after)
                assertTrue(copy.symbol in question, "$name: Signal Chain wrote ${copy.symbol} and asked '$question'")
            }
            for ((key, t) in changed) {
                proof.wrote("Signal Chain", "${key.uppercase()} (Optimizer)", t, before, after, direction = 0, shares = tables + monitor + copies.map { it.first })
                if (projectFixture!!.findMap(CalibrationMapSlot.valueOf(key.uppercase())) != null) awaitApp(CalibrationMapSlot.valueOf(key.uppercase()))
            }
            val maps = changed.associate { (key, t) -> key.uppercase() to t }
            torqueJudged(maps, before, after)
            fromLogs(maps, before, after, throughKfldrl)
            maps["KFMIOP"]?.let { proof.assertRowsScaled("Signal Chain", it, before, after) } ?: torqueAtItsCeiling(before)
            maps["KFMIRL"]?.let { proof.inverse("Signal Chain", it, table(CalibrationMapSlot.KFMIOP), after, before) }
        }

        /** Signal Chain raised the rows of KFMIOP that torque holds back in the logs, and no other: none where it offers no KFMIOP. */
        private fun SkikoComposeUiTest.torqueJudged(maps: Map<String, RawXdf.Table>, before: ByteArray, after: ByteArray) {
            val target = Regex("of the (\\d+(?:\\.\\d+)?) % target").let { r -> allTexts().firstNotNullOfOrNull { r.find(it) } }?.groupValues?.get(1) ?: fail("$name: Signal Chain names no target load")
            if (pair.platform == "MED9") maps["KFMIOP"]?.let { proof.assertRowsScaled("Signal Chain", it, before, after) } // its logs name the requested load differently
            else if (projectFixture!!.findMap(CalibrationMapSlot.KFMIOP) != null) {
                val irl = projectFixture!!.findMap(CalibrationMapSlot.KFMIRL)?.let { table(CalibrationMapSlot.KFMIRL) }
                val (held, judged) = oracle.raisedTorque(table(CalibrationMapSlot.KFMIOP), irl, before, after, target)
                println("    TORQUE $name: $held of $judged rows from 3500 rpm held back by torque")
                if (irl != null && "KFMIOP" in maps && "KFMIRL" !in maps)
                    proof.saw("Signal Chain", "KFMIOP rows no KFMIRL speed reads", 0.0, oracle.leavesRequests(maps.getValue("KFMIOP"), irl, before, after).toDouble())
                if (held == 0) proof.saw("Signal Chain", "no row held back by torque", 0.0, judged.toDouble())
            }
        }

        /** What Signal Chain wrote into the boost and filling [maps] is what the logs say. */
        private fun fromLogs(maps: Map<String, RawXdf.Table>, before: ByteArray, after: ByteArray, throughKfldrl: Boolean) {
            maps["KFPBRK"]?.let { oracle.filling(it, offeredTable("kfurl"), if (proof.defines("KFPRG")) offeredTable("kfprg") else null, before, after) }
            maps["KFLDIMX"]?.let { proof.saw("Signal Chain", "KFLDIMX cells the logs reach", 0.0, oracle.steadyDuty(it, table(CalibrationMapSlot.KFLDRL), before, after, stock, throughKfldrl).toDouble()) }
        }

        /** The chain has judged the logs on the open tool and nothing is being read. */
        private fun SkikoComposeUiTest.chainJudged() =
            waitUntil("$name: Signal Chain judges the logs", timeoutMillis = LOGS_MS) { exists("sc-headline") && !exists("sc-analysing") && idle() }

        /**
         * Boost Control's other strategy, for a tune that uses KFLDIMX as a fixed boost-to-duty map: it corrects
         * KFLDRL. Last, because the two strategies exclude each other: the simulator has judged LDRPID's by now.
         */
        private fun SkikoComposeUiTest.feedForward() {
            if (pair.platform != "ME7" && !med17 || !offersSignalChain() || projectFixture!!.findMap(CalibrationMapSlot.KFLDRL) == null) return
            openStep(CalibrationStepId.BOOST_CONTROL)
            openView("KFLDRL") // the gains, left open by an earlier step, have no strategy to choose
            useLogs()
            val before = bin()
            with(OptimizerW9Interactions) { selectBoostControlMode(OptimizerCalculator.BoostControlMode.FEED_FORWARD_PRECONTROL) }
            waitUntil("$name: Boost Control's feed-forward proposal", timeoutMillis = LOGS_MS) {
                idle() && (exists("ldrpid-write-kfldrl-tick") || "more than 100 % duty" in textUnder("ldrpid-kfldrl-note"))
            }
            val at20C = with(OptimizerW9Interactions) { boostUses20C() }
            val beyond = oracle.feedForwardBeyond(table(CalibrationMapSlot.KFLDRL), table(CalibrationMapSlot.KFLDIMX), before, at20C)
            if (!exists("ldrpid-write-kfldrl-tick")) { // refused whole: the duty these logs need cannot be stored
                val said = textUnder("ldrpid-kfldrl-note")
                assertTrue("No feed-forward KFLDRL: the logs need more than 100 % duty at " in said && " rpm (" in said, "$name: the refusal names speeds and cells: $said")
                assertTrue(beyond.isNotEmpty(), "$name: MxT refused the feed-forward KFLDRL, but no row on its request needs more than 100 % duty")
                assertContentEquals(before, bin(), "$name: a refused feed-forward must not change the BIN")
                proof.saw("Boost Control, feed-forward", "feed-forward refused", 0.0, 0.0)
                return
            }
            val table = table(CalibrationMapSlot.KFLDRL)
            val shown = cells("ldrpid-kfldrl-calculated")
            // The speeds the screen names as ones the table does not serve as the logs ask.
            val note = if (exists("ldrpid-kfldrl-note")) textUnder("ldrpid-kfldrl-note") else ""
            val named = Regex("(\\d+) rpm").findAll(note.substringAfter("KFLDRL misses", "").substringBefore("KFLDRL cells kept"))
                .map { it.groupValues[1].toDouble() }.toSet()
            val copy = lowLift("KFLDRL")
            assertEquals("Written", with(LdrpidW4Interactions) { write("KFLDRL", copy?.symbol) }, "$name: the feed-forward write")
            val after = bin()
            proof.wrote("Boost Control, feed-forward", "KFLDRL (Optimizer)", table, before, after, shown, direction = 0, shares = listOfNotNull(copy))
            copy?.let { proof.copied("Boost Control, feed-forward", it, table, before, after) }
            oracle.feedForward(table, table(CalibrationMapSlot.KFLDIMX), before, after, named, at20C)
            awaitApp(CalibrationMapSlot.KFLDRL)
        }

        /**
         * Signal Chain offers no KFMIOP when every torque row it would raise already is so high that the map cannot hold
         * the result. Signal Chain names those rows and KFMIOP's maximum.
         */
        private fun SkikoComposeUiTest.torqueAtItsCeiling(bin: ByteArray) {
            openStep(CalibrationStepId.SIGNAL_CHAIN)
            chainJudged()
            val named = listOf("sc-note-TORQUE", "sc-reason-TORQUE").firstOrNull { exists(it) }?.let { textUnder(it) }
            press("sc-link-TORQUE")
            waitUntil("$name: Torque & Timing opens from the chain", timeoutMillis = WAIT_MS) { exists("torque-timing-page") && idle() }
            assertTrue(!exists("torque-timing-kept-rows"), "$name: Torque & Timing shows its own proposal")
            val said = named ?: return // RealCars.required decides whether this car may do without
            val torque = table(CalibrationMapSlot.KFMIOP)
            val speeds = torque.speedAxis(bin)!!.values(bin).flatten()
            val rows = said.substringBefore(" rpm keep").split(", ").map { it.toDouble() }
            for (rpm in rows) {
                val nearest = speeds.minBy { abs(it - rpm) }
                assertEquals(rpm, nearest, 0.51, "$name: Signal Chain names a KFMIOP row the BIN does not have")
            }
            val most = Regex("maximum of ([\\d.]+) %").find(said)?.groupValues?.get(1)?.toDouble() ?: fail("$name: no KFMIOP maximum in '$said'")
            assertEquals(torque.z.largest(), most, 0.001, "$name: KFMIOP's maximum")
            proof.saw("Signal Chain", "KFMIOP rows at their ceiling", 0.0, rows.size.toDouble())
        }

        /**
         * The tune against stock in the digital twin: every written map is seen, and boost, load and power follow the tune. [calibrated] says that boost control has been fitted to the logs by now: the car
         * must then hold its boost target better than the BIN did. [mixtureMoved] says that Open Loop changed the mixture.
         */
        private fun SkikoComposeUiTest.simulate(calibrated: Boolean = false, mixtureMoved: Boolean = false) {
            if (!offers("Simulate")) return
            openSection("Simulate")
            waitUntil(timeoutMillis = LOGS_MS) { (exists("sim-kpi-boost") && idle()) || exists("sim-error") }
            assertTrue(!exists("sim-error"), "$name: the simulator failed: ${if (exists("sim-error")) textUnder("sim-error") else ""}")
            waitForIdle()
            for ((tag, what) in listOf("boost" to "Simulated peak boost (mbar)", "load" to "Simulated peak load (%)", "dyno" to "Simulated power (hp)")) {
                val card = textUnder("sim-kpi-$tag")
                val numbers = Regex("[-+]?\\d+(?:\\.\\d+)?").findAll(card.replace(",", "")).map { it.value.toDouble() }.toList()
                assertTrue(numbers.size >= 2 && "NaN" !in card && "—" !in card, "$name: the simulator's $tag card reads '$card'")
                val delta = numbers[1]
                proof.saw("Simulator", what, numbers[0] - delta, numbers[0])
            }
            val seen = textUnder("sim-changed-maps")
            val simulatedMaps = listOf(
                CalibrationMapSlot.KRKTE, CalibrationMapSlot.KFMIOP, CalibrationMapSlot.KFMIRL,
                CalibrationMapSlot.KFZW, CalibrationMapSlot.KFLDRL, CalibrationMapSlot.KFLDIMX,
            )
            for (slot in simulatedMaps.filter { it.name in proof.maps }) {
                val definition = projectFixture!!.findMap(slot)?.first ?: fail("$name: no definition for written $slot")
                table(slot) // Check the resolved definition against the independent XDF and write proof.
                assertTrue("${definition.tableName} (" in seen, "$name: the simulator does not list the written $slot definition")
            }
            // The peak card can sit on what the logged turbo makes at 0 % duty, so the tune is judged over the whole pull.
            follows("sim-chart-boost", "Base Boost", "Candidate Boost", "Simulated boost over the pull (mbar)", calibrated)
            follows("sim-chart-load", "Base Actual Load", "Candidate Actual Load", "Simulated load over the pull (%)", calibrated)
            click("sim-tab-2")
            waitForTag("sim-chart-dyno")
            // Open Loop changes the mixture as well, and power falls on both sides of the best one.
            if (!mixtureMoved) follows("sim-chart-dyno", "Base HP", "Candidate HP", "Simulated power over the pull (hp)", calibrated)
            click("sim-tab-0")
        }

        /** The app again, on the same store: the finished tune is what it shows. */
        private fun reopen(storeRoot: File, finished: ByteArray) {
            val store = restart(storeRoot)
            assertContentEquals(finished, store.revisionBin(carId, 1).readBytes(), "$name: R1 after a restart")
            app(FakeFileChooser(), window = WINDOW) {
                waitUntil(timeoutMillis = WAIT_MS) { projectFixture!!.tables.isNotEmpty() }
                openStep(CalibrationStepId.INJECTORS)
                if (projectFixture!!.findMap(CalibrationMapSlot.KFZW) != null) {
                    tab("KFZW")
                    proof.assertShows("KFZW after a restart", table(CalibrationMapSlot.KFZW).z, finished, cells("kfzw-calculated"))
                }
                if (projectFixture!!.findMap(CalibrationMapSlot.KFMIOP) != null) {
                    tab("KFMIOP")
                    proof.assertShows("KFMIOP after a restart", table(CalibrationMapSlot.KFMIOP).z, finished, cells("kfmiop-output"))
                }
                if (projectFixture!!.findMap(CalibrationMapSlot.KFMIRL) != null && projectFixture!!.findMap(CalibrationMapSlot.KFMIOP) != null) {
                    tab("KFMIRL")
                    awaitApp(table(CalibrationMapSlot.KFMIRL), finished) { projectFixture!!.findMap(CalibrationMapSlot.KFMIRL)?.second }
                }
                listOf(CalibrationMapSlot.KRKTE_PFI, CalibrationMapSlot.KRKTE).firstOrNull { projectFixture!!.findMap(it) != null }?.let { slot ->
                    tab("FUELING")
                    if (med17) {
                        showInjectorsView("port")
                        assertBandBefore("med17-port-write-band", proof.slots("KRKATEPFI", "Gasoline").firstOrNull() ?: table(slot), finished)
                    } else if (pair.platform == "Motronic") {
                        assertFgat0Shown(finished)
                    } else {
                        assertEquals(table(slot).z.values(finished)[0][0], krkteBinNumber()!!, 5.1e-7, "$name: ${table(slot).name} after a restart")
                    }
                }
                if (pair.platform == "ME7" || med17) for (slot in CalibrationMapSlot.entries) if (projectFixture!!.findMap(slot) != null) awaitApp(table(slot), finished) { projectFixture!!.findMap(slot)?.second }
            }
        }

        // ── reading and pressing ──────────────────────────────────────────

        /**
         * The table of a map Signal Chain names. KFURL and KFPRG can be offered without a pick in Setup: then the
         * listing in the ECU's own scale, not the one for a doubled sensor, whose counts are smaller for KFURL and larger for KFPRG.
         */
        private fun offeredTable(key: String): RawXdf.Table {
            val slot = CalibrationMapSlot.valueOf(key.uppercase())
            if (projectFixture!!.findMap(slot) != null || slot.name !in setOf("KFURL", "KFPRG")) return table(slot)
            val listed = proof.xdf.tables.filter { it.name == slot.name }
            return (if (slot.name == "KFURL") listed.maxByOrNull { it.z.oneCount(stock) } else listed.minByOrNull { it.z.oneCount(stock) }) ?: fail("$name: Signal Chain names a ${slot.name} the definition does not have")
        }

        /** KFLDRL's or KFLDIMX's copy for low valve lift, where this car's definition has one. */
        private fun lowLift(map: String): RawXdf.Table? = mapOf("KFLDRL" to "KFLDRLAVS", "KFLDIMX" to "KFLDIAVSMX")[map]
            ?.let { copy -> proof.xdf.tables.firstOrNull { it.symbol == copy } }

        /** The table of the definition's own text at the address the app reads for [slot]. */
        /** The other maps the MAF page's one write may move beside MLHFM, where this car's definition has them. */
        private fun mafCompanions(): List<RawXdf.Table> =
            listOf("KFKHFM", "KFMLDMX", "MLMAX").mapNotNull { name -> proof.xdf.tables.firstOrNull { it.name == name } }

        private fun assertLimitsNotLowered(before: ByteArray, after: ByteArray) =
            mafCompanions().filter { it.name != "KFKHFM" }.forEach { limit ->
                limit.z.values(before).flatten().zip(limit.z.values(after).flatten()).forEach { (old, new) ->
                    assertTrue(new >= old, "$name: the MAF write lowered ${limit.name} from $old to $new")
                }
            }

        private fun table(slot: CalibrationMapSlot): RawXdf.Table {
            val def = projectFixture!!.findMap(slot)?.first ?: fail("$name: no map for $slot")
            // The 2017 and 2019 ME7 definitions list some maps twice at one address, in two scales: the listing the app reads.
            val listed = proof.xdf.tables.filter { !pair.isKp && it.title == def.tableName && it.z.address == def.zAxis.address }
            return (listed.firstOrNull { it.z.equation == def.zAxis.equation } ?: proof.table(def.tableName, def.zAxis.address)).also { proof.assertIs(slot.name, it) }
        }

        private fun SkikoComposeUiTest.tab(id: String) {
            val family = projectFixture!!.openCar!!.family
            val workflow = ecu.registry.EcuModules.forPlatform(family).workflow
            val names = workflow.nomenclature
            when (id) {
                "FUELING" -> openStep(CalibrationStepId.INJECTORS)
                "FUEL_TRIM" -> openStep(CalibrationStepId.FUEL_TRIM)
                "CLOSED_LOOP" -> openStep(CalibrationStepId.MAF)
                "OPEN_LOOP" -> openStep(CalibrationStepId.MAF)
                "LAMBDA_TARGET" -> openStep(CalibrationStepId.LAMBDA_TARGET)
                "PLSOL" -> openStep(CalibrationStepId.BOOST_REQUEST)
                "KFMIOP" -> openStep(CalibrationStepId.TORQUE_TIMING, names.kfmiopLabel)
                "KFMIRL" -> openStep(CalibrationStepId.TORQUE_TIMING, names.kfmirlLabel)
                "KFZWOP" -> openStep(CalibrationStepId.TORQUE_TIMING, names.kfzwopLabel)
                "KFZW" -> openStep(CalibrationStepId.TORQUE_TIMING, "KFZW")
                "KFVPDKSD" -> openStep(CalibrationStepId.THROTTLE_HANDOFF)
                "WDKUGDN" -> openStep(CalibrationStepId.ALPHA_N)
                "LDRPID" -> openStep(CalibrationStepId.BOOST_CONTROL)
                "INTAKE_TEMP" -> openStep(CalibrationStepId.INTAKE_TEMP)
                "MAP_SENSOR" -> openStep(CalibrationStepId.MAP_SENSOR)
                "LIMIT_MAPS" -> openLimitMaps()
                else -> fail("Unknown tab id: $id")
            }
        }

        private fun SkikoComposeUiTest.ticked(tag: String): Boolean =
            onNodeWithTag(tag).fetchSemanticsNode().config.getOrNull(SemanticsProperties.ToggleableState) == androidx.compose.ui.state.ToggleableState.On

        /** Until the app has read the draft again and holds what the BIN holds. */
        private fun SkikoComposeUiTest.awaitApp(slot: CalibrationMapSlot) = awaitApp(table(slot)) { projectFixture!!.findMap(slot)?.second }

        private fun SkikoComposeUiTest.awaitApp(table: RawXdf.Table, now: ByteArray = bin(), map: () -> Map3d?) {
            val z = table.z
            waitUntil("$name: the app reads ${table.name} again", timeoutMillis = WAIT_MS) {
                val shown = map()?.zAxis?.flatMap { it.asList() }?.sorted() ?: return@waitUntil false
                val stored = z.values(now).flatten().sorted()
                shown.size == stored.size && shown.indices.all { abs(shown[it] - stored[it]) < 1e-3 + z.oneCount(now) * 0.01 + (if (pair.isKp) abs(stored[it]) * 1e-4 else 0.0) } // a KP holds six decimals of a scale
            }
            waitForIdle()
        }

        /** MxT has no Signal Chain and no simulator for Motronic: there the UI must say so. Every other family has both. */
        private fun SkikoComposeUiTest.offers(section: String): Boolean {
            val on = onAllNodes(hasTestTag("rail-sub-$section") and isEnabled()).fetchSemanticsNodes().isNotEmpty()
            assertEquals(pair.platform != "Motronic", on, "$name: whether the menu offers $section")
            return on
        }

        private fun SkikoComposeUiTest.offersSignalChain(): Boolean {
            openSection("Boost")
            val on = onAllNodes(hasTestTag("step-SIGNAL_CHAIN")).fetchSemanticsNodes().isNotEmpty()
            assertEquals(pair.platform != "Motronic", on, "$name: whether Boost offers Signal Chain")
            return on
        }

        /** Presses Write and confirms; returns the other maps the dialog said it would also move. */
        private fun SkikoComposeUiTest.write(button: String, status: String): List<String> {
            assertTrue(onAllNodes(hasTestTag(button) and isEnabled()).fetchSemanticsNodes().isNotEmpty(), "$name: $button is off: ${textUnder(status)}")
            click(button)
            val listed = confirmWrite()
            awaitWritten(status)
            return listed
        }

        /** The one write of the Torque & Timing page; returns the other maps the dialog said it would also move. */
        private fun SkikoComposeUiTest.writeTorquePage(): List<String> {
            clickPageWrite()
            val listed = confirmWrite()
            awaitPageWriteStatus()
            assertEquals("Written successfully", pageStatus(), "$name: write status")
            // The file is what the page shows now: no pill offers another write.
            for (pill in listOf("kfmiop", "kfmirl", "kfzwop", "kfzwop2", "kfzw", "kfzw2")) {
                val tag = "torque-timing-pill-$pill"
                if (!exists(tag)) continue
                press(tag)
                waitUntil("$name: after the write, $pill offers no other", timeoutMillis = WAIT_MS) {
                    onAllNodes(pageWriteMatcher and isEnabled()).fetchSemanticsNodes().isEmpty()
                }
            }
            return listed
        }

        /** As [write], for a page whose only tag is on the write band around its button. */
        private fun SkikoComposeUiTest.writeBand(band: String, status: String) {
            assertTrue(onAllNodes(bandWriteButton(band) and isEnabled()).fetchSemanticsNodes().isNotEmpty(), "$name: the write of $band is off: ${textUnder(band)}")
            clickBandWrite(band)
            confirmWrite()
            awaitWritten(status)
        }

        private fun SkikoComposeUiTest.confirmWrite(): List<String> {
            val yes = hasTestTag("write-confirm-yes") or ((hasText("Yes") or hasText("Write anyway")) and hasClickAction())
            waitUntil("$name: the write asks to confirm", timeoutMillis = DIALOG_MS) { onAllNodes(yes).fetchSemanticsNodes().isNotEmpty() }
            val listed = if (exists("shared-axis-affected-list")) listedSharers() else emptyList()
            onAllNodes(yes)[0].performClick()
            waitForIdle()
            return listed
        }

        private fun SkikoComposeUiTest.awaitWritten(status: String, word: String = "Written successfully") {
            waitUntil(timeoutMillis = WAIT_MS) { textUnder(status).isNotBlank() }
            assertTrue(word in textUnder(status), "$name: $status reads '${textUnder(status)}'")
        }

        /** Brings the control into view first: a click on something below the fold lands nowhere. */
        private fun SkikoComposeUiTest.press(tag: String) {
            runCatching { onNodeWithTag(tag).performScrollTo() }
            waitForIdle()
            assertTrue(onAllNodes(hasTestTag(tag) and isEnabled()).fetchSemanticsNodes().isNotEmpty(), "$name: $tag is off")
            onNodeWithTag(tag).performClick()
            waitForIdle()
        }

        private fun SkikoComposeUiTest.clickText(label: String, startsWith: Boolean) {
            val node = onAllNodes(SemanticsMatcher("a button '$label'") { n ->
                n.config.getOrNull(SemanticsProperties.Text)?.any { if (startsWith) it.text.startsWith(label) else it.text == label } == true
            } and hasClickAction())[0]
            runCatching { node.performScrollTo() }
            node.performClick()
            waitForIdle()
        }

        private fun SkikoComposeUiTest.idle(): Boolean =
            onAllNodes(SemanticsMatcher("something loading") { n ->
                n.config.getOrNull(SemanticsProperties.ProgressBarRangeInfo) != null && SemanticsActions.SetProgress !in n.config
            }, useUnmergedTree = true).fetchSemanticsNodes().isEmpty()

        /** The session's logs on the open tool: imported once, the other tools read them from the revision. */
        private fun SkikoComposeUiTest.useLogs() {
            if (!imported) importOnTool(chooser, logs)
            imported = true
            // LDRPID goes on to say how many rows it read: "2 logs from Rev. 0 · 1,488 WOT rows".
            val listed = if (logs.size == 1) "1 log from Rev. 0" else "${logs.size} logs from Rev. 0"
            // The open-loop step leaves a log of its own in the revision; the tuner picks the others under Change logs.
            waitUntil("$name: the tool says which logs it reads", timeoutMillis = LOGS_MS) { toolLogsLabel()?.contains(" from Rev. 0") == true && idle() }
            val count = toolLogsLabel()!!.substringBefore(' ').toInt()
            if (count > logs.size) with(RevisionLogsInteractions) { keepOnly(*logs.map { it.name }.toTypedArray()) }
            waitUntil("$name: the tool lists the logs", timeoutMillis = LOGS_MS) { toolLogsLabel()?.substringBefore(" · ") == listed }
        }

        /** The text field on the same line as "[label]:". */
        private fun SkikoComposeUiTest.fieldBeside(label: String): SemanticsNodeInteraction {
            val line = onAllNodes(hasText("$label:") or hasText(label), useUnmergedTree = true).fetchSemanticsNodes().firstOrNull()?.positionOnScreen()
                ?: fail("$name: no '$label' on screen")
            val fields = onAllNodes(hasSetTextAction()).fetchSemanticsNodes()
            val i = fields.indices.filter { fields[it].positionOnScreen().x > line.x }.minByOrNull { abs(fields[it].positionOnScreen().y - line.y) }
                ?: fail("$name: no field beside '$label'")
            return onAllNodes(hasSetTextAction())[i]
        }

        private fun SemanticsNode.positionOnScreen() = positionInRoot

        private fun valueOf(field: SemanticsNodeInteraction): String = field.fetchSemanticsNode().config[SemanticsProperties.EditableText].text

        private fun number(text: String): Double =
            Regex("[-+]?\\d+(?:\\.\\d+)?").find(text.replace(",", ""))?.value?.toDouble() ?: fail("$name: '$text' is not a number")

        /** What [match]'s first group reads in the test tags on screen. */
        private fun SkikoComposeUiTest.tagsOf(match: Regex): List<String> =
            onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsProperties.TestTag), useUnmergedTree = true).fetchSemanticsNodes()
                .mapNotNull { n -> match.matchEntire(n.config[SemanticsProperties.TestTag])?.groupValues?.get(1) }.distinct()

        private fun SkikoComposeUiTest.byTag(match: Regex): Map<Pair<Int, Int>, String> {
            val found = HashMap<Pair<Int, Int>, String>()
            fun own(n: SemanticsNode): String = n.config.getOrNull(SemanticsProperties.Text)?.joinToString("") { it.text }.orEmpty() +
                n.config.getOrNull(SemanticsProperties.EditableText)?.text.orEmpty()
            fun all(n: SemanticsNode): String = own(n) + n.children.joinToString("") { all(it) }
            fun walk(n: SemanticsNode) {
                n.config.getOrNull(SemanticsProperties.TestTag)?.let(match::matchEntire)?.let { m -> found[m.groupValues[1].toInt() to m.groupValues[2].toInt()] = all(n) }
                n.children.forEach(::walk)
            }
            onAllNodes(isRoot(), useUnmergedTree = true).fetchSemanticsNodes().forEach(::walk)
            return found
        }

        /** Every cell of the table under [prefix], as written on screen. */
        private fun SkikoComposeUiTest.cells(prefix: String): List<List<String>> {
            val found = byTag(Regex("${Regex.escape(prefix)}-cell-(\\d+)-(\\d+)"))
            if (found.isEmpty()) fail("$name: no table '$prefix' on screen")
            return List(found.keys.maxOf { it.first } + 1) { r -> List(found.keys.maxOf { it.second } + 1) { c -> found[r to c] ?: fail("$name: no cell $prefix[$r][$c]") } }
        }

        private fun SkikoComposeUiTest.axis(prefix: String): List<String> {
            val found = byTag(Regex("${Regex.escape(prefix)}_cell_(\\d+)_(\\d+)"))
            if (found.isEmpty()) fail("$name: no axis '$prefix' on screen")
            return List(found.size) { found[0 to it] ?: fail("$name: no breakpoint $prefix[$it]") }
        }

        /** Types [value] into a table cell. The headers are scrolled to: scrolling to a cell of a table that moves both ways never ends. */
        private fun SkikoComposeUiTest.typeCell(prefix: String, r: Int, c: Int, value: String) {
            runCatching { onNodeWithTag("$prefix-y-$r").performScrollTo() }
            runCatching { onNodeWithTag("$prefix-x-$c").performScrollTo() }
            waitForIdle()
            editCell("$prefix-cell-$r-$c", value)
        }

        /** The candidate's curve on [chart] lies above the base's for a "more" tune and below it for a "less" one, on average over the pull. */
        /**
         * The load limit over engine speed that no tuning tab changes, from the BIN: MED9's LDRXN, or MED17's KFRLXTSRN
         * (only the big definitions have it) at the 25 °C intake air the Simulator starts with.
         */
        private fun loadLimit(): List<Pair<Double, Double>>? {
            val b = bin()
            if (pair.platform == "MED9") return proof.xdf.tables.firstOrNull { "LDXRN" in it.title }?.let { t -> t.speedAxis(b).values(b).flatten().zip(t.z.values(b).flatten()) }
            val t = proof.xdf.tables.firstOrNull { med17 && it.name.endsWith("KFRLXTSRN") } ?: return null
            val air = t.otherAxis(b).values(b).flatten()
            val i = air.indexOfLast { it <= 25 }.coerceIn(0, air.size - 2)
            val rows = t.z.values(b).let { v -> if (t.speedAxis(b) === t.y) List(air.size) { c -> v.map { it[c] } } else v }
            return t.speedAxis(b).values(b).flatten().mapIndexed { n, rpm -> rpm to rows[i][n] + (rows[i + 1][n] - rows[i][n]) * (25 - air[i]) / (air[i + 1] - air[i]) }
        }

        private fun SkikoComposeUiTest.follows(chart: String, base: String, candidate: String, what: String, calibrated: Boolean) {
            val curves = HashMap<String, List<Pair<Double, Double>>>()
            fun walk(n: SemanticsNode) {
                n.config.getOrNull(ChartSeriesKey)?.forEach { curves[it.name] = it.points }
                n.children.forEach(::walk)
            }
            for (tag in setOf(chart, "sim-chart-load", "sim-chart-wgdc")) if (exists(tag)) onAllNodesWithTag(tag, useUnmergedTree = true).fetchSemanticsNodes().forEach(::walk)
            fun curve(start: String) = curves.entries.singleOrNull { it.key.startsWith(start) }?.value?.takeIf { it.size >= 5 }?.sortedBy { it.first }
                ?: fail("$name: $chart draws no '$start' curve, only ${curves.mapValues { it.value.size }}")
            val stock = curve(base); val tuned = curve(candidate)
            if (exists("sim-chart-load")) request = curve("Candidate rlsol") // the dyno page does not draw it again
            if (!calibrated && chart == "sim-chart-boost") unfitted = tuned
            fun List<Pair<Double, Double>>.at(rpm: Double): Double {
                val i = indexOfLast { it.first <= rpm }.coerceIn(0, size - 2)
                val (a, b) = this[i] to this[i + 1]
                return if (b.first == a.first) a.second else a.second + (b.second - a.second) * ((rpm - a.first) / (b.first - a.first)).coerceIn(0.0, 1.0)
            }
            val speeds = generateSequence(maxOf(stock.first().first, tuned.first().first)) { it + 50 }.takeWhile { it <= minOf(stock.last().first, tuned.last().first) }.toList()
            val before = speeds.map { stock.at(it) }.average(); val after = speeds.map { tuned.at(it) }.average()
            if (med17 && tune == Tune.LESS && chart == "sim-chart-boost" && !calibrated) {
                val baseDemand = Med17RawTorqueRequest(xdf, this@Drive.stock)
                val tunedDemand = Med17RawTorqueRequest(xdf, bin())
                assertTrue(request.all { it.second <= tunedDemand.maximum + 0.05 }, "MED17 simulated request exceeds the stored Max Load")
                assertTrue(oracle.med17PullConditions().all { (rpm, gear) -> tunedDemand.at(rpm, gear) < baseDemand.at(rpm, gear) },
                    "MED17 detune must lower the decoded full-pedal request over the logged pull")
            }
            if (!proof.changesBoost) { // the definition holds none of the maps the simulator takes boost and load from
                assertEquals(before, after, 1e-9, "$name: $what with the same boost maps")
                return
            }
            // Where an ME7 car's turbo makes more than the tune asks for with the wastegate open (0 % duty), no BIN brings boost to its
            // target. That is most of the pull when a stock BIN meets the logs of a tuned car: boost must then not go the wrong way,
            // while load and power, which the closing throttle holds at the request, still have to follow the tune.
            val open = if (pair.platform != "ME7" || chart != "sim-chart-boost") emptySet() else {
                val duty = curve("Candidate WGDC"); val target = curve("Candidate Target")
                speeds.filter { duty.at(it) < 0.5 && tuned.at(it) > target.at(it) }.toSet()
            }
            val outOfReach = open.size > speeds.size / 2
            // A staged tune can ask for the load ceiling at every speed already: more than all the turbo gives there is nothing.
            // MxT has no screen for MED9's own load limit (LDRXN), so more boost there ends at the limit in the BIN.
            val capped = pair.platform == "MED9" || "OTS" in pair.label
            val ceiling = request.maxOf { it.second }
            val limit = loadLimit()
            val atCeiling = capped && tune == Tune.MORE && request.count { (rpm, load) -> load > minOf(limit?.at(rpm) ?: ceiling, ceiling) - 0.5 } > 0.8 * request.size
            // At the ceiling nothing can rise, and a KFZW stretched to a new load axis loses its rounding: a degree costs about 1 % of power.
            val slack = if ("power" in what) 0.01 else 0.0005
            // Fitted boost control moves a staged MED17 tune's overshoot along the pull: up to 0.8 % of boost, 0.6 % of load, 1.2 % of power.
            val ceilingSlack = if (!med17) slack else if ("power" in what) 0.015 else 0.01
            // The file's own load limit can stay below the lowered Max Load and still decide the request at most speeds.
            val held = "OTS" in pair.label && tune == Tune.LESS && limit != null &&
                request.count { (rpm, load) -> abs(load - limit.at(rpm)) < 0.5 } > 0.8 * request.size
            if (atCeiling) assertTrue(after >= before * (1 - ceilingSlack), "$name: $what must not go down: $before -> $after")
            else if (outOfReach) assertTrue((after / before - 1) * tune.sign > -slack, "$name: $what must not go ${if (tune.sign > 0) "down" else "up"}: $before -> $after")
            else if (held && !calibrated) {
                val fileLimit = checkNotNull(limit)
                if (request.any { (rpm, load) -> load < fileLimit.at(rpm) - 0.5 }) {
                    assertTrue(after < before, "$name: $what must go down where lowered Max Load decides: $before -> $after")
                } else {
                    assertTrue(after <= before, "$name: $what must not go up: $before -> $after")
                }
            }
            // Fitted boost control brings a car up to its target where the BIN's fell short; a wastegate at 0 % duty makes no less boost either.
            else if (calibrated && tune == Tune.LESS) assertTrue(after <= before * 1.02, "$name: $what must not go up: $before -> $after")
            else assertTrue((after / before - 1) * tune.sign > 0.005, "$name: $what must go ${if (tune.sign > 0) "up" else "down"} by more than 0.5 %: $before -> $after")
            if (calibrated && chart == "sim-chart-boost") {
                val target = curve("Candidate Target")
                val judged = speeds.filter { it !in open }
                // All three against the finished tune's target: Signal Chain moves the request a little after the first simulation.
                val (was, without, now) = listOf(stock, checkNotNull(unfitted) { "$name: the tune was not simulated before Boost Control" }, tuned)
                    .map { boost -> judged.map { abs(boost.at(it) - target.at(it)) }.average() }
                val (imx, drl) = table(CalibrationMapSlot.KFLDIMX) to table(CalibrationMapSlot.KFLDRL)
                val beyond = judged.count { !oracle.reaches(imx, drl, this@Drive.stock, it, target.at(it)) }
                println("    FITTED $name: from the target $was -> $now mbar, $without before the fit; the logs do not reach $beyond of ${judged.size} speeds")
                // Below the boost the logs held, KFLDIMX keeps the BIN's duty: a tune that asks for so little on most of the pull
                // ends where that duty takes it. It may miss by more than the BIN did only if the fit still brought it nearer.
                assertTrue(now < was + 10.0 || beyond > judged.size / 2 && now < without,
                    "$name: the finished tune misses its boost target by $now mbar on average, the BIN before it by $was, the tune before the fit by $without; the logs do not reach $beyond of ${judged.size} speeds")
                proof.saw("Simulator", "Distance from the boost target (mbar)", was, now)
            }
            proof.saw("Simulator", what, before, after)
        }
    }
}

// The sessions of a shard are dealt to three classes: Gradle gives each class a process of its own.

@RealCars.Part(1)
class RealCarTune1Test : RealCarTuneTest()

@RealCars.Part(2)
class RealCarTune2Test : RealCarTuneTest()

@RealCars.Part(3)
class RealCarTune3Test : RealCarTuneTest()

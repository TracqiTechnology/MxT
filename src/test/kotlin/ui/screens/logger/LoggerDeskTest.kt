package ui.screens.logger

import data.logger.LoggerMode
import data.model.EcuPlatform
import data.parser.a2l.EcuEntry
import data.parser.ecu.EcuFile
import data.project.Car
import data.project.CarContext
import data.project.Revision
import data.sniffer.SignatureDatabase
import data.sniffer.SniffResult
import data.sniffer.SnifferState
import di.FakeAppProjectRepository
import di.FakeLoggerGateway
import di.FakeLoggerManager
import di.MxTKoin
import di.TestDispatcherProvider
import di.fakeMxTModule
import domain.port.A2lToolsGateway
import domain.port.AppProjectRepository
import domain.port.RamSnifferGateway
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.io.TempDir
import org.koin.core.KoinApplication
import org.koin.core.parameter.parametersOf
import org.koin.core.scope.Scope
import org.koin.dsl.module
import support.OldStyleA2l
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** What the Logger keeps for its car while its page is closed, and which of two answers wins. */
@OptIn(ExperimentalCoroutinesApi::class)
class LoggerDeskTest {

    @TempDir
    lateinit var dir: File

    private fun revision(number: Int, onTheCar: Boolean) = Revision(
        number = number, name = "Tune $number", binFileName = "R$number.bin", sourceFileName = "tune$number.bin",
        onTheCar = onTheCar, createdAt = "2026-01-01T00:00:00Z",
    )

    private val car = Car(
        id = "car-551", customerId = "c", name = "S4", family = EcuPlatform.ME7,
        revisions = listOf(revision(0, false), revision(1, true)), createdAt = "2026-01-01T00:00:00Z",
    )

    /** Builds wait until the test completes them, so their order of completion is the test's. */
    private class FakeSniffer : RamSnifferGateway {
        override val state = MutableStateFlow(SnifferState())
        val builds = mutableMapOf<String, CompletableDeferred<SignatureDatabase>>()
        val scanned = mutableListOf<File>()
        var results: List<SniffResult> = emptyList()
        var exportFails = false
        var exported: List<String>? = null

        private suspend fun build(ref: File) = builds.getOrPut(ref.name) { CompletableDeferred() }.await()
        override suspend fun buildFromDamos(ref: File, bin: File, platform: EcuPlatform) = build(ref)
        override suspend fun buildFromEcu(ref: File, bin: File, platform: EcuPlatform) = build(ref)
        override suspend fun buildFromA2l(ref: File, bin: File, platform: EcuPlatform) = build(ref)
        override suspend fun sniff(targetBin: File, db: SignatureDatabase): List<SniffResult> {
            scanned += targetBin
            return results
        }

        override fun exportToEcuAndCfg(
            results: List<SniffResult>, db: SignatureDatabase, ecuFile: File,
            partNumber: String, swNumber: String, engineId: String,
        ): Pair<Int, File> {
            if (exportFails) error("disk full")
            exported = results.map { it.variableName }
            return results.size to File(ecuFile.parentFile, "${ecuFile.nameWithoutExtension}_basic.cfg")
        }
    }

    private fun database(id: String) = SignatureDatabase(EcuPlatform.ME7, id, emptyMap(), emptyMap())

    private fun result(name: String, confidence: Double) = SniffResult(name, 0x380000L, confidence, 4, 4, emptyMap())

    private class Rig(val koin: KoinApplication, val sniffer: FakeSniffer, val gateway: FakeLoggerGateway, val ctx: CarContext) {
        fun openCar(): Scope = MxTKoin.openCarScope(koin.koin, ctx, "desk-test").first
        fun vm(scope: Scope) = scope.get<LoggerViewModel> { parametersOf(ctx) }
        fun desk(scope: Scope) = scope.get<LoggerDesk> { parametersOf(ctx) }
    }

    private fun TestScope.rig(gateway: FakeLoggerGateway = FakeLoggerGateway(initialCar = car), a2l: A2lToolsGateway? = null): Rig {
        val sniffer = FakeSniffer()
        val bins = File(dir, "bins").apply { mkdirs() }
        car.revisions.forEach { File(bins, it.binFileName).writeBytes(byteArrayOf(1)) }
        val projects = object : AppProjectRepository by FakeAppProjectRepository(car) {
            override fun revisionBin(carId: String, revisionNumber: Int) = File(bins, "R$revisionNumber.bin")
        }
        val koin = MxTKoin.createApplication(
            listOfNotNull(
                fakeMxTModule(
                    dispatchers = TestDispatcherProvider(StandardTestDispatcher(testScheduler)),
                    loggerGateway = gateway,
                    projects = projects,
                ),
                module { single<RamSnifferGateway> { sniffer } },
                a2l?.let { fake -> module { single<A2lToolsGateway> { fake } } },
            ),
        )
        return Rig(koin, sniffer, gateway, CarContext.forCar(car))
    }

    private fun a2lFile(name: String, text: String) = File(dir, name).apply { writeText(text) }

    @Test
    fun `an A2L with measurements and no address MxT reads says so, and one with none says nothing`() = runTest {
        val rig = rig()
        try {
            val scope = rig.openCar()
            val desk = rig.desk(scope)
            desk.chooseA2l(a2lFile("blocks.a2l", OldStyleA2l.noReadableAddress))
            advanceUntilIdle()
            assertEquals("No addresses MxT can read", desk.a2l.value.error)
            assertTrue(desk.a2l.value.entries.isEmpty())

            desk.chooseA2l(a2lFile("empty.a2l", OldStyleA2l.noMeasurements))
            advanceUntilIdle()
            assertNull(desk.a2l.value.error)

            desk.chooseA2l(a2lFile("line.a2l", OldStyleA2l.lineForm))
            advanceUntilIdle()
            assertNull(desk.a2l.value.error)
            assertEquals(listOf("ext_word" to 0x381234L), desk.a2l.value.entries.map { it.name to it.address })
            scope.close()
        } finally {
            rig.koin.close()
        }
    }

    @Test
    fun `an A2L reference with no address MxT reads is not built, and says why`() = runTest {
        val rig = rig()
        try {
            val scope = rig.openCar()
            val desk = rig.desk(scope)
            desk.chooseReferenceBin(File(dir, "stock.bin"))
            desk.chooseReference(a2lFile("blocks.a2l", OldStyleA2l.noReadableAddress))
            advanceUntilIdle()
            assertEquals("No addresses MxT can read", desk.snifferWork.value.error)
            assertFalse(desk.snifferWork.value.building)
            assertTrue(rig.sniffer.builds.isEmpty(), "built ${rig.sniffer.builds.keys}")

            desk.chooseReference(a2lFile("line.a2l", OldStyleA2l.lineForm))
            advanceUntilIdle()
            assertEquals(setOf("line.a2l"), rig.sniffer.builds.keys)
            assertNull(desk.snifferWork.value.error)
            scope.close()
        } finally {
            rig.koin.close()
        }
    }

    @Test
    fun `an A2L still being read when another reference was chosen says nothing`() = runTest {
        val rig = rig()
        try {
            val scope = rig.openCar()
            val desk = rig.desk(scope)
            desk.chooseReferenceBin(File(dir, "stock.bin"))
            desk.chooseReference(a2lFile("blocks.a2l", OldStyleA2l.noReadableAddress))
            desk.chooseReference(a2lFile("line.a2l", OldStyleA2l.lineForm))
            advanceUntilIdle()

            assertEquals(setOf("line.a2l"), rig.sniffer.builds.keys)
            assertNull(desk.snifferWork.value.error)
            scope.close()
        } finally {
            rig.koin.close()
        }
    }

    @Test
    fun `the next view model of the same car finds the mode, the files and the place as they were left`() = runTest {
        val ecu = File(dir, "551M.ecu").apply { writeText("") }
        val parsed = EcuFile("1.0", "SLOW-0x01", "HM0", 56000, "", "0002", "8D0907551M", "", "2.7T", emptyMap())
        val rig = rig(FakeLoggerGateway(initialCar = car).apply { ecuFiles[ecu.name] = parsed })
        try {
            val scope = rig.openCar()
            val first = rig.vm(scope)
            first.bindContext(EcuPlatform.ME7, null)
            first.selectLoggerMode(LoggerMode.NATIVE_KWP2000)
            first.setComPort("/dev/cu.kline")
            first.setEcuFile(ecu.absolutePath)
            first.setSelectedVariableNames(setOf("nmot", "rl_w"))
            first.openFrame(1)
            first.showVariablesPage(VariablesPage.SNIFFER)
            advanceUntilIdle()
            val parsedByFirst = first.uiState.value.parsedEcuFile
            first.close()

            val second = rig.vm(scope)
            second.bindContext(EcuPlatform.ME7, null)
            advanceUntilIdle()
            val state = second.uiState.value
            assertEquals(LoggerMode.NATIVE_KWP2000, state.loggerMode)
            assertEquals("/dev/cu.kline", state.comPort)
            assertEquals(ecu.absolutePath, state.ecuFile)
            assertEquals(parsedByFirst, state.parsedEcuFile)
            assertEquals(setOf("nmot", "rl_w"), state.selectedVariableNames)
            assertTrue(state.showFrame)
            assertEquals(1, state.selectedTab)
            assertEquals(VariablesPage.SNIFFER, state.variablesPage)
            second.close()
            scope.close()

            val otherCar = rig.openCar()
            val fresh = rig.vm(otherCar)
            fresh.bindContext(EcuPlatform.ME7, null)
            advanceUntilIdle()
            assertEquals(LoggerMode.ME7LOGGER_EXE, fresh.uiState.value.loggerMode)
            assertEquals("", fresh.uiState.value.ecuFile)
            assertTrue(!fresh.uiState.value.showFrame)
            fresh.close()
            otherCar.close()
        } finally {
            rig.koin.close()
        }
    }

    @Test
    fun `signatures of a reference the user has replaced are dropped when they finish late`() = runTest {
        val rig = rig()
        try {
            val scope = rig.openCar()
            val desk = rig.desk(scope)
            desk.chooseReferenceBin(File(dir, "stock.bin"))
            desk.chooseReference(File(dir, "slow.dam"))
            advanceUntilIdle()
            desk.chooseReference(a2lFile("quick.a2l", OldStyleA2l.lineForm))
            advanceUntilIdle()
            rig.sniffer.builds.getValue("quick.a2l").complete(database("quick"))
            advanceUntilIdle()
            rig.sniffer.builds.getValue("slow.dam").complete(database("slow"))
            advanceUntilIdle()

            val state = desk.snifferWork.value
            assertEquals("quick", state.database?.referenceId)
            assertTrue(!state.building)
            // The scan ran once, on the BIN of the revision on the car.
            assertEquals(listOf("R1.bin"), rig.sniffer.scanned.map { it.name })
            assertEquals(1, state.scanned)
            scope.close()
        } finally {
            rig.koin.close()
        }
    }

    @Test
    fun `choosing another target scans that revision's BIN, and a missing one says so and scans nothing`() = runTest {
        val rig = rig()
        try {
            val scope = rig.openCar()
            val desk = rig.desk(scope)
            desk.chooseReference(File(dir, "ref.ecu"))
            desk.chooseReferenceBin(File(dir, "stock.bin"))
            advanceUntilIdle()
            rig.sniffer.builds.getValue("ref.ecu").complete(database("ref"))
            advanceUntilIdle()
            desk.chooseTarget(0)
            advanceUntilIdle()
            assertEquals(listOf("R1.bin", "R0.bin"), rig.sniffer.scanned.map { it.name })

            File(dir, "bins/R1.bin").delete()
            desk.chooseTarget(1)
            advanceUntilIdle()
            assertEquals("The BIN of Rev. 1 is missing", desk.snifferWork.value.error)
            assertNull(desk.snifferWork.value.results)
            assertEquals(2, rig.sniffer.scanned.size)
            scope.close()
        } finally {
            rig.koin.close()
        }
    }

    @Test
    fun `only the addresses at or above the chosen confidence are saved, and a failed save hands nothing over`() = runTest {
        val rig = rig()
        try {
            val scope = rig.openCar()
            val desk = rig.desk(scope)
            rig.sniffer.results = listOf(
                result("nmot", 0.996), result("wdkba", 0.91), result("zwout", 0.843), result("tans", 0.729), result("mshfm_w", 0.55),
            )
            desk.chooseReference(File(dir, "ref.dam"))
            desk.chooseReferenceBin(File(dir, "stock.bin"))
            advanceUntilIdle()
            rig.sniffer.builds.getValue("ref.dam").complete(database("ref"))
            advanceUntilIdle()

            assertEquals(2, desk.snifferWork.value.kept.size, "Over 90 % is the default")
            desk.editSniffer { it.copy(confidence = SnifferConfidence.OVER_60) }
            assertEquals(4, desk.snifferWork.value.kept.size)
            desk.editSniffer { it.copy(confidence = SnifferConfidence.ALL) }
            assertEquals(5, desk.snifferWork.value.kept.size)
            desk.editSniffer { it.copy(confidence = SnifferConfidence.OVER_90) }

            rig.sniffer.exportFails = true
            desk.saveSniffed(File(dir, "out.ecu"), "8D0907551M", "0002", "2.7T")
            advanceUntilIdle()
            assertEquals("Export failed: disk full", desk.snifferWork.value.error)
            assertNull(desk.handoff.value)

            rig.sniffer.exportFails = false
            desk.saveSniffed(File(dir, "out.ecu"), "8D0907551M", "0002", "2.7T")
            advanceUntilIdle()
            assertEquals(listOf("nmot", "wdkba"), rig.sniffer.exported)
            assertEquals(File(dir, "out.ecu"), assertNotNull(desk.handoff.value).ecu)
            assertNull(desk.snifferWork.value.error)
            scope.close()
        } finally {
            rig.koin.close()
        }
    }

    @Test
    fun `a manually unticked Standard UDS bank companion stays off through car updates and reopening`() = runTest {
        val med17 = car.copy(family = EcuPlatform.MED17)
        val gateway = FakeLoggerGateway(initialCar = med17)
        val rig = rig(gateway)
        try {
            val scope = rig.openCar()
            val before = rig.vm(scope)
            before.bindContext(EcuPlatform.MED17, null)
            advanceUntilIdle()
            val initial = before.uiState.value.selectedStandardDidNames
            assertTrue(setOf("stft_pct", "stft_b2_pct", "ltft_pct", "ltft_b2_pct").all { it in initial })
            assertFalse("tmot" in initial, "temperature not read by these steps is not added")

            val edited = initial - "stft_b2_pct"
            before.setSelectedStandardDidNames(edited)
            gateway.setOpenCar(med17.copy(name = "Renamed"))
            advanceUntilIdle()
            assertEquals(edited, before.uiState.value.selectedStandardDidNames)
            before.close()

            val after = rig.vm(scope)
            after.bindContext(EcuPlatform.MED17, null)
            advanceUntilIdle()
            assertEquals(edited, after.uiState.value.selectedStandardDidNames)
            after.applyStepVariables()
            assertEquals(initial, after.uiState.value.selectedStandardDidNames)
            after.close()
            scope.close()
        } finally {
            rig.koin.close()
        }
    }

    @Test
    fun `a saved ecu reaches the next view model and selects step channels when the Logger had nothing chosen`() = runTest {
        val entry = EcuEntry("nmot", "EngineSpeed", 0x380000, 1, 0, "rpm", 0, 0, 40.0, 0.0, "")
        val a2l = object : A2lToolsGateway {
            override fun parseA2lForEcu(file: File) = A2lToolsGateway.A2lEcuBuildResult(1, 1, listOf(entry))
            override fun writeEcuAndDefaultCfgs(entries: List<EcuEntry>, ecuFile: File, partNumber: String, swNumber: String, engineId: String) =
                Triple(File(dir, "made_basic.cfg"), File(dir, "made_ldrpid.cfg"), 1 to 0)
            override fun generateXdf(tableDefinitions: List<data.parser.xdf.TableDefinition>, title: String) = ""
        }
        val gateway = FakeLoggerGateway(initialCar = car).apply {
            ecuFiles["made.ecu"] = EcuFile("1.0", "SLOW-0x01", "HM0", 56000, "", "0002", "8D0907551M", "", "2.7T",
                mapOf("nmot" to entry))
            cfgVariables["made_basic.cfg"] = setOf("unused_preset_channel")
        }
        val rig = rig(gateway, a2l)
        try {
            val scope = rig.openCar()
            val desk = rig.desk(scope)
            val before = rig.vm(scope)
            before.bindContext(EcuPlatform.ME7, null)
            before.openFrame(1)
            before.showVariablesPage(VariablesPage.A2L)
            desk.chooseA2l(File(dir, "car.a2l"))
            advanceUntilIdle()
            // The user leaves while the save is still to run.
            desk.saveA2l(File(dir, "made.ecu"), "8D0907551M", "", "")
            before.close()
            advanceUntilIdle()

            val after = rig.vm(scope)
            advanceUntilIdle()
            assertEquals(File(dir, "made.ecu").absolutePath, after.uiState.value.ecuFile)
            assertEquals("", after.uiState.value.cfgFile)
            assertEquals(setOf("nmot"), after.uiState.value.selectedVariableNames)
            assertEquals(VariablesPage.TABLE, after.uiState.value.variablesPage)
            assertNull(desk.handoff.value)

            after.setSelectedVariableNames(setOf("rl_w"))
            after.setCfgFile("")
            after.adoptEcu(File(dir, "second.ecu"))
            advanceUntilIdle()
            assertEquals(File(dir, "second.ecu").absolutePath, after.uiState.value.ecuFile)
            assertEquals("", after.uiState.value.cfgFile, "a selection the user made is not replaced")
            assertEquals(setOf("rl_w"), after.uiState.value.selectedVariableNames)

            after.setSelectedVariableNames(emptySet())
            after.setCfgFile(File(dir, "mine.cfg").absolutePath)
            advanceUntilIdle()
            after.setSelectedVariableNames(emptySet())
            after.adoptEcu(File(dir, "third.ecu"))
            advanceUntilIdle()
            assertEquals(File(dir, "mine.cfg").absolutePath, after.uiState.value.cfgFile, "a .cfg the user chose stays")
            after.close()
            scope.close()
        } finally {
            rig.koin.close()
        }
    }

    @Test
    fun `signals picked after Connect are the ones recorded, and an unchanged pick does not reconnect`() = runTest {
        val ecu = File(dir, "551M.ecu").apply { writeText("") }
        val parsed = EcuFile("1.0", "SLOW-0x01", "HM0", 56000, "", "0002", "8D0907551M", "", "2.7T", emptyMap())
        val rig = rig(FakeLoggerGateway(initialCar = car).apply { ecuFiles[ecu.name] = parsed })
        try {
            val scope = rig.openCar()
            val vm = rig.vm(scope)
            val logger = FakeLoggerManager()
            vm.bindContext(EcuPlatform.ME7, logger)
            vm.selectLoggerMode(LoggerMode.NATIVE_KWP2000)
            vm.setComPort("/dev/cu.kline")
            vm.setEcuFile(ecu.absolutePath)
            advanceUntilIdle()
            vm.connect()
            advanceUntilIdle()
            vm.setSelectedVariableNames(setOf("nmot", "rl_w"))
            vm.startLogging()
            advanceUntilIdle()

            assertEquals(setOf("nmot", "rl_w"), logger.connectConfigs.last().selectedVariableNames.toSet())
            assertEquals(1, logger.startCount)

            vm.stopLogging()
            advanceUntilIdle()
            val connects = logger.connectConfigs.size
            vm.startLogging()
            advanceUntilIdle()
            assertEquals(connects, logger.connectConfigs.size)
            assertEquals(2, logger.startCount)
            scope.close()
        } finally {
            rig.koin.close()
        }
    }

    @Test
    fun `an ecu still being read when the page was left is read again, not shown as the one before it`() = runTest {
        val first = File(dir, "a.ecu").apply { writeText("") }
        val second = File(dir, "b.ecu").apply { writeText("") }
        fun ecu(sw: String) = EcuFile("1.0", "SLOW-0x01", "HM0", 56000, "", sw, "8D0907551M", "", "2.7T", emptyMap())
        val rig = rig(FakeLoggerGateway(initialCar = car).apply {
            ecuFiles[first.name] = ecu("0001")
            ecuFiles[second.name] = ecu("0002")
        })
        try {
            val scope = rig.openCar()
            val vm = rig.vm(scope)
            vm.setEcuFile(first.absolutePath)
            advanceUntilIdle()
            vm.setEcuFile(second.absolutePath)
            vm.close()

            val next = rig.vm(scope)
            advanceUntilIdle()
            assertEquals("0002", next.uiState.value.parsedEcuFile?.swNumber)
            next.close()
            scope.close()
        } finally {
            rig.koin.close()
        }
    }

    @Test
    fun `ME7Logger with no cfg is connected again for a changed pick, and left alone when a cfg names the signals`() = runTest {
        val rig = rig()
        try {
            val scope = rig.openCar()
            val vm = rig.vm(scope)
            val logger = FakeLoggerManager()
            vm.bindContext(EcuPlatform.ME7, logger)
            vm.setSelectedVariableNames(setOf("nmot"))
            vm.connect()
            advanceUntilIdle()
            vm.setSelectedVariableNames(setOf("nmot", "wped_w"))
            vm.startLogging()
            advanceUntilIdle()
            assertEquals(2, logger.connectConfigs.size)
            assertEquals(setOf("nmot", "wped_w"), logger.connectConfigs.last().selectedVariableNames.toSet())

            vm.stopLogging()
            vm.setCfgFile(File(dir, "pull.cfg").absolutePath)
            vm.connect()
            advanceUntilIdle()
            val connects = logger.connectConfigs.size
            vm.setSelectedVariableNames(setOf("rl_w"))
            vm.startLogging()
            advanceUntilIdle()
            assertEquals(connects, logger.connectConfigs.size)
            assertEquals(2, logger.startCount)
            scope.close()
        } finally {
            rig.koin.close()
        }
    }

    @Test
    fun `a changed pick is connected again before recording, and nothing records when that fails`() = runTest {
        val rig = rig()
        try {
            val scope = rig.openCar()
            val vm = rig.vm(scope)
            val logger = FakeLoggerManager()
            vm.bindContext(EcuPlatform.ME7, logger)
            vm.setSelectedVariableNames(setOf("nmot"))
            vm.connect()
            advanceUntilIdle()

            vm.setSelectedVariableNames(setOf("rl_w"))
            var connectsWhenReady = 0
            vm.startLogging { connectsWhenReady = logger.connectConfigs.size }
            advanceUntilIdle()
            assertEquals(1, logger.disconnectCount)
            assertEquals(2, connectsWhenReady, "the recording is prepared once the new pick is connected")

            vm.stopLogging()
            vm.setSelectedVariableNames(setOf("wped_w"))
            logger.refuseConnect = true
            var prepared = false
            vm.startLogging { prepared = true }
            advanceUntilIdle()
            assertEquals(3, logger.connectConfigs.size)
            assertTrue(!prepared)
            assertEquals(1, logger.startCount)
            scope.close()
        } finally {
            rig.koin.close()
        }
    }

    @Test
    fun `Standard UDS connects with the chosen standard channels`() = runTest {
        val rig = rig()
        try {
            val scope = rig.openCar()
            val vm = rig.vm(scope)
            val logger = FakeLoggerManager()
            vm.bindContext(EcuPlatform.MED17, logger)
            vm.selectLoggerMode(LoggerMode.NATIVE_UDS)
            vm.setSelectedVariableNames(setOf("from_an_ecu"))
            vm.setSelectedStandardDidNames(setOf("Engine speed"))
            vm.connect()
            advanceUntilIdle()
            assertEquals(listOf("Engine speed"), logger.connectConfigs.single().selectedVariableNames)
            scope.close()
        } finally {
            rig.koin.close()
        }
    }

    @Test
    fun `a logger left connected is connected again after the car was closed and reopened`() = runTest {
        val rig = rig()
        try {
            val logger = FakeLoggerManager()
            val first = rig.openCar()
            val vm = rig.vm(first)
            vm.bindContext(EcuPlatform.ME7, logger)
            vm.setSelectedVariableNames(setOf("nmot"))
            vm.connect()
            advanceUntilIdle()
            vm.close()
            first.close()

            val second = rig.openCar()
            val next = rig.vm(second)
            next.bindContext(EcuPlatform.ME7, logger)
            next.setSelectedVariableNames(setOf("rl_w"))
            next.startLogging()
            advanceUntilIdle()

            assertEquals(2, logger.connectConfigs.size)
            assertEquals(listOf("rl_w"), logger.connectConfigs.last().selectedVariableNames)
            next.close()
            second.close()
        } finally {
            rig.koin.close()
        }
    }

    @Test
    fun `another ecu or cfg chosen after Connect is connected again before recording`() = runTest {
        val rig = rig()
        try {
            val scope = rig.openCar()
            val vm = rig.vm(scope)
            val logger = FakeLoggerManager()
            vm.bindContext(EcuPlatform.ME7, logger)
            vm.setEcuFile(File(dir, "R1.ecu").absolutePath)
            vm.setCfgFile(File(dir, "a.cfg").absolutePath)
            advanceUntilIdle()
            vm.connect()
            advanceUntilIdle()

            vm.setEcuFile(File(dir, "R2.ecu").absolutePath)
            advanceUntilIdle()
            vm.startLogging()
            advanceUntilIdle()
            assertEquals(File(dir, "R2.ecu").absolutePath, logger.connectConfigs.last().ecuFile)

            vm.stopLogging()
            vm.setCfgFile(File(dir, "b.cfg").absolutePath)
            advanceUntilIdle()
            vm.startLogging()
            advanceUntilIdle()
            assertEquals(File(dir, "b.cfg").absolutePath, logger.connectConfigs.last().cfgFile)
            assertEquals(3, logger.connectConfigs.size)
            assertEquals(2, logger.startCount)
            scope.close()
        } finally {
            rig.koin.close()
        }
    }
}

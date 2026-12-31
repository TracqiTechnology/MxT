package data.logs

import data.adapter.ParserLogSessionRepository
import data.contract.LogHeaderConfig
import data.contract.Me7LogFileContract
import data.contract.Med17LogFileContract
import data.model.EcuPlatform
import data.profile.ConfigurationProfile
import data.project.Car
import data.project.CarDefinitions
import data.project.CarContext
import di.MxTKoin
import domain.model.fkkvs.FkkvsAnalyzer
import data.logs.RevisionLogStore.Companion.UNASSIGNED_REVISION
import domain.port.DefaultDispatcherProvider
import domain.port.FuelTrimLogOutcome
import domain.port.LogPlotterRepository
import domain.port.LoggerGateway
import domain.port.LogSessionRepository
import ecu.api.EcuLogAdapter.LogConsumer
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import support.TestCarFixture
import java.io.File
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class SetupLogNamesTest {
    @TempDir lateinit var dir: File

    @Test
    fun `DS1 Fuel Trim and the log check agree on the names of an RPM column`() = runBlocking {
        TestCarFixture(root = File(dir, "store")).use { fixture ->
            fixture.openCar(family = EcuPlatform.MED17)
            val rpm = Med17LogFileContract.Header.RPM_COLUMN_HEADER
            for ((i, names) in listOf(
                "actual_rpm" to "actual_rpm",
                "Speed(actual_rpm)" to "actual_rpm",
                "Speed(actual_rpm)(rpm)" to "Speed(actual_rpm)(rpm)",
                "Speed(actual_rpm)(rpm)" to "Speed",
            ).withIndex()) {
                val (header, configured) = names
                fixture.workspace.setMed17LogHeader(rpm, configured)
                val car = assertNotNull(fixture.openCar)
                val config = LogChannelCheck.headerConfigFor(car.setup.settings)
                val csv = File(dir, "trim-$i.csv").apply {
                    writeText("DS1 firmware:test,TESTCAR$i,MED17\nTime(s),$header,rl_w,fr_w\n0.25,2800,115,1.05\n")
                }
                assertIs<ImportResult.Imported>(fixture.logLibrary.import(car, UNASSIGNED_REVISION, listOf(csv)).single())
                val stored = fixture.logLibrary.listCar(car).getValue(UNASSIGNED_REVISION).first { it.originalName == csv.name }
                val missing = LogChannelCheck.missingChannels(car, LogConsumer.FUEL_TRIM, stored, config)
                withCarLogs(fixture, car) { logs ->
                    val result = logs.loadFuelTrimFiles(listOf(stored.file))
                    if (configured == "Speed") {
                        assertEquals(listOf("Speed"), missing)
                        assertIs<FuelTrimLogOutcome.Failed>(result)
                    } else {
                        assertEquals(emptyList(), missing)
                        val rows = assertIs<FuelTrimLogOutcome.Loaded>(result).mergedData
                        assertEquals(listOf(2800.0), rows.getValue(rpm))
                        assertEquals(listOf(115.0), rows.getValue(Med17LogFileContract.Header.ENGINE_LOAD_HEADER))
                        assertEquals(listOf(1.05), rows.getValue(Med17LogFileContract.Header.STFT_MIXED_COLUMN_HEADER))
                    }
                }
            }
        }
    }

    @Test
    fun `DS1 Fuel Trim reads a configured RPM name in another case`() = runBlocking {
        val config = LogHeaderConfig.fromMaps(med17Overrides = mapOf("RPM_COLUMN_HEADER" to "ACTUAL_RPM"))
        val csv = File(dir, "case.csv").apply {
            writeText("DS1 firmware:test,TESTCAR,MED17\nTime(s),Speed(actual_rpm)(rpm),rl_w,fr_w\n0.25,2800,115,1.05\n")
        }
        ParserLogSessionRepository(DefaultDispatcherProvider, { config }).use { logs ->
            val result = assertIs<FuelTrimLogOutcome.Loaded>(logs.loadFuelTrimFiles(listOf(csv)))
            assertEquals(listOf(2800.0), result.mergedData.getValue(Med17LogFileContract.Header.RPM_COLUMN_HEADER))
        }
    }

    @Test
    fun `Intake Temp agrees with the car log check on pressure-free MxT MED17 logs`() =
        checkIntake(EcuPlatform.MED17, "; MxT Logger Export\n", "")

    @Test
    fun `Intake Temp uses ME7 columns despite MED17 pressure in an ME7Logger log`() =
        checkIntake(EcuPlatform.ME7, "Logfile created by ME7-Logger\n", ",psrg_w")

    @Test
    fun `Intake Temp agrees with the car log check on pressure-free DS1 logs`() =
        checkIntake(EcuPlatform.MED17, "DS1 firmware:test,TESTCAR,MED17\n", "")

    private fun checkIntake(family: EcuPlatform, banner: String, pressure: String) = runBlocking {
        TestCarFixture(root = File(dir, "store")).use { fixture ->
            fixture.openCar(family = family)
            if (family == EcuPlatform.MED17) {
                fixture.workspace.setMed17LogHeader(Med17LogFileContract.Header.RPM_COLUMN_HEADER, "EngineSpeed")
            } else {
                fixture.workspace.setLogHeader(Me7LogFileContract.Header.RPM_COLUMN_HEADER, "EngineSpeed")
            }
            val car = assertNotNull(fixture.openCar)
            val config = LogChannelCheck.headerConfigFor(car.setup.settings)
            for (withSpeed in listOf(true, false)) {
                val csv = File(dir, "intake-\$withSpeed.csv").apply {
                    val speed = if (withSpeed) "EngineSpeed," else ""
                    val value = if (withSpeed) "2800," else ""
                    val pressureValue = if (pressure.isEmpty()) "" else ",1200"
                    writeText("${banner}TIME,${speed}wdkba,tans${pressure}\n0.25,${value}87,13${pressureValue}\n")
                }
                val stored = assertIs<ImportResult.Imported>(
                    fixture.logLibrary.import(car, UNASSIGNED_REVISION, listOf(csv)).single(),
                ).log
                val missing = LogChannelCheck.missingChannels(car, LogConsumer.INTAKE_TEMP, stored, config)
                assertEquals(if (withSpeed) emptyList() else listOf("EngineSpeed"), missing)
                withCarLogs(fixture, car) { logs ->
                    val rows = logs.loadIntakeTempRows(listOf(stored.file), car.family) { false }
                    assertEquals(if (withSpeed) 1 else 0, rows.size)
                    if (withSpeed) {
                        val sample = rows.single().sample
                        assertEquals(0.25, sample.timeSec)
                        assertEquals(2800.0, sample.rpm)
                        assertEquals(87.0, sample.throttlePct)
                        assertEquals(13.0, sample.iatC)
                    }
                }
            }
        }
    }

    @Test
    fun `DS1 exact RPM match wins over a different case in a later column`() {
        val config = LogHeaderConfig.fromMaps(med17Overrides = mapOf("RPM_COLUMN_HEADER" to "ACTUAL_RPM"))
        val csv = File(dir, "exact.csv").apply {
            writeText("DS1 firmware:test,TESTCAR,MED17\nTime(s),Speed(ACTUAL_RPM)(rpm),Speed(actual_rpm)(rpm),rl_w,fr_w\n0.25,2800,1500,115,1.05\n")
        }
        runBlocking {
            ParserLogSessionRepository(DefaultDispatcherProvider, { config }).use { logs ->
                val result = assertIs<FuelTrimLogOutcome.Loaded>(logs.loadFuelTrimFiles(listOf(csv)))
                assertEquals(listOf(2800.0), result.mergedData.getValue(Med17LogFileContract.Header.RPM_COLUMN_HEADER))
            }
        }
    }

    @Test
    fun `a profile-only car imports and reopens a bannered log with Elapsed before a TIME alias`() {
        val root = File(dir, "store")
        val source = elapsedLog()
        val id = TestCarFixture(root = root, deleteRootOnClose = false).use { fixture ->
            val car = profileOnlyCar(fixture)
            assertIs<ImportResult.Imported>(fixture.logLibrary.import(car, UNASSIGNED_REVISION, listOf(source)).single())
            car.id
        }
        TestCarFixture(root = root).use { fixture ->
            fixture.controller.openCar(id)
            val car = assertNotNull(fixture.openCar)
            val stored = fixture.logLibrary.listCar(car).getValue(UNASSIGNED_REVISION).single()
            assertEquals(LogKind.ME7LOGGER_CSV, stored.facts.kind)
            assertEquals(5, stored.facts.rows)
            assertEquals(listOf("Elapsed", "nmot", "wdkba", "tans", "ti_b1", "fr_w"), stored.facts.signals)
            assertEquals("2026-12-28T12:13:14.125", stored.facts.startedAt)
            assertNull(car.setup.settings)
            val config = LogChannelCheck.headerConfigFor(fixture.logLibrary.effectiveSettingsFor(car))
            runBlocking {
                withCarLogs(fixture, car) { logs ->
                    val rows = logs.loadIntakeTempRows(listOf(stored.file), car.family) { false }
                    assertEquals(listOf(0.25, 0.5, 0.75, 1.0, 1.25), rows.map { it.sample.timeSec })
                }
            }
            assertEquals(5, FkkvsAnalyzer.loadMe7Files(listOf(stored.file), config).size)
        }
    }

    @Test
    fun `discovery retries an unknown file after its owner's time header changes`() {
        TestCarFixture(root = File(dir, "store")).use { fixture ->
            val car = fixture.openCar().car
            val folder = fixture.store.revisionLogDir(car.id, UNASSIGNED_REVISION)
            folder.mkdirs()
            val file = File(folder, "unindexed.csv").apply {
                writeText("Logfile created by ME7-Logger\nElapsed;nmot;ti_b1\n0,25;2800;2\n")
            }
            assertEquals(emptyList(), fixture.logLibrary.list(car.id, UNASSIGNED_REVISION))
            fixture.workspace.setLogHeader(Me7LogFileContract.Header.TIME_STAMP_COLUMN_HEADER, "Elapsed")
            val stored = fixture.logLibrary.list(car.id, UNASSIGNED_REVISION).single()
            assertEquals(file, stored.file)
            assertEquals(1, stored.facts.rows)
            assertEquals(listOf("Elapsed", "nmot", "ti_b1"), stored.facts.signals)
        }
    }

    @Test
    fun `offline Logger uses the open car Setup time and keeps the first two samples`() {
        TestCarFixture(root = File(dir, "store")).use { fixture ->
            profileOnlyCar(fixture)
            val session = fixture.koin.get<LoggerGateway>().parseLogFile(elapsedLog())
            assertEquals("Elapsed", session.variables.first().name)
            assertEquals(listOf(0.25, 0.5, 0.75, 1.0, 1.25), session.samples.map { it.timestamp })
        }
    }

    @Test
    fun `Plotter uses the stored log car Setup time`() {
        TestCarFixture(root = File(dir, "store")).use { fixture ->
            val owner = profileOnlyCar(fixture)
            val folder = fixture.store.revisionLogDir(owner.id, UNASSIGNED_REVISION)
            val stored = elapsedLog().copyTo(File(folder, "stored.csv"))
            fixture.openCar(carName = "Different active car")
            val plotter = fixture.koin.get<LogPlotterRepository>()
            val table = assertNotNull(plotter.loadLogTable(stored, "logs/stored.csv", stored.name, null, false, owner.id))
            assertEquals("Elapsed", table.channels.first().name)
            assertContentEquals(doubleArrayOf(0.25, 0.5, 0.75, 1.0, 1.25), table.timeSec)
            assertEquals(null, plotter.loadLogTable(elapsedLog(), "external", "External", null, false))
        }
    }

    @Test
    fun `an existing TIME suffix keeps detector facts`() {
        val file = File(dir, "time.csv").apply {
            writeText("TIME(s);nmot;ti_b1\n0,25;2800;2,1\n0,5;2900;2,2\n")
        }
        val facts = LogDetector.inspect(file)
        assertEquals(LogKind.ME7LOGGER_CSV, facts.kind)
        assertEquals(listOf("TIME(s)", "nmot", "ti_b1"), facts.signals)
        assertEquals(2, facts.rows)
        assertEquals(0.25, facts.durationSeconds)
    }

    private fun profileOnlyCar(fixture: TestCarFixture): Car {
        val profile = "Elapsed time"
        fixture.controller.addUserProfile(ConfigurationProfile(
            name = profile, ecuPlatform = "ME7", logHeaders = mapOf("TIME_STAMP_COLUMN_HEADER" to "  Elapsed  "),
        ))
        val car = fixture.store.createCarWithoutBin(
            customerId = fixture.ensureCustomer().id, name = "Test car", family = EcuPlatform.ME7,
            workingBin = null, definitions = CarDefinitions(), profileName = profile, profileSource = Car.USER_PROFILE, partNumber = null,
        )
        fixture.store.updateCar(car.id) { it.copy(setup = it.setup.copy(settings = null)) }
        fixture.controller.openCar(car.id)
        val opened = assertNotNull(fixture.openCar)
        assertNull(opened.setup.settings)
        assertEquals("Elapsed", LogChannelCheck.timeNameFor(opened, fixture.logLibrary.effectiveSettingsFor(opened)))
        return opened
    }

    private suspend fun <T> withCarLogs(fixture: TestCarFixture, car: Car, read: suspend (LogSessionRepository) -> T): T {
        val (scope, session) = MxTKoin.openCarScope(fixture.koin, CarContext.forCar(car))
        return try {
            read(session.logs)
        } finally {
            scope.close()
        }
    }

    private fun elapsedLog() = File(dir, "elapsed.csv").apply {
        writeText("""
            Logfile created by ME7-Logger
            Log started at: 28.12.2026 12:13:14.125
            "Elapsed";nmot;wdkba;tans;ti_b1;fr_w
            s;rpm;%;C;ms;ratio
            TIME,rpm,plate,charge,pulse,trim
            0,25;2800;87;13;2;1,05
            0,5;2800;87;13;2;1,05
            0,75;2800;87;13;2;1,05
            1,0;2800;87;13;2;1,05
            1,25;2800;87;13;2;1,05
        """.trimIndent() + "\n")
    }
}

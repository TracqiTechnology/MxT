package ui.screens.fueling

import agent.MxTAgentEngine
import data.contract.Me7LogFileContract.Header
import data.logs.ImportResult
import data.logs.LogChannelCheck
import data.project.CarContext
import di.MxTKoin
import ecu.api.EcuLogAdapter.LogConsumer
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.koin.core.parameter.parametersOf
import support.TestCarFixture
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class FkkvsSetupHeadersTest {
    @TempDir lateinit var dir: File

    private val names = mapOf(
        Header.RPM_COLUMN_HEADER to "EngineSpeed",
        Header.FUEL_INJECTOR_ON_TIME_HEADER to "Pulse",
        Header.STFT_COLUMN_HEADER to "Correction",
        Header.LTFT_COLUMN_HEADER to "Learned",
        Header.LAMBDA_CONTROL_ACTIVE_HEADER to "Control",
        Header.REQUESTED_LAMBDA_HEADER to "Target",
    )

    @Test
    fun `Fueling uses renamed columns and withdraws the proposal on a Setup edit`() = withCar { fixture ->
        val car = assertNotNull(fixture.openCar)
        assertIs<ImportResult.Imported>(fixture.logLibrary.import(car, 0, listOf(log())).single())
        val stored = fixture.logLibrary.listCar(car).getValue(0).single()
        val headers = LogChannelCheck.headerConfigFor(car.setup.settings)
        val context = CarContext.forCar(car)
        val (scope, _) = MxTKoin.openCarScope(fixture.koin, context)
        try {
            scope.get<FuelingViewModel> { parametersOf(context) }.use { page ->
                page.refreshFkkvsAnalysis(listOf(stored.file))
                val analysis = runBlocking {
                    withTimeout(10_000) { page.uiState.first { !it.isAnalyzingFkkvs && it.fkkvsAnalysis != null } }
                }.fkkvsAnalysis!!
                assertEquals(5, analysis.usedSamples)
                assertEquals(1, analysis.modifiedCells)
                assertEquals(7.1, analysis.avgTrimPctGrid.flatMap { it.asList() }.single { it != 0.0 }, 1e-9)
                assertEquals(emptyList(), LogChannelCheck.missingChannels(car, LogConsumer.FKKVS, stored, headers))

                page.requestFkkvsWrite()
                assertNotNull(page.uiState.value.pendingWrite)
                fixture.workspace.setLogHeader(Header.FUEL_INJECTOR_ON_TIME_HEADER, "OtherPulse")
                val changed = runBlocking {
                    withTimeout(10_000) { page.uiState.first { !it.isAnalyzingFkkvs && it.fkkvsAnalysis?.usedSamples == 0 } }
                }
                assertNull(changed.pendingWrite)
                assertEquals(listOf("Skipped ${stored.file.name}: lacks OtherPulse."), changed.fkkvsAnalysis!!.warnings.filter { it.startsWith("Skipped ") })
            }
        } finally {
            scope.close()
        }
    }

    @Test
    fun `Fueling and log check both report a missing renamed pulse`() = withCar { fixture ->
        val car = assertNotNull(fixture.openCar)
        assertIs<ImportResult.Imported>(fixture.logLibrary.import(car, 0, listOf(log(pulse = false))).single())
        val stored = fixture.logLibrary.listCar(car).getValue(0).single()
        val headers = LogChannelCheck.headerConfigFor(car.setup.settings)
        assertEquals(listOf("Pulse"), LogChannelCheck.missingChannels(car, LogConsumer.FKKVS, stored, headers))

        val context = CarContext.forCar(car)
        val (scope, _) = MxTKoin.openCarScope(fixture.koin, context)
        try {
            scope.get<FuelingViewModel> { parametersOf(context) }.use { page ->
                page.refreshFkkvsAnalysis(listOf(stored.file))
                val analysis = runBlocking {
                    withTimeout(10_000) { page.uiState.first { !it.isAnalyzingFkkvs && it.fkkvsAnalysis != null } }
                }.fkkvsAnalysis!!
                assertEquals(0, analysis.totalSamples)
                assertEquals(listOf("Skipped ${stored.file.name}: lacks Pulse."), analysis.warnings.filter { it.startsWith("Skipped ") })
            }
        } finally {
            scope.close()
        }
    }

    @Test
    fun `the agent uses the car's renamed FKKVS columns`() = withCar { fixture ->
        val car = assertNotNull(fixture.openCar)
        MxTAgentEngine(fixture.store.root).use { engine ->
            fun assertOk(tool: String, args: kotlinx.serialization.json.JsonObject) {
                val result = engine.callTool(tool, args)
                assertEquals(true, result.getValue("ok").jsonPrimitive.boolean, result.toString())
            }
            assertOk("mxt_project", buildJsonObject { put("action", "open_car"); put("car_id", car.id) })
            assertOk("mxt_logs", buildJsonObject { put("action", "load"); put("path", log().absolutePath) })
            val result = engine.callTool("mxt_calibrate_me7", buildJsonObject { put("calculator", "fkkvs") })
            assertEquals(true, result.getValue("ok").jsonPrimitive.boolean, result.toString())
            assertEquals(5, result.getValue("samples_used").jsonPrimitive.int)
        }
    }

    private fun log(pulse: Boolean = true): File = File(dir, if (pulse) "good.csv" else "bad.csv").apply {
        writeText(buildString {
            appendLine("TIME,EngineSpeed,${if (pulse) "Pulse," else ""}Correction,Learned,Control,Target,tmot")
            appendLine("s,rpm,${if (pulse) "ms," else ""}ratio,ratio,flag,lambda,C")
            repeat(5) { appendLine("${it / 10.0},2400,${if (pulse) "2," else ""}1.05,1.02,1,1,90") }
        })
    }

    private fun withCar(body: (TestCarFixture) -> Unit) = TestCarFixture(root = File(dir, "store")).use { fixture ->
        fixture.openCar(
            bin = File("example/me7/bin/8D0907551M-0002.bin").copyTo(File(dir, "stock.bin")),
            xdf = File("example/me7/xdf/8D0907551M-20190711.xdf").copyTo(File(dir, "definition.xdf")),
        )
        names.forEach { (header, name) -> fixture.workspace.setLogHeader(header, name) }
        body(fixture)
    }
}

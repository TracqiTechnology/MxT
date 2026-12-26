package ecu

import agent.MxTAgentEngine
import agent.MxTMcpServer
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.runComposeUiTest
import data.contract.Me7LogFileContract
import data.logs.ImportResult
import data.model.EcuPlatform
import data.parser.bin.BinParser
import data.parser.xdf.XdfParser
import data.profile.ProfileCatalog
import data.project.CarContext
import data.project.CarDefinitions
import data.project.ProjectStore
import data.project.draft.Draft
import data.project.draft.WriteTarget
import di.FakeBinWriteGateway
import di.FakeCalibrationRepository
import di.FakeCarSettingsRepository
import di.MxTKoin
import di.TestDispatcherProvider
import di.fakeMxTModule
import di.fakeTableDef
import domain.math.map.Map3d
import domain.model.simulator.plant.EcuCalibrationSnapshot
import domain.port.CalibrationMapSlot
import domain.port.CalibrationState
import domain.port.KfmiopSettings
import ecu.api.EcuOptimizerAdapter
import ecu.registry.EcuModules
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.koin.core.parameter.parametersOf
import support.TestCarFixture
import ui.screens.kfmiop.KfmiopViewModel
import java.io.File
import java.time.Instant
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * TDD regression tests for the four ECU-module safety seams:
 * 1. Motronic KFMDOPT must block ME7 mbar pressure-to-load writes onto ms/rev tables.
 * 2. Motronic LDRPID must block ME7 mbar boost writes onto ms/rev KFLDS/LDSMXN tables.
 * 3. MED9 Optimizer (core pipeline + Agent MCP) must normalize transposed (x=RPM, y=Load)
 *    KFMIOP on input and denormalize back to (x=RPM, y=Load) on BIN write.
 * 4. MED9 profile's KFLDHBN key must bind to a real CalibrationMapSlot (never silently dropped).
 */
@OptIn(ExperimentalCoroutinesApi::class, ExperimentalTestApi::class)
class EcuSafetySeamsTest {

    private val json = Json { ignoreUnknownKeys = true }

    // ── Seam #1: Motronic KFMDOPT must refuse pressure-based writes ──────

    @Test
    fun `Motronic KFMDOPT refuses ME7 mbar pressure-to-load write onto ms-per-rev table`(
        @TempDir tmp: File
    ) = runTest {
        val bin = File(tmp, "agu.bin").apply { writeBytes(ByteArray(262144)) }
        val xLoadMsRev = arrayOf(1.5, 4.0, 7.5, 11.0)
        val yRpm = arrayOf(1000.0, 2500.0, 4500.0, 6500.0)
        val zNm = Array(yRpm.size) { r -> Array(xLoadMsRev.size) { c -> 40.0 + c * 50.0 + r * 5.0 } }
        val kfmdoptDef = fakeTableDef(
            name = "KFMDOPT",
            description = "Motormoment bei optimalem Zuendwinkel",
            unit = "Nm",
            rows = yRpm.size,
            cols = xLoadMsRev.size,
            xAddress = 0x1000,
            yAddress = 0x2000,
            zAddress = 0x3000,
            xUnit = "ms/rev",
            yUnit = "1/min"
        )
        val kfmdopt = kfmdoptDef to Map3d(xLoadMsRev, yRpm, zNm)

        val cal = FakeCalibrationRepository(
            CalibrationState(
                tables = listOf(kfmdopt),
                tableDefinitions = listOf(kfmdoptDef),
                binFile = bin,
                mapSource = bin
            )
        )
        cal.assignSlot(CalibrationMapSlot.KFMIOP, kfmdopt)

        val writer = FakeBinWriteGateway(
            WriteTarget.ToDraft(Draft(carId = "agu", number = 1, parent = 0, binFile = bin, createdAt = Instant.EPOCH))
        )
        val settings = FakeCarSettingsRepository(
            initialKfmiop = KfmiopSettings(maxMapPressure = 2300.0, maxBoostPressure = 1800.0)
        )

        val koinApp = MxTKoin.createApplication(
            listOf(fakeMxTModule(TestDispatcherProvider(StandardTestDispatcher(testScheduler)), cal, writer, settings))
        )
        try {
            val ctx = CarContext.forPlatform(EcuPlatform.MOTRONIC)
            val (scope, _) = MxTKoin.openCarScope(koinApp.koin, ctx, "motronic-kfmdopt")
            val ttVm = scope.get<ui.screens.torquetiming.TorqueTimingViewModel> { parametersOf(ctx) }
            val vm = assertNotNull(ttVm.kfmiop)
            ttVm.updateDesiredMaxMapPressure("2300")
            ttVm.updateDesiredMaxBoostPressure("1800")

            assertFalse(
                vm.uiState.value.canWrite,
                "Motronic KFMDOPT must block writes from ME7 mbar pressure-to-load rescaler"
            )
            assertNotNull(
                vm.uiState.value.writeRefusal,
                "Motronic KFMDOPT must surface an explicit write refusal explaining ms/rev load mismatch"
            )
            ttVm.requestWrite()
            ttVm.confirmWrite()
            assertEquals(0, writer.writtenBatches.size, "No bytes may be written to a Motronic BIN from KFMDOPT")

            ttVm.close()
            scope.close()
        } finally {
            koinApp.close()
        }
    }

    // ── Seam #2: Motronic LDRPID must refuse mbar writes onto KFLDS/LDSMXN ──

    @Test
    fun `Motronic LDRPID shows unsupported banner and disables writes onto ms-per-rev KFLDS and LDSMXN`(
        @TempDir tmp: File
    ) = runComposeUiTest {
        val xdf = File(tmp, "motronic_ldr.xdf").apply {
            writeText(
                """
                <XDFFORMAT version="1.60">
                  <XDFTABLE uniqueid="0x1">
                    <title>KFLDS</title>
                    <description>Kennfeld LDR-Sollwert</description>
                    <XDFAXIS id="x">
                      <EMBEDDEDDATA mmedaddress="0x0010" mmedelementsizebits="8" mmedcolcount="2" mmedmajorstridebits="0" mmedminorstridebits="0" />
                      <units>%</units><indexcount>2</indexcount><MATH equation="X"><VAR id="X" /></MATH>
                    </XDFAXIS>
                    <XDFAXIS id="y">
                      <EMBEDDEDDATA mmedaddress="0x0020" mmedelementsizebits="8" mmedcolcount="2" mmedmajorstridebits="0" mmedminorstridebits="0" />
                      <units>1/min</units><indexcount>2</indexcount><MATH equation="X*40"><VAR id="X" /></MATH>
                    </XDFAXIS>
                    <XDFAXIS id="z">
                      <EMBEDDEDDATA mmedaddress="0x0030" mmedelementsizebits="8" mmedrowcount="2" mmedcolcount="2" mmedmajorstridebits="0" mmedminorstridebits="0" />
                      <units>ms/rev</units><MATH equation="X*0.05"><VAR id="X" /></MATH>
                    </XDFAXIS>
                  </XDFTABLE>
                  <XDFTABLE uniqueid="0x2">
                    <title>LDSMXN</title>
                    <description>LDR-Sollwertbegrenzung</description>
                    <XDFAXIS id="x">
                      <EMBEDDEDDATA mmedaddress="0x0040" mmedelementsizebits="8" mmedcolcount="2" mmedmajorstridebits="0" mmedminorstridebits="0" />
                      <units>ms/rev</units><indexcount>2</indexcount><MATH equation="X*0.1"><VAR id="X" /></MATH>
                    </XDFAXIS>
                    <XDFAXIS id="y">
                      <EMBEDDEDDATA mmedaddress="0x0050" mmedelementsizebits="8" mmedcolcount="2" mmedmajorstridebits="0" mmedminorstridebits="0" />
                      <units>1/min</units><indexcount>2</indexcount><MATH equation="X*40"><VAR id="X" /></MATH>
                    </XDFAXIS>
                    <XDFAXIS id="z">
                      <EMBEDDEDDATA mmedaddress="0x0060" mmedelementsizebits="8" mmedrowcount="2" mmedcolcount="2" mmedmajorstridebits="0" mmedminorstridebits="0" />
                      <units>ms/rev</units><MATH equation="X*0.05"><VAR id="X" /></MATH>
                    </XDFAXIS>
                  </XDFTABLE>
                </XDFFORMAT>
                """.trimIndent()
            )
        }
        val binBytes = ByteArray(256).apply {
            this[0x10] = 30.toByte(); this[0x11] = 80.toByte()
            this[0x20] = 50.toByte(); this[0x21] = 100.toByte() // 2000, 4000 rpm
            this[0x30] = 100.toByte(); this[0x31] = 140.toByte(); this[0x32] = 120.toByte(); this[0x33] = 160.toByte()
            this[0x40] = 50.toByte(); this[0x41] = 100.toByte()
            this[0x50] = 50.toByte(); this[0x51] = 100.toByte()
            this[0x60] = 100.toByte(); this[0x61] = 140.toByte(); this[0x62] = 120.toByte(); this[0x63] = 160.toByte()
        }
        val bin = File(tmp, "agu.bin").apply { writeBytes(binBytes) }

        val logCsv = File(tmp, "wot.csv").apply {
            writeText(
                buildString {
                    appendLine("Log started at: 01.01.2026 12:00:00")
                    appendLine("TIME,nmot,wdkba,pvdks_w,pus_w,ldtvm,gangi,pssol_w,rl_w,rlsol_w")
                    appendLine("sec,rpm,%,mbar,mbar,%,gear,mbar,%,%")
                    for (i in 0 until 15) {
                        appendLine("${i * 0.1},2000,99.5,1400,1000,30,3,1800,120,140")
                        appendLine("${i * 0.1 + 0.05},2000,99.5,2100,1000,80,3,2200,160,180")
                        appendLine("${i * 0.1 + 0.06},4000,99.5,1500,1000,30,3,1800,125,145")
                        appendLine("${i * 0.1 + 0.08},4000,99.5,2300,1000,80,3,2300,175,190")
                    }
                }
            )
        }

        TestCarFixture.unconfined(root = File(tmp, "store"), deleteRootOnClose = false).use { fixture ->
            val opened = fixture.openCar(
                family = EcuPlatform.MOTRONIC,
                bin = bin,
                xdf = xdf,
                carName = "1.8T AGU",
                customerName = "Tester",
                openDraft = true,
                awaitParse = true,
            )
            val rev = fixture.logLibrary.defaultRevision(opened.car)!!.number
            val imported = fixture.logLibrary.import(opened.car, rev, listOf(logCsv))
            assertTrue(imported.all { it is ImportResult.Imported }, "Expected WOT log import to succeed: $imported")

            val kfldrlDef = fixture.defs.first { it.tableName == "KFLDS" }
            val kfldimxDef = fixture.defs.first { it.tableName == "LDSMXN" }
            fixture.selectMap(CalibrationMapSlot.KFLDRL, kfldrlDef)
            fixture.selectMap(CalibrationMapSlot.KFLDIMX, kfldimxDef)

            setContent {
                fixture.ProvideKoin {
                    ui.screens.ldrpid.LdrpidScreen()
                }
            }
            waitForIdle()

            onNodeWithTag("ldrpid-platform-unsupported").assertExists()
            onNodeWithText("Write 2 maps to Rev. 1").assertIsNotEnabled()
            onNodeWithText("Write KFLDRL to Rev. 1").assertDoesNotExist()
            onNodeWithText("Write KFLDIMX to Rev. 1").assertDoesNotExist()
            onNodeWithTag("ldrpid-write-kfldrl-tick").assertDoesNotExist()
            onNodeWithTag("ldrpid-write-kfldimx-tick").assertDoesNotExist()
        }
    }

    // ── Seam #5a: MED9 Optimizer normalizes transposed KFMIOP ────────────

    @Test
    fun `MED9 Optimizer pipeline normalizes transposed RPM-on-X KFMIOP and produces valid KFMIRL inverse`() {
        // Raw MED9 binary layout: xAxis = RPM (4 cols), yAxis = Load % (4 rows)
        val med9RpmOnX = arrayOf(1500.0, 4000.0, 5000.0, 6500.0)
        val med9LoadOnY = arrayOf(20.0, 60.0, 120.0, 180.0)
        val med9Z = Array(med9LoadOnY.size) { loadIdx ->
            Array(med9RpmOnX.size) { rpmIdx ->
                10.0 + loadIdx * 22.0 + rpmIdx * 1.0
            }
        }
        val rawMed9Kfmiop = Map3d(med9RpmOnX, med9LoadOnY, med9Z)

        // KFMIRL: xAxis = Torque %, yAxis = RPM
        val irlTorque = arrayOf(10.0, 30.0, 50.0, 70.0, 85.0)
        val irlRpm = arrayOf(1500.0, 4000.0, 5000.0, 6500.0)
        val irlZ = Array(irlRpm.size) { Array(irlTorque.size) { c -> 20.0 + c * 40.0 } }
        val kfmirl = Map3d(irlTorque, irlRpm, irlZ)

        // WOT logs torque-capped at 4000 and 5000 RPM (>= TORQUE_RAMP_RPM_THRESHOLD, rlsol = 140 < 191 * 0.95)
        val n = 20
        val rpms = List(10) { 4000.0 } + List(10) { 5000.0 }
        val values = mapOf(
            Me7LogFileContract.Header.RPM_COLUMN_HEADER to rpms,
            Me7LogFileContract.Header.THROTTLE_PLATE_ANGLE_HEADER to List(n) { 99.6 },
            Me7LogFileContract.Header.REQUESTED_LOAD_HEADER to List(n) { 140.0 },
            Me7LogFileContract.Header.ACTUAL_LOAD_HEADER to List(n) { 138.0 },
            Me7LogFileContract.Header.ENGINE_LOAD_HEADER to List(n) { 138.0 },
            Me7LogFileContract.Header.REQUESTED_PRESSURE_HEADER to List(n) { 2100.0 },
            Me7LogFileContract.Header.ABSOLUTE_BOOST_PRESSURE_ACTUAL_HEADER to List(n) { 2090.0 },
            Me7LogFileContract.Header.BAROMETRIC_PRESSURE_HEADER to List(n) { 1013.0 },
            Me7LogFileContract.Header.WASTEGATE_DUTY_CYCLE_HEADER to List(n) { 65.0 },
            Me7LogFileContract.Header.TIME_STAMP_COLUMN_HEADER to List(n) { it * 0.1 }
        )

        val result = EcuModules.forPlatform(EcuPlatform.MED9).optimizer.analyze(
            EcuOptimizerAdapter.AnalysisRequest(
                values = values,
                kfmiopMap = rawMed9Kfmiop,
                kfmirlMap = kfmirl,
                ldrxnTarget = 191.0,
                minThrottleAngle = 80.0
            )
        )
        assertNotNull(result, "MED9 optimizer must return a result")

        val kfmiopDelta = result.suggestedMaps.kfmiop
        assertNotNull(
            kfmiopDelta,
            "MED9 optimizer must normalize transposed (x=RPM, y=Load) KFMIOP and detect torque-capped RPM rows"
        )
        // Canonical algorithm orientation: xAxis = Load, yAxis = RPM
        assertEquals(med9LoadOnY.toList(), kfmiopDelta.suggested.xAxis.toList())
        assertEquals(med9RpmOnX.toList(), kfmiopDelta.suggested.yAxis.toList())
        // 3000 RPM (row 1) and 4500 RPM (row 2) scaled up; 1500 RPM (row 0) and 6000 RPM (row 3) untouched
        assertEquals(kfmiopDelta.current.zAxis[0][3], kfmiopDelta.suggested.zAxis[0][3], 1e-6)
        assertTrue(kfmiopDelta.suggested.zAxis[1][3] > kfmiopDelta.current.zAxis[1][3] * 1.2)
        assertTrue(kfmiopDelta.suggested.zAxis[2][3] > kfmiopDelta.current.zAxis[2][3] * 1.2)
        assertEquals(kfmiopDelta.current.zAxis[3][3], kfmiopDelta.suggested.zAxis[3][3], 1e-6)

        val kfmirlDelta = result.suggestedMaps.kfmirl
        assertNotNull(kfmirlDelta, "MED9 optimizer must build KFMIRL inverse from normalized KFMIOP suggestion")
    }

    // ── Seam #5b: Agent MCP mxt_optimize round-trips MED9 rectangular KFMIOP ──

    @Test
    fun `Agent mxt_optimize normalizes MED9 rectangular KFMIOP and denormalizes back to RPM-on-X on BIN write`(
        @TempDir tmp: File
    ) {
        // Rectangular 3 loads (Y) × 4 RPMs (X) so an un-transposed write would corrupt dimensions/bytes
        val xdf = File(tmp, "med9_iop.xdf").apply {
            writeText(
                """
                <XDFFORMAT version="1.60">
                  <XDFTABLE uniqueid="0x1">
                    <title>Optimal Engine Torque (KFMIOP)</title>
                    <description>Kennfeld optimales Motormoment</description>
                    <XDFAXIS id="x">
                      <EMBEDDEDDATA mmedtypeflags="0x00" mmedaddress="0x0010" mmedelementsizebits="16" mmedcolcount="4" mmedmajorstridebits="0" mmedminorstridebits="0" />
                      <units>1/min</units><indexcount>4</indexcount><MATH equation="X*0.25"><VAR id="X" /></MATH>
                    </XDFAXIS>
                    <XDFAXIS id="y">
                      <EMBEDDEDDATA mmedtypeflags="0x00" mmedaddress="0x0020" mmedelementsizebits="16" mmedcolcount="3" mmedmajorstridebits="0" mmedminorstridebits="0" />
                      <units>%</units><indexcount>3</indexcount><MATH equation="X*0.0234375"><VAR id="X" /></MATH>
                    </XDFAXIS>
                    <XDFAXIS id="z">
                      <EMBEDDEDDATA mmedtypeflags="0x00" mmedaddress="0x0030" mmedelementsizebits="16" mmedrowcount="3" mmedcolcount="4" mmedmajorstridebits="0" mmedminorstridebits="0" />
                      <units>%</units><MATH equation="X*0.01"><VAR id="X" /></MATH>
                    </XDFAXIS>
                  </XDFTABLE>
                </XDFFORMAT>
                """.trimIndent()
            )
        }
        val binBytes = ByteArray(256)
        fun putBe16(offset: Int, v: Int) {
            binBytes[offset] = ((v ushr 8) and 0xFF).toByte()
            binBytes[offset + 1] = (v and 0xFF).toByte()
        }
        // X = RPM: 1500, 4000, 5000, 6500 (equation X*0.25 -> raw = rpm*4)
        listOf(1500, 4000, 5000, 6500).forEachIndexed { i, rpm -> putBe16(0x10 + i * 2, rpm * 4) }
        // Y = Load %: ~40, 100, 160 (equation X*0.0234375 -> raw = load/0.0234375)
        listOf(40.0, 100.0, 160.0).forEachIndexed { i, load -> putBe16(0x20 + i * 2, (load / 0.0234375).toInt()) }
        // Z = 3 rows (load) × 4 cols (RPM), equation X*0.01 -> raw = torque*100
        for (r in 0 until 3) {
            for (c in 0 until 4) {
                val torquePct = 20.0 + r * 20.0 + c * 1.0 // max ~63%, plenty of room for 1.3x scale!
                putBe16(0x30 + (r * 4 + c) * 2, (torquePct * 100).toInt())
            }
        }
        val bin = File(tmp, "med9.bin").apply { writeBytes(binBytes) }
        val logCsv = File(tmp, "med9_wot.csv").apply {
            writeText(
                buildString {
                    appendLine("Log started at: 01.01.2026 12:00:00")
                    appendLine("TIME,nmot,wdkba,rlsol_w,rl_w,pssol_w,pvdks_w,pus_w,ldtvm")
                    appendLine("sec,rpm,%,%,%,mbar,mbar,mbar,%")
                    for (i in 0 until 10) {
                        appendLine("${i * 0.1},4000,99.6,140,138,2100,2090,1013,65")
                        appendLine("${i * 0.1 + 0.05},5000,99.6,140,138,2100,2090,1013,65")
                    }
                }
            )
        }

        val storeDir = File(tmp, "agent-store")
        val store = ProjectStore(storeDir)
        val customer = store.addCustomer("Tester")
        val car = store.createCar(
            customer.id,
            "MK5 GTI MED9",
            EcuPlatform.MED9,
            bin,
            CarDefinitions(xdf = xdf.absolutePath),
            null,
            null
        )

        val draftBin = MxTAgentEngine(storeRoot = storeDir).use { engine ->
            val server = MxTMcpServer(engine)
            fun call(id: Int, name: String, args: JsonObject): JsonObject {
                val req = buildJsonObject {
                    put("jsonrpc", "2.0")
                    put("id", id)
                    put("method", "tools/call")
                    putJsonObject("params") {
                        put("name", name)
                        put("arguments", args)
                    }
                }
                val reply = json.parseToJsonElement(server.handleMessage(json.encodeToString(JsonObject.serializer(), req))!!).jsonObject
                return json.parseToJsonElement(
                    reply["result"]!!.jsonObject["content"]!!.jsonArray.first().jsonObject["text"]!!.jsonPrimitive.content
                ).jsonObject
            }

            assertTrue(call(1, "mxt_project", buildJsonObject { put("action", "open_car"); put("car_name", "MK5 GTI MED9") })["ok"]!!.jsonPrimitive.boolean)
            val draftRes = call(2, "mxt_project", buildJsonObject { put("action", "create_draft") })
            assertTrue(draftRes["ok"]!!.jsonPrimitive.boolean)
            val draftBinPath = draftRes["bin_path"]?.jsonPrimitive?.content ?: File(store.carDir(car.id), "draft/R1.bin").absolutePath
            val logLoadRes = call(3, "mxt_logs", buildJsonObject {
                put("action", "load")
                put("paths", buildJsonArray { add(kotlinx.serialization.json.JsonPrimitive(logCsv.absolutePath)) })
            })
            assertTrue(logLoadRes["ok"]!!.jsonPrimitive.boolean, "mxt_logs load failed: $logLoadRes")

            val optRes = call(4, "mxt_optimize", buildJsonObject {
                put("ldrxn_target", 191.0)
                put("apply_to_draft", true)
                put("targets", buildJsonArray { add(kotlinx.serialization.json.JsonPrimitive("KFMIOP")) })
            })
            assertTrue(optRes["ok"]!!.jsonPrimitive.boolean, "mxt_optimize failed: $optRes")
            val writeRes = optRes["write_result"]?.jsonObject
            assertNotNull(writeRes, "Expected KFMIOP write_result from MED9 mxt_optimize: $optRes")
            assertTrue(writeRes["ok"]!!.jsonPrimitive.boolean, "Expected KFMIOP write to succeed: $writeRes")
            File(draftBinPath)
        }

        // Re-parse the written draft BIN through XdfParser + BinParser to prove orientation is intact!
        val (_, defs) = xdf.inputStream().use { XdfParser.parseToList(it) }
        val reparsed = draftBin.inputStream().use { BinParser.parseToList(it, defs) }
            .first { it.first.tableName.contains("KFMIOP") }.second
        assertEquals(3, reparsed.zAxis.size, "Written MED9 KFMIOP must keep 3 load rows")
        assertEquals(4, reparsed.zAxis[0].size, "Written MED9 KFMIOP must keep 4 RPM columns")
        // Col 0 (1500 RPM) & Col 3 (6000 RPM) unchanged (~60, ~63 at row 2); Col 1 (3000) & Col 2 (4500) scaled up by ~1.3x!
        assertEquals(60.0, reparsed.zAxis[2][0], 0.05)
        assertEquals(63.0, reparsed.zAxis[2][3], 0.05)
        assertTrue(reparsed.zAxis[2][1] > 75.0, "3000 RPM column must be scaled up in MED9 BIN, got ${reparsed.zAxis[2][1]}")
        assertTrue(reparsed.zAxis[2][2] > 75.0, "4500 RPM column must be scaled up in MED9 BIN, got ${reparsed.zAxis[2][2]}")
    }

    // ── Seam #6: MED9 KFLDHBN profile key must bind, not silently drop ───

    @Test
    fun `MED9 profile KFLDHBN binds to a CalibrationMapSlot and is never silently dropped`(@TempDir tmp: File) {
        val xdf = File("example/med9/1K090711S.xdf")
        val bin = File("example/med9/MED9_STOCK.bin")
        TestCarFixture.unconfined(root = File(tmp, "med9-store"), deleteRootOnClose = false).use { fixture ->
            fixture.openCar(family = EcuPlatform.MED9, bin = bin, xdf = xdf, awaitParse = false)
            fixture.awaitTables()
            val med9Profile = ProfileCatalog.loadBundledProfiles().first { it.ecuPlatform == EcuPlatform.MED9.name }
            assertTrue("KFLDHBN" in med9Profile.mapDefinitions, "Expected KFLDHBN in MED9 bundled profile")

            val refusal = fixture.applyProfile(med9Profile)
            assertTrue(refusal == null, "Expected MED9 profile to apply cleanly, got refusal=$refusal")

            val selectedNames = CalibrationMapSlot.entries
                .mapNotNull { slot -> fixture.findMap(slot)?.first?.tableName }
            assertTrue(
                selectedNames.any { it.contains("KFLDHBN", ignoreCase = true) },
                "ProfileCatalog / AppProjectController must resolve MED9 KFLDHBN into CalibrationMapSlot.KFLDHBN instead of silently skipping it; resolved=$selectedNames"
            )
            assertNotNull(fixture.findMap(CalibrationMapSlot.KFLDHBN), "KFLDHBN slot must resolve")
            val snapshot = EcuCalibrationSnapshot.fromMapList(
                mapList = fixture.tables,
                platform = EcuPlatform.MED9,
                label = "MED9",
                profile = med9Profile,
                selectedMaps = fixture.calibration.selectedMapAssignments()
            )
            assertNotNull(snapshot.kfldhbn, "EcuCalibrationSnapshot must resolve MED9 KFLDHBN")
        }
    }

    @Test
    fun `every bundled profile mapDefinitions key is recognized by ProfileCatalog with zero silent drops`() {
        val profiles = ProfileCatalog.loadBundledProfiles()
        assertTrue(profiles.isNotEmpty(), "Expected bundled profiles to be loaded")
        val unknownByProfile = profiles.mapNotNull { profile ->
            val unknown = ProfileCatalog.unrecognizedMapKeys(profile)
            if (unknown.isEmpty()) null else "${profile.name}: $unknown"
        }
        assertTrue(
            unknownByProfile.isEmpty(),
            "Bundled profiles contain mapDefinitions keys silently ignored by ProfileCatalog:\n${unknownByProfile.joinToString("\n")}"
        )
    }
}

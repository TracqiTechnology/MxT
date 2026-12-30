package agent

import data.parser.a2l.A2lParser
import data.parser.bin.BinParser
import data.parser.csv.WinOlsCsvDefinitionAdapter
import data.parser.csv.WinOlsCsvParser
import data.parser.kp.KpDefinitionAdapter
import data.parser.kp.KpHintParser
import data.parser.xdf.XdfParser
import domain.model.me7.Me7Checksum
import kotlinx.serialization.json.add
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.double
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Pass 2 reproduce-first TDD + comprehensive disk-readback physical invariant sweep across all
 * calculators (`krkte`, `mlhfm` closed/open, `plsol`, `kfmiop` matrix/scalar/`MDNORM`, `kfmirl`,
 * `kfzw`, `kfzwop`, `kfvpdksd`, `wdkugdn`, `ldrpid`, `map_5120`, `fkkvs`, MED17 `fuel_trim` &
 * `dual_injection`, `mxt_optimize`) and definition formats (XDF, WinOLS KP, WinOLS CSV, A2L).
 */
class CalculatorDiskReadbackInvariantTest {

    @Test
    fun `me7Ldrpid snaps KFLDIMX axis to stored counts, caps at maxEncodableX, reports measured_duty_cells, and passes disk readback`(
        @TempDir tmp: File
    ) {
        // Synthetic ME7 BIN where KFLDIMX has an 8-bit 5.0*X pressure axis (maxEncodableX = 255 * 5.0 = 1275.0 mbar!)
        // while the WOT log reaches 1500 mbar relative boost (plsol_w = 2500, pus_w = 1000).
        // Without calculateWithCounts(storedLoad, maxEncodableX), KFLDIMX X-axis expands to 1500 mbar (overflowing 8-bit W5!)
        // and diagnostics[*].measured_duty_cells reports 0 despite dense WOT duty samples!
        val buf = ByteBuffer.allocate(1024).order(ByteOrder.BIG_ENDIAN)
        // KFLDRL X @ 0x100 (4 duty cols, 8-bit 1.0*X): [10, 40, 70, 95]
        listOf(10, 40, 70, 95).forEachIndexed { i, v -> buf.put(0x100 + i, v.toByte()) }
        // Shared RPM Y @ 0x110 (4 RPM rows, 16-bit 1.0*X): [2500, 3500, 4500, 5500]
        listOf(2500, 3500, 4500, 5500).forEachIndexed { i, v -> buf.putShort(0x110 + i * 2, v.toShort()) }
        // KFLDRL Z @ 0x120 (4x4, 8-bit 1.0*X): linear [10, 40, 70, 95]
        for (r in 0 until 4) listOf(10, 40, 70, 95).forEachIndexed { c, v -> buf.put(0x120 + r * 4 + c, v.toByte()) }

        // KFLDIMX X @ 0x200 (4 rel-pressure cols, 8-bit 5.0*X! maxEncodable = 1275.0 mbar): [200, 450, 700, 950] -> raw [40, 90, 140, 190]
        listOf(40, 90, 140, 190).forEachIndexed { i, v -> buf.put(0x200 + i, v.toByte()) }
        // KFLDIMX Z @ 0x220 (4x4, 8-bit 1.0*X): [25, 50, 72, 88]
        for (r in 0 until 4) listOf(25, 50, 72, 88).forEachIndexed { c, v -> buf.put(0x220 + r * 4 + c, v.toByte()) }

        val binFile = File(tmp, "ldrpid_narrow.bin").apply { writeBytes(buf.array()) }
        val draftFile = File(tmp, "ldrpid_narrow.draft.bin")
        val xdfFile = File(tmp, "ldrpid_narrow.xdf").apply {
            writeText(
                """
                <XDFFORMAT version="1.60">
                  <XDFHEADER>
                    <deftitle>LdrpidNarrow</deftitle>
                    <DEFAULTS datasizeinbits="8" sigdigits="2" outputtype="1" signed="0" lsbfirst="0" float="0" />
                  </XDFHEADER>
                  <XDFTABLE uniqueid="0x1" flags="0x0">
                    <title>KFLDRL</title>
                    <XDFAXIS id="x"><EMBEDDEDDATA mmedaddress="0x100" mmedelementsizebits="8" mmedcolcount="4"/><indexcount>4</indexcount><units>%</units><MATH equation="1.0 * X"><VAR id="X"/></MATH></XDFAXIS>
                    <XDFAXIS id="y"><EMBEDDEDDATA mmedaddress="0x110" mmedelementsizebits="16" mmedcolcount="4"/><indexcount>4</indexcount><units>RPM</units><MATH equation="1.0 * X"><VAR id="X"/></MATH></XDFAXIS>
                    <XDFAXIS id="z"><EMBEDDEDDATA mmedaddress="0x120" mmedelementsizebits="8" mmedrowcount="4" mmedcolcount="4"/><units>%</units><MATH equation="1.0 * X"><VAR id="X"/></MATH></XDFAXIS>
                  </XDFTABLE>
                  <XDFTABLE uniqueid="0x2" flags="0x0">
                    <title>KFLDIMX</title>
                    <XDFAXIS id="x"><EMBEDDEDDATA mmedaddress="0x200" mmedelementsizebits="8" mmedcolcount="4"/><indexcount>4</indexcount><units>mbar</units><MATH equation="5.0 * X"><VAR id="X"/></MATH></XDFAXIS>
                    <XDFAXIS id="y"><EMBEDDEDDATA mmedaddress="0x110" mmedelementsizebits="16" mmedcolcount="4"/><indexcount>4</indexcount><units>RPM</units><MATH equation="1.0 * X"><VAR id="X"/></MATH></XDFAXIS>
                    <XDFAXIS id="z"><EMBEDDEDDATA mmedaddress="0x220" mmedelementsizebits="8" mmedrowcount="4" mmedcolcount="4"/><units>%</units><MATH equation="1.0 * X"><VAR id="X"/></MATH></XDFAXIS>
                  </XDFTABLE>
                </XDFFORMAT>
                """.trimIndent()
            )
        }

        // Log sweeping duty cycles (10%, 40%, 70%, 95%) across 2500..5500 RPM with boost up to 2513 mbar abs (1513 mbar rel > 1275 max!)
        val ldrLog = File(tmp, "ldrpid.csv").apply {
            writeText(
                buildString {
                    appendLine("TIME,nmot,wdkba,ldtvm,pvdks_w,pus_w,plsol_w,gangi")
                    appendLine("s,RPM,%,%,mbar,mbar,mbar,-")
                    var t = 0.0
                    val dutiesAndPress = listOf(10.0 to 1250.0, 40.0 to 1650.0, 70.0 to 2100.0, 95.0 to 2513.0)
                    for ((duty, absP) in dutiesAndPress) {
                        for (rpm in listOf(2500, 3500, 4500, 5500)) {
                            repeat(6) {
                                appendLine("${"%.2f".format(java.util.Locale.ROOT, t)},$rpm,99.0,$duty,$absP,1000.0,$absP,3")
                                t += 0.05
                            }
                        }
                    }
                }
            )
        }

        MxTAgentEngine(File(tmp, "store")).use { engine ->
            assertTrue(engine.callTool("mxt_load_ecu", buildJsonObject {
                put("definition_path", xdfFile.absolutePath)
                put("bin_path", binFile.absolutePath)
                put("platform", "ME7")
                put("create_draft", true)
                put("draft_path", draftFile.absolutePath)
            })["ok"]!!.jsonPrimitive.boolean)
            assertTrue(engine.callTool("mxt_logs", buildJsonObject {
                put("action", "load")
                put("path", ldrLog.absolutePath)
            })["ok"]!!.jsonPrimitive.boolean)

            val res = engine.callTool("mxt_calibrate_me7", buildJsonObject {
                put("calculator", "ldrpid")
                put("apply_to_draft", true)
            })
            assertTrue(res["ok"]!!.jsonPrimitive.boolean, "me7Ldrpid must succeed without 8-bit KFLDIMX axis overflow: $res")
            val writeRes = assertNotNull(res["write_result"]?.jsonObject)
            assertTrue(writeRes["ok"]!!.jsonPrimitive.boolean, "me7Ldrpid write_result must succeed: $writeRes")

            val diagRows = res["diagnostics"]!!.jsonArray
            val totalMeasuredCells = diagRows.sumOf { it.jsonObject["measured_duty_cells"]!!.jsonPrimitive.int }
            assertTrue(totalMeasuredCells > 0, "me7Ldrpid diagnostics must report non-zero measured_duty_cells from calculateWithCounts, got $diagRows")
        }

        val defs = FileInputStream(xdfFile).use { XdfParser.parseToList(it).second }
        val diskMaps = FileInputStream(draftFile).use { BinParser.parseToList(it, defs) }.associateBy { it.first.tableName }
        val imxDisk = assertNotNull(diskMaps["KFLDIMX"]).second
        val drlDisk = assertNotNull(diskMaps["KFLDRL"]).second
        assertTrue(imxDisk.xAxis.last() <= 1275.0 + 1e-6, "KFLDIMX X-axis must cap at 1275.0 mbar: ${imxDisk.xAxis.toList()}")
        assertTrue(imxDisk.xAxis.toList().zipWithNext().all { (a, b) -> b > a }, "KFLDIMX X-axis must stay strictly monotonic")
        assertTrue(imxDisk.xAxis.all { abs(it - kotlin.math.round(it / 5.0) * 5.0) < 1e-6 }, "KFLDIMX X-axis must snap to 5.0-mbar stored steps")
        for (row in drlDisk.zAxis) {
            assertTrue(row.all { it in 0.0..100.0 }, "KFLDRL duty cells must stay within 0..100%: ${row.toList()}")
        }
    }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    @Test
    fun `calcKfmiop handles DS1 1x1 scalar KFMIOP and MED17 matrix KFMIOP with companion MDNORM atomic disk readback`(
        @TempDir tmp: File
    ) {
        // Part A: DS1 1x1 scalar KFMIOP (empty X/Y axes, 16-bit 0.0234375*X load ceiling at 0x100, initially 250.0% = raw 10667)
        val scalarBuf = ByteBuffer.allocate(512).order(ByteOrder.LITTLE_ENDIAN)
        scalarBuf.putShort(0x100, 10667.toShort()) // ~250.008%
        val scalarBin = File(tmp, "ds1_scalar.bin").apply { writeBytes(scalarBuf.array()) }
        val scalarDraft = File(tmp, "ds1_scalar.draft.bin")
        val scalarXdf = File(tmp, "ds1_scalar.xdf").apply {
            writeText(
                """
                <XDFFORMAT version="1.60">
                  <XDFHEADER>
                    <deftitle>Ds1ScalarKfmiop</deftitle>
                    <DEFAULTS datasizeinbits="16" sigdigits="2" outputtype="1" signed="0" lsbfirst="1" float="0" />
                  </XDFHEADER>
                  <XDFTABLE uniqueid="0x1" flags="0x0">
                    <title>Opt eng tq</title>
                    <description>KFMIOP DS1 scalar max load ceiling</description>
                    <XDFAXIS id="x"><indexcount>1</indexcount></XDFAXIS>
                    <XDFAXIS id="y"><indexcount>1</indexcount></XDFAXIS>
                    <XDFAXIS id="z"><EMBEDDEDDATA mmedaddress="0x100" mmedelementsizebits="16" mmedrowcount="1" mmedcolcount="1"/><units>%</units><MATH equation="0.0234375 * X"><VAR id="X"/></MATH></XDFAXIS>
                  </XDFTABLE>
                </XDFFORMAT>
                """.trimIndent()
            )
        }

        MxTAgentEngine(File(tmp, "store_scalar")).use { engine ->
            assertTrue(engine.callTool("mxt_load_ecu", buildJsonObject {
                put("definition_path", scalarXdf.absolutePath)
                put("bin_path", scalarBin.absolutePath)
                put("platform", "MED17")
                put("create_draft", true)
                put("draft_path", scalarDraft.absolutePath)
            })["ok"]!!.jsonPrimitive.boolean)

            val res = engine.callTool("mxt_calibrate_med17", buildJsonObject {
                put("calculator", "kfmiop")
                put("target_max_load", 315.0)
                put("apply_to_draft", true)
            })
            assertTrue(res["ok"]!!.jsonPrimitive.boolean, "DS1 1x1 scalar KFMIOP must succeed: $res")
            assertTrue(res["is_scalar"]!!.jsonPrimitive.boolean)
            assertTrue(res["write_result"]!!.jsonObject["ok"]!!.jsonPrimitive.boolean)
        }
        val scalarDefs = FileInputStream(scalarXdf).use { XdfParser.parseToList(it).second }
        val scalarDisk = FileInputStream(scalarDraft).use { BinParser.parseToList(it, scalarDefs) }.single().second
        assertEquals(315.0, scalarDisk.zAxis[0][0], 0.01, "DS1 scalar contains the requested Max Load")

        // Part B: Max Load 210% -> 317.5% makes 500 Nm * 317.5 / 210 = 755.95 Nm.
        // The two 10 Nm encodings require 760 Nm in all three scalars.
        val matBuf = ByteBuffer.allocate(512).order(ByteOrder.LITTLE_ENDIAN)
        // X load @ 0x100 (4 cols, 16-bit 0.0234375*X): [50, 110, 160, 210] -> raw [2133, 4693, 6827, 8960]
        listOf(2133, 4693, 6827, 8960).forEachIndexed { i, v -> matBuf.putShort(0x100 + i * 2, v.toShort()) }
        // Y RPM @ 0x120 (3 rows, 16-bit 0.25*X): [2000, 4500, 6800] -> raw [8000, 18000, 27200]
        listOf(8000, 18000, 27200).forEachIndexed { i, v -> matBuf.putShort(0x120 + i * 2, v.toShort()) }
        // Z torque @ 0x140 (3x4, 16-bit 0.00152587890625*X, max = 99.99847%): [25%, 55%, 78%, 96%] -> raw [16384, 36045, 51118, 62915]
        for (r in 0 until 3) {
            listOf(16384, 36045, 51118, 62915).forEachIndexed { c, v ->
                matBuf.putShort(0x140 + (r * 4 + c) * 2, v.toShort())
            }
        }
        // MDNORM @ 0x1A0 (10.0*X, 10 Nm step): 500.0 Nm -> raw 50
        // MoF_trqNorm_C @ 0x1A2 (10.0*X, 10 Nm step, listed BEFORE MDNORM in XDF): 500.0 Nm -> raw 50
        // MoX_trqNorm_C @ 0x1A4 (0.1*X, 0.1 Nm step): 500.0 Nm -> raw 5000
        matBuf.putShort(0x1A0, 50.toShort())
        matBuf.putShort(0x1A2, 50.toShort())
        matBuf.putShort(0x1A4, 5000.toShort())

        val matBin = File(tmp, "med17_mdnorm.bin").apply { writeBytes(matBuf.array()) }
        val matDraft = File(tmp, "med17_mdnorm.draft.bin")
        val matXdf = File(tmp, "med17_mdnorm.xdf").apply {
            writeText(
                """
                <XDFFORMAT version="1.60">
                  <XDFHEADER>
                    <deftitle>Med17Mdnorm</deftitle>
                    <DEFAULTS datasizeinbits="16" sigdigits="2" outputtype="1" signed="0" lsbfirst="1" float="0" />
                  </XDFHEADER>
                  <XDFTABLE uniqueid="0x1" flags="0x0">
                    <title>Opt eng tq</title>
                    <description>KFMIOP optimal engine torque</description>
                    <XDFAXIS id="x"><EMBEDDEDDATA mmedaddress="0x100" mmedelementsizebits="16" mmedcolcount="4"/><indexcount>4</indexcount><units>%</units><MATH equation="0.0234375 * X"><VAR id="X"/></MATH></XDFAXIS>
                    <XDFAXIS id="y"><EMBEDDEDDATA mmedaddress="0x120" mmedelementsizebits="16" mmedcolcount="3"/><indexcount>3</indexcount><units>RPM</units><MATH equation="0.25 * X"><VAR id="X"/></MATH></XDFAXIS>
                    <XDFAXIS id="z"><EMBEDDEDDATA mmedaddress="0x140" mmedelementsizebits="16" mmedrowcount="3" mmedcolcount="4"/><units>%</units><MATH equation="0.00152587890625 * X"><VAR id="X"/></MATH></XDFAXIS>
                  </XDFTABLE>
                  <XDFTABLE uniqueid="0x20" flags="0x0">
                    <title>Max indexed eng tq for tq normalization</title>
                    <description>MoF_trqNorm_C torque normalization</description>
                    <XDFAXIS id="x"><indexcount>1</indexcount></XDFAXIS>
                    <XDFAXIS id="y"><indexcount>1</indexcount></XDFAXIS>
                    <XDFAXIS id="z"><EMBEDDEDDATA mmedaddress="0x1A2" mmedelementsizebits="16" mmedrowcount="1" mmedcolcount="1"/><units>Nm</units><MATH equation="10.0 * X"><VAR id="X"/></MATH></XDFAXIS>
                  </XDFTABLE>
                  <XDFTABLE uniqueid="0x2" flags="0x0">
                    <title>Max indexed eng tq for tq normalization</title>
                    <description>MDNORM maximum torque</description>
                    <XDFAXIS id="x"><indexcount>1</indexcount></XDFAXIS>
                    <XDFAXIS id="y"><indexcount>1</indexcount></XDFAXIS>
                    <XDFAXIS id="z"><EMBEDDEDDATA mmedaddress="0x1A0" mmedelementsizebits="16" mmedrowcount="1" mmedcolcount="1"/><units>Nm</units><MATH equation="10.0 * X"><VAR id="X"/></MATH></XDFAXIS>
                  </XDFTABLE>
                  <XDFTABLE uniqueid="0x21" flags="0x0">
                    <title>Max indexed eng tq for tq normalization</title>
                    <description>MoX_trqNorm_C torque normalization</description>
                    <XDFAXIS id="x"><indexcount>1</indexcount></XDFAXIS>
                    <XDFAXIS id="y"><indexcount>1</indexcount></XDFAXIS>
                    <XDFAXIS id="z"><EMBEDDEDDATA mmedaddress="0x1A4" mmedelementsizebits="16" mmedrowcount="1" mmedcolcount="1"/><units>Nm</units><MATH equation="0.1 * X"><VAR id="X"/></MATH></XDFAXIS>
                  </XDFTABLE>
                </XDFFORMAT>
                """.trimIndent()
            )
        }

        MxTAgentEngine(File(tmp, "store_mdnorm")).use { engine ->
            assertTrue(engine.callTool("mxt_load_ecu", buildJsonObject {
                put("definition_path", matXdf.absolutePath)
                put("bin_path", matBin.absolutePath)
                put("platform", "MED17")
                put("create_draft", true)
                put("draft_path", matDraft.absolutePath)
            })["ok"]!!.jsonPrimitive.boolean)

            val res = engine.callTool("mxt_calibrate_med17", buildJsonObject {
                put("calculator", "kfmiop")
                put("target_max_load", 317.5)
                put("apply_to_draft", true)
            })
            assertTrue(res["ok"]!!.jsonPrimitive.boolean, "MED17 KFMIOP + MDNORM failed: $res")
            assertEquals(null, res["encodable_overflow_warning"], "MDNORM scaling must eliminate encodable_overflow_warning: $res")
            assertTrue(res["write_result"]!!.jsonObject["ok"]!!.jsonPrimitive.boolean, "KFMIOP+MDNORM batch write failed: $res")
        }

        val matDefs = FileInputStream(matXdf).use { XdfParser.parseToList(it).second }
        val matDiskList = FileInputStream(matDraft).use { BinParser.parseToList(it, matDefs) }
        val iopDisk = assertNotNull(matDiskList.firstOrNull { it.first.tableName == "Opt eng tq" }).second
        val mdnormScalars = matDiskList.filter { it.first.tableName == "Max indexed eng tq for tq normalization" }
        assertEquals(3, mdnormScalars.size, "Expected all 3 synchronized torque-normalization scalars")
        for ((mDef, mMap) in mdnormScalars) {
            assertEquals(760.0, mMap.zAxis[0][0], 0.1, "Scalar ${mDef.tableDescription} must synchronize to snapped 760.0 Nm (not 756.0 on 0.1 Nm MoX)")
        }
        assertTrue(iopDisk.xAxis.last() > 280.0, "Rescaled KFMIOP load axis on disk must exceed 280%: ${iopDisk.xAxis.toList()}")
        assertTrue(iopDisk.zAxis.all { row -> row.all { it in 0.0..100.0 } }, "Scaled KFMIOP Z must fit cleanly within 0..100%")

        // Also verify Desktop UI KfmiopViewModel updates all 3 synchronized MDNORM/MoF/MoX scalars atomically!
        val uiDraftBin = matBin.copyTo(File(tmp, "med17_mdnorm_ui.bin"), overwrite = true)
        val uiTables = FileInputStream(uiDraftBin).use { BinParser.parseToList(it, matDefs) }
        val uiCal = di.FakeCalibrationRepository(
            domain.port.CalibrationState(tables = uiTables, tableDefinitions = matDefs, binFile = uiDraftBin, mapSource = uiDraftBin)
        ).apply {
            assignSlot(domain.port.CalibrationMapSlot.KFMIOP, uiTables.first { it.first.tableName == "Opt eng tq" })
        }
        val uiDraft = data.project.draft.Draft("med17-ui", 1, 0, uiDraftBin, java.time.Instant.EPOCH)
        val uiGateway = data.adapter.FileBinWriteGateway(
            writeTargetFlow = kotlinx.coroutines.flow.MutableStateFlow(data.project.draft.WriteTarget.ToDraft(uiDraft)),
            knownDefinitionsProvider = { matDefs }
        )
        val koinApp = di.MxTKoin.createApplication(
            listOf(
                di.fakeMxTModule(
                    dispatchers = di.TestDispatcherProvider(kotlinx.coroutines.test.UnconfinedTestDispatcher()),
                    calibration = uiCal,
                    binWriter = di.FakeBinWriteGateway(data.project.draft.WriteTarget.ToDraft(uiDraft)),
                    sharedAxes = di.FakeSharedAxisWorkspace(),
                    logsFactory = { di.FakeLogSessionRepository() }
                ),
                org.koin.dsl.module {
                    single<domain.port.BinWriteGateway> { uiGateway }
                    scope<di.CarScopeOwner> { scoped<domain.port.BinWriteGateway> { uiGateway } }
                }
            )
        )
        try {
            val ctx = data.project.CarContext.forPlatform(data.model.EcuPlatform.MED17)
            val (scope, _) = di.MxTKoin.openCarScope(koinApp.koin, ctx, "med17-kfmiop-ui")
            val ttVm = scope.get<ui.screens.torquetiming.TorqueTimingViewModel> { org.koin.core.parameter.parametersOf(ctx) }
            ttVm.updateMed17MaxLoad("317.5")
            ttVm.requestWrite()
            assertEquals(domain.port.BinWriteOutcome.Success, ttVm.confirmWrite())
            val uiDiskScalars = FileInputStream(uiDraftBin).use { BinParser.parseToList(it, matDefs) }
                .filter { it.first.tableName == "Max indexed eng tq for tq normalization" }
            assertEquals(3, uiDiskScalars.size)
            for ((mDef, mMap) in uiDiskScalars) {
                assertEquals(760.0, mMap.zAxis[0][0], 0.1, "KfmiopViewModel must update ${mDef.tableDescription} to 760.0 Nm")
            }
            kotlin.test.assertContentEquals(matDraft.readBytes(), uiDraftBin.readBytes(), "Agent and desktop Max Load write the same bytes")
            scope.close()
        } finally {
            koinApp.close()
        }
    }

    @Test
    fun `med17FuelTrim auto-detects logged ethanolpercent to isolate DS1 Gasoline vs Ethanol rk_w banks on disk`(
        @TempDir tmp: File
    ) {
        // Build a DS1 BIN with Gasoline switch 0 rk_w @ 0x140 and Ethanol switch 0 rk_w @ 0x240 sharing 3x3 RPM/Load axes
        val buf = ByteBuffer.allocate(768).order(ByteOrder.LITTLE_ENDIAN)
        // Load X @ 0x100 (3 cols, 16-bit 0.0234375*X): [30.0, 75.0, 140.0] -> raw [1280, 3200, 5973]
        listOf(1280, 3200, 5973).forEachIndexed { i, v -> buf.putShort(0x100 + i * 2, v.toShort()) }
        // RPM Y @ 0x120 (3 rows, 16-bit 0.25*X): [1500.0, 3000.0, 5000.0] -> raw [6000, 12000, 20000]
        listOf(6000, 12000, 20000).forEachIndexed { i, v -> buf.putShort(0x120 + i * 2, v.toShort()) }
        // Gasoline switch 0 Z @ 0x140 (3x3, 16-bit 0.0030517578125*X -> 100.0% = 32768)
        // Ethanol switch 0 Z @ 0x240 (3x3, 16-bit 0.0030517578125*X -> 100.0% = 32768)
        for (i in 0 until 9) {
            buf.putShort(0x140 + i * 2, 32768.toShort())
            buf.putShort(0x240 + i * 2, 32768.toShort())
        }

        val binFile = File(tmp, "ds1_trims.bin").apply { writeBytes(buf.array()) }
        val gasDraft = File(tmp, "ds1_gas.draft.bin")
        val ethDraft = File(tmp, "ds1_eth.draft.bin")
        val xdfFile = File(tmp, "ds1_trims.xdf").apply {
            writeText(
                """
                <XDFFORMAT version="1.60">
                  <XDFHEADER>
                    <deftitle>Ds1Trims</deftitle>
                    <DEFAULTS datasizeinbits="16" sigdigits="2" outputtype="1" signed="0" lsbfirst="1" float="0" />
                  </XDFHEADER>
                  <XDFTABLE uniqueid="0x1" flags="0x0">
                    <title>Fueling map switch 0</title>
                    <description>InjSys_facFuelMass_MAP Gasoline 0 = rk_w</description>
                    <XDFAXIS id="x"><EMBEDDEDDATA mmedaddress="0x100" mmedelementsizebits="16" mmedcolcount="3"/><indexcount>3</indexcount><units>%</units><MATH equation="0.0234375 * X"><VAR id="X"/></MATH></XDFAXIS>
                    <XDFAXIS id="y"><EMBEDDEDDATA mmedaddress="0x120" mmedelementsizebits="16" mmedcolcount="3"/><indexcount>3</indexcount><units>RPM</units><MATH equation="0.25 * X"><VAR id="X"/></MATH></XDFAXIS>
                    <XDFAXIS id="z"><EMBEDDEDDATA mmedaddress="0x140" mmedelementsizebits="16" mmedrowcount="3" mmedcolcount="3"/><units>%</units><MATH equation="0.0030517578125 * X"><VAR id="X"/></MATH></XDFAXIS>
                  </XDFTABLE>
                  <XDFTABLE uniqueid="0x2" flags="0x0">
                    <title>Fueling ethanol map switch 0</title>
                    <description>InjSys_facFuelMass_MAP Ethanol 0 = rk_w</description>
                    <XDFAXIS id="x"><EMBEDDEDDATA mmedaddress="0x100" mmedelementsizebits="16" mmedcolcount="3"/><indexcount>3</indexcount><units>%</units><MATH equation="0.0234375 * X"><VAR id="X"/></MATH></XDFAXIS>
                    <XDFAXIS id="y"><EMBEDDEDDATA mmedaddress="0x120" mmedelementsizebits="16" mmedcolcount="3"/><indexcount>3</indexcount><units>RPM</units><MATH equation="0.25 * X"><VAR id="X"/></MATH></XDFAXIS>
                    <XDFAXIS id="z"><EMBEDDEDDATA mmedaddress="0x240" mmedelementsizebits="16" mmedrowcount="3" mmedcolcount="3"/><units>%</units><MATH equation="0.0030517578125 * X"><VAR id="X"/></MATH></XDFAXIS>
                  </XDFTABLE>
                </XDFFORMAT>
                """.trimIndent()
            )
        }

        fun writeTrimLog(file: File, ethanolPct: Double, stftFactor: Double) {
            file.writeText(
                buildString {
                    appendLine("TIME,nmot_w,rl_w,wdkba,fr_w,fra_w,B_lr,lamsbg_w,tmot,mapswitch,ethanolpercent")
                    for (k in 0 until 30) {
                        appendLine("${k * 0.1},3000.0,75.0,25.0,$stftFactor,1.00,1,1.0,90.0,0,$ethanolPct")
                    }
                }
            )
        }
        val e10Log = File(tmp, "e10_trim.csv").also { writeTrimLog(it, ethanolPct = 0.0, stftFactor = 1.08) }   // +8% trim on E0
        val e75Log = File(tmp, "e75_trim.csv").also { writeTrimLog(it, ethanolPct = 100.0, stftFactor = 0.92) }  // -8% trim on E100

        val defs = FileInputStream(xdfFile).use { XdfParser.parseToList(it).second }

        // 1. E0 log with NO fuel_type / ethanol_pct passed -> must update ONLY Gasoline bank, leaving Ethanol bank at 100.0%!
        MxTAgentEngine(File(tmp, "store_e10")).use { engine ->
            assertTrue(engine.callTool("mxt_load_ecu", buildJsonObject {
                put("definition_path", xdfFile.absolutePath)
                put("bin_path", binFile.absolutePath)
                put("platform", "MED17")
                put("create_draft", true)
                put("draft_path", gasDraft.absolutePath)
            })["ok"]!!.jsonPrimitive.boolean)
            assertTrue(engine.callTool("mxt_logs", buildJsonObject { put("action", "load"); put("path", e10Log.absolutePath) })["ok"]!!.jsonPrimitive.boolean)

            val res = engine.callTool("mxt_calibrate_med17", buildJsonObject {
                put("calculator", "fuel_trim")
                put("apply_to_draft", true)
            })
            assertTrue(res["ok"]!!.jsonPrimitive.boolean, "E0 fuel_trim failed: $res")
            assertEquals(listOf("Fueling map switch 0"), res["rkw_targets"]!!.jsonArray.map { it.jsonPrimitive.content })
        }
        val gasDisk = FileInputStream(gasDraft).use { BinParser.parseToList(it, defs) }.associateBy { it.first.tableName }
        assertTrue(gasDisk["Fueling map switch 0"]!!.second.zAxis[1][1] > 105.0, "Gasoline bank must receive +8% trim")
        assertEquals(100.0, gasDisk["Fueling ethanol map switch 0"]!!.second.zAxis[1][1], 1e-4, "Ethanol bank must remain untouched at 100.0% on an E0 log!")

        // 2. E100 log with NO fuel_type / ethanol_pct passed -> must update ONLY Ethanol bank, leaving Gasoline bank at 100.0%!
        MxTAgentEngine(File(tmp, "store_e75")).use { engine ->
            assertTrue(engine.callTool("mxt_load_ecu", buildJsonObject {
                put("definition_path", xdfFile.absolutePath)
                put("bin_path", binFile.absolutePath)
                put("platform", "MED17")
                put("create_draft", true)
                put("draft_path", ethDraft.absolutePath)
            })["ok"]!!.jsonPrimitive.boolean)
            assertTrue(engine.callTool("mxt_logs", buildJsonObject { put("action", "load"); put("path", e75Log.absolutePath) })["ok"]!!.jsonPrimitive.boolean)

            val res = engine.callTool("mxt_calibrate_med17", buildJsonObject {
                put("calculator", "fuel_trim")
                put("apply_to_draft", true)
            })
            assertTrue(res["ok"]!!.jsonPrimitive.boolean, "E100 fuel_trim failed: $res")
            assertEquals(listOf("Fueling ethanol map switch 0"), res["rkw_targets"]!!.jsonArray.map { it.jsonPrimitive.content })
        }
        val ethDisk = FileInputStream(ethDraft).use { BinParser.parseToList(it, defs) }.associateBy { it.first.tableName }
        assertTrue(ethDisk["Fueling ethanol map switch 0"]!!.second.zAxis[1][1] < 95.0, "Ethanol bank must receive -8% trim")
        assertEquals(100.0, ethDisk["Fueling map switch 0"]!!.second.zAxis[1][1], 1e-4, "Gasoline bank must remain untouched at 100.0% on an E100 log!")

        // 3. A blend is on both tables: pump gas at 9.5 % trims the gasoline and the ethanol bank.
        val blendDraft = File(tmp, "blend_draft.bin")
        val blendLog = File(tmp, "e10_trim.csv").also { writeTrimLog(it, ethanolPct = 9.5, stftFactor = 1.08) }
        MxTAgentEngine(File(tmp, "store_blend")).use { engine ->
            assertTrue(engine.callTool("mxt_load_ecu", buildJsonObject {
                put("definition_path", xdfFile.absolutePath)
                put("bin_path", binFile.absolutePath)
                put("platform", "MED17")
                put("create_draft", true)
                put("draft_path", blendDraft.absolutePath)
            })["ok"]!!.jsonPrimitive.boolean)
            assertTrue(engine.callTool("mxt_logs", buildJsonObject { put("action", "load"); put("path", blendLog.absolutePath) })["ok"]!!.jsonPrimitive.boolean)
            val res = engine.callTool("mxt_calibrate_med17", buildJsonObject {
                put("calculator", "fuel_trim")
                put("apply_to_draft", true)
            })
            assertEquals(
                listOf("Fueling map switch 0", "Fueling ethanol map switch 0"),
                res["rkw_targets"]!!.jsonArray.map { it.jsonPrimitive.content },
                "$res",
            )
        }
        val blendDisk = FileInputStream(blendDraft).use { BinParser.parseToList(it, defs) }.associateBy { it.first.tableName }
        assertTrue(blendDisk["Fueling map switch 0"]!!.second.zAxis[1][1] > 105.0)
        assertTrue(blendDisk["Fueling ethanol map switch 0"]!!.second.zAxis[1][1] > 105.0)
    }

    @Test
    fun `full ME7 calculator and format sweep passes BinParser disk-readback physical invariants across XDF, KP, CSV, and A2L`(
        @TempDir tmp: File
    ) {
        // 1. Canonical ME7 5120 16-bit KFZW pair: sweep krkte, map_5120, kfmiop, kfmirl, kfzw (+ KFZW2 sibling),
        //    kfzwop (+ KFZWOP2 sibling), mlhfm (closed & open), kfvpdksd, wdkugdn, ldrpid, fkkvs, mxt_optimize!
        val bin5120 = File("binaries/me7/8D0907551M-0002-5120-16bit-kfzw.bin")
        val xdf5120 = File("binaries/me7/8D0907551M-0002-5120-16bit-kfzw.xdf")
        val wotLog = File("example/me7/logs/me7/me7logger.csv")
        val openLoopLog = File("example/me7/logs/me7/log_typical_20181230_101420.csv")
        val afrLog = File("example/me7/logs/ziet/zeitronix.csv") // recorded with openLoopLog
        val clLog = File("example/me7/logs/me7/log_typical_20190623_172212.csv")
        assertTrue(bin5120.isFile, "BIN not found: ${bin5120.path}")
        assertTrue(xdf5120.isFile, "XDF not found: ${xdf5120.path}")
        assertTrue(wotLog.isFile, "WOT log not found: ${wotLog.path}")
        assertTrue(openLoopLog.isFile, "Open-loop log not found: ${openLoopLog.path}")
        assertTrue(afrLog.isFile, "AFR log not found: ${afrLog.path}")
        assertTrue(clLog.isFile, "CL log not found: ${clLog.path}")

        val workBin = bin5120.copyTo(File(tmp, "551m_5120.bin"), overwrite = true)
        val workXdf = xdf5120.copyTo(File(tmp, "551m_5120.xdf"), overwrite = true)
        val draftBin = File(tmp, "551m_5120.draft.bin")
        val defs5120 = FileInputStream(workXdf).use { XdfParser.parseToList(it).second }
        val stockMaps = FileInputStream(workBin).use { BinParser.parseToList(it, defs5120) }.associateBy { it.first.tableName }

        MxTAgentEngine(File(tmp, "store_sweep")).use { engine ->
            assertTrue(engine.callTool("mxt_load_ecu", buildJsonObject {
                put("definition_path", workXdf.absolutePath)
                put("bin_path", workBin.absolutePath)
                put("platform", "ME7")
                put("hack_5120", true)
                put("create_draft", true)
                put("draft_path", draftBin.absolutePath)
            })["ok"]!!.jsonPrimitive.boolean)

            // plsol sanity
            val plsol = engine.callTool("mxt_calibrate_me7", buildJsonObject { put("calculator", "plsol"); put("max_load_pct", 280.0) })
            assertTrue(plsol["ok"]!!.jsonPrimitive.boolean)

            // krkte -> 1000cc injectors
            val krkteRes = engine.callTool("mxt_calibrate_me7", buildJsonObject {
                put("calculator", "krkte")
                put("injector_cc", 1000.0)
                put("apply_to_draft", true)
            })
            assertTrue(krkteRes["ok"]!!.jsonPrimitive.boolean && krkteRes["write_result"]!!.jsonObject["ok"]!!.jsonPrimitive.boolean)
            // Hand-derived KRKTE (Rule T3): ME7 2671 cc / 6 cyl -> cylDm3 = 0.4451666667 dm^3;
            // (1.2929 * 0.4451666667) / (100 * 1.6667e-5 * 14.7 * 1000.0 * 0.755) = 0.0311147 ms/%
            val handExpectedKrkte1000 = 0.0311147
            assertEquals(handExpectedKrkte1000, krkteRes["calculated_krkte"]!!.jsonPrimitive.double, 1e-5, "KRKTE 1000cc formula mismatch")

            // map_5120 -> Bosch 4-bar MAP sensor
            val mapRes = engine.callTool("mxt_calibrate_me7", buildJsonObject {
                put("calculator", "map_5120")
                put("v1", 0.4); put("p1_hpa", 200.0); put("v2", 4.65); put("p2_hpa", 4000.0)
                put("hack_5120", true)
                put("apply_to_draft", true)
            })
            assertTrue(mapRes["ok"]!!.jsonPrimitive.boolean && mapRes["write_result"]!!.jsonObject["ok"]!!.jsonPrimitive.boolean)

            // kfmiop -> 3200 mbar / 2900 mbar + target_max_rpm = 7200
            val iopRes = engine.callTool("mxt_calibrate_me7", buildJsonObject {
                put("calculator", "kfmiop")
                put("target_map_mbar", 3200.0)
                put("target_boost_mbar", 2900.0)
                put("target_max_rpm", 7200.0)
                put("apply_to_draft", true)
            })
            assertTrue(iopRes["ok"]!!.jsonPrimitive.boolean && iopRes["write_result"]!!.jsonObject["ok"]!!.jsonPrimitive.boolean, "kfmiop failed: $iopRes")

            // kfmirl -> inverse of pending KFMIOP
            val irlRes = engine.callTool("mxt_calibrate_me7", buildJsonObject {
                put("calculator", "kfmirl")
                put("apply_to_draft", true)
            })
            assertTrue(irlRes["ok"]!!.jsonPrimitive.boolean && irlRes["write_result"]!!.jsonObject["ok"]!!.jsonPrimitive.boolean, "kfmirl failed: $irlRes")

            // kfzwop -> sync X & Y from KFMIOP (also updates shared-axis KFZWOP2)
            val zwopRes = engine.callTool("mxt_calibrate_me7", buildJsonObject {
                put("calculator", "kfzwop")
                put("sync_x_from_kfmiop", true)
                put("sync_y_from_kfmiop", true)
                put("apply_to_draft", true)
            })
            assertTrue(zwopRes["ok"]!!.jsonPrimitive.boolean && zwopRes["write_result"]!!.jsonObject["ok"]!!.jsonPrimitive.boolean, "kfzwop failed: $zwopRes")

            // kfzw -> sync X & Y from KFMIOP on 16-bit load axis (also clamps shared-axis KFZW2!)
            val zwRes = engine.callTool("mxt_calibrate_me7", buildJsonObject {
                put("calculator", "kfzw")
                put("sync_x_from_kfmiop", true)
                put("sync_y_from_kfmiop", true)
                put("apply_to_draft", true)
            })
            assertTrue(zwRes["ok"]!!.jsonPrimitive.boolean && zwRes["write_result"]!!.jsonObject["ok"]!!.jsonPrimitive.boolean, "kfzw failed: $zwRes")

            // wdkugdn -> throttle model
            val wdkRes = engine.callTool("mxt_calibrate_me7", buildJsonObject {
                put("calculator", "wdkugdn")
                put("apply_to_draft", true)
            })
            assertTrue(wdkRes["ok"]!!.jsonPrimitive.boolean && wdkRes["write_result"]!!.jsonObject["ok"]!!.jsonPrimitive.boolean, "wdkugdn failed: $wdkRes")

            // Closed-loop log: mlhfm (closed) + fkkvs
            assertTrue(engine.callTool("mxt_logs", buildJsonObject { put("action", "load"); put("path", clLog.absolutePath) })["ok"]!!.jsonPrimitive.boolean)
            val mlhfmCl = engine.callTool("mxt_calibrate_me7", buildJsonObject {
                put("calculator", "mlhfm")
                put("mode", "closed")
                put("poly_degree", 6)
                put("apply_to_draft", true)
            })
            assertTrue(mlhfmCl["ok"]!!.jsonPrimitive.boolean && mlhfmCl["write_result"]!!.jsonObject["ok"]!!.jsonPrimitive.boolean, "mlhfm closed failed: $mlhfmCl")

            val fkkvsRes = engine.callTool("mxt_calibrate_me7", buildJsonObject {
                put("calculator", "fkkvs")
                put("apply_to_draft", true)
            })
            assertTrue(fkkvsRes["ok"]!!.jsonPrimitive.boolean && fkkvsRes["write_result"]!!.jsonObject["ok"]!!.jsonPrimitive.boolean, "fkkvs failed: $fkkvsRes")

            // Open-loop WOT + Zeitronix AFR log: mlhfm (open), kfvpdksd, ldrpid, mxt_optimize
            assertTrue(engine.callTool("mxt_logs", buildJsonObject {
                put("action", "load")
                putJsonArray("paths") { add(wotLog.absolutePath); add(openLoopLog.absolutePath) }
                put("afr_path", afrLog.absolutePath)
            })["ok"]!!.jsonPrimitive.boolean)

            val mlhfmOl = engine.callTool("mxt_calibrate_me7", buildJsonObject {
                put("calculator", "mlhfm")
                put("mode", "open")
                put("poly_degree", 6)
                put("apply_to_draft", true)
            })
            assertTrue(mlhfmOl["ok"]!!.jsonPrimitive.boolean && mlhfmOl["write_result"]!!.jsonObject["ok"]!!.jsonPrimitive.boolean, "mlhfm open failed: $mlhfmOl")

            val kfvRes = engine.callTool("mxt_calibrate_me7", buildJsonObject {
                put("calculator", "kfvpdksd")
                put("apply_to_draft", true)
            })
            assertTrue(kfvRes["ok"]!!.jsonPrimitive.boolean && kfvRes["write_result"]!!.jsonObject["ok"]!!.jsonPrimitive.boolean, "kfvpdksd failed: $kfvRes")

            val ldrRes = engine.callTool("mxt_calibrate_me7", buildJsonObject {
                put("calculator", "ldrpid")
                put("apply_to_draft", true)
            })
            assertTrue(ldrRes["ok"]!!.jsonPrimitive.boolean && ldrRes["write_result"]!!.jsonObject["ok"]!!.jsonPrimitive.boolean, "ldrpid failed: $ldrRes")
            assertTrue(
                ldrRes["diagnostics"]!!.jsonArray.sumOf { it.jsonObject["measured_duty_cells"]!!.jsonPrimitive.int } > 0,
                "Real 551M log ldrpid must report measured_duty_cells > 0: $ldrRes"
            )

            val optRes = engine.callTool("mxt_optimize", buildJsonObject {
                put("apply_to_draft", true)
            })
            assertTrue(optRes["ok"]!!.jsonPrimitive.boolean, "mxt_optimize failed: $optRes")

            // Disk readback physical invariants across ALL written tables + 68/68 ME7 checksums!
            val cs = Me7Checksum.verify(draftBin.readBytes())
            assertTrue(cs.allValid, "All 68 ME7 checksums must remain valid after full calculator sweep: ${cs.formatSummary()}")

            val diskMaps = FileInputStream(draftBin).use { BinParser.parseToList(it, defs5120) }.associateBy { it.first.tableName }
            assertEquals(handExpectedKrkte1000, diskMaps["KRKTE"]!!.second.zAxis[0][0], 1e-4, "KRKTE disk readback mismatch vs hand-derived 0.0311147")
            val iopDisk = diskMaps["KFMIOP"]!!.second
            val irlDisk = diskMaps["KFMIRL"]!!.second
            val zwDisk = diskMaps["KFZW"]!!.second
            val zw2Disk = diskMaps["KFZW2"]!!.second
            val mlhfmDisk = diskMaps["MLHFM"]!!.second
            val wdkDisk = diskMaps["WDKUGDN"]!!.second
            val fkkvsDisk = diskMaps["FKKVS"]!!.second
            val kfvDisk = diskMaps["KFVPDKSD"]!!.second
            val imxDisk = diskMaps["KFLDIMX"]!!.second

            assertTrue(iopDisk.xAxis.last() > 240.0 && iopDisk.xAxis.toList().zipWithNext().all { (a, b) -> b > a }, "KFMIOP X monotonic > 240%")
            assertEquals(7200.0, iopDisk.yAxis.last(), 40.0, "KFMIOP Y rescaled to ~7200 RPM")
            assertTrue(irlDisk.zAxis.last().last() > 220.0, "KFMIRL top requested load > 220%")
            assertEquals(iopDisk.xAxis.last(), zwDisk.xAxis.last(), 0.5, "16-bit KFZW X synced to KFMIOP top load")
            assertEquals(zwDisk.xAxis.toList(), zw2Disk.xAxis.toList(), "Shared-axis KFZW2 X matches KFZW X")
            val mlhfmCol = mlhfmDisk.zAxis.map { it[0] }
            assertTrue(mlhfmCol.zipWithNext().all { (a, b) -> b >= a - 0.2 }, "Polynomial-fitted MLHFM must stay monotonic on disk")
            assertTrue(stockMaps["DSLGRAD"]!!.second.zAxis[0][0] != diskMaps["DSLGRAD"]!!.second.zAxis[0][0], "DSLGRAD updated on disk")
            assertTrue(wdkDisk.zAxis.all { row -> row.all { it in 0.0..105.0 } }, "WDKUGDN throttle % on disk must lie in 0..105%")
            assertTrue(fkkvsDisk.zAxis.all { row -> row.all { it in 0.5..1.5 } }, "FKKVS fuel factor on disk must lie in 0.5..1.5")
            assertTrue(kfvDisk.xAxis.toList().zipWithNext().all { (a, b) -> b > a } && kfvDisk.zAxis.all { row -> row.all { it in 0.0..200.0 } }, "KFVPDKSD ratio axis monotonic and Z % in 0..200% on disk")
            assertTrue(imxDisk.zAxis.all { row -> row.all { it in 0.0..100.0 } }, "KFLDIMX duty % after ldrpid + mxt_optimize must lie in 0..100% on disk")
        }

        // 2. Multi-format write + BinParser readback sweep: WinOLS KP, WinOLS CSV, and A2L (all copied to @TempDir per Temp-copy rule)!
        val stockBinSrc = File("binaries/me7/8D0907551M-0002.bin")
        val kpFileSrc = File("example/me7/kp/8D0907551M-20190711.kp")
        val csvFileSrc = File("example/me7/kp/8D0907551M-20190711.csv")
        assertTrue(stockBinSrc.isFile, "Stock BIN not found: ${stockBinSrc.path}")
        assertTrue(kpFileSrc.isFile, "KP fixture not found: ${kpFileSrc.path}")
        assertTrue(csvFileSrc.isFile, "CSV fixture not found: ${csvFileSrc.path}")
        val stockBin = stockBinSrc.copyTo(File(tmp, "551m_stock_copy.bin"), overwrite = true)
        val kpFile = kpFileSrc.copyTo(File(tmp, "551m_copy.kp"), overwrite = true)
        val csvFile = csvFileSrc.copyTo(File(tmp, "551m_copy.csv"), overwrite = true)

        // 2a. WinOLS KP standalone load + KRKTE write + KpHintParser/BinParser disk readback + ME7 checksums
        // Hand-derived KRKTE for ME7 2671cc/6cyl, 750 cc/min: 0.5755559833 / (0.01849786995 * 750) = 0.0414863 ms/%
        val handExpectedKrkte750 = 0.0414863
        val kpDraft = File(tmp, "kp_test.draft.bin")
        MxTAgentEngine(File(tmp, "store_kp")).use { engine ->
            val loadKp = engine.callTool("mxt_load_ecu", buildJsonObject {
                put("definition_path", kpFile.absolutePath)
                put("bin_path", stockBin.absolutePath)
                put("platform", "ME7")
                put("create_draft", true)
                put("draft_path", kpDraft.absolutePath)
            })
            assertTrue(loadKp["ok"]!!.jsonPrimitive.boolean, "KP load failed: $loadKp")
            val w = engine.callTool("mxt_calibrate_me7", buildJsonObject {
                put("calculator", "krkte"); put("injector_cc", 750.0); put("apply_to_draft", true)
            })
            assertTrue(w["ok"]!!.jsonPrimitive.boolean && w["write_result"]!!.jsonObject["ok"]!!.jsonPrimitive.boolean, "KP krkte write failed: $w")
            assertEquals(handExpectedKrkte750, w["calculated_krkte"]!!.jsonPrimitive.double, 1e-5)
            val kpDefs = KpDefinitionAdapter.toTableDefinitions(KpHintParser.parseFileDefinitions(kpFile))
            val kpReadback = FileInputStream(kpDraft).use { BinParser.parseToList(it, kpDefs) }.first { it.first.tableName == "KRKTE" }.second
            assertEquals(handExpectedKrkte750, kpReadback.zAxis[0][0], 2e-4, "KP disk readback KRKTE mismatch vs hand-derived 0.0414863")
            assertTrue(Me7Checksum.verify(kpDraft.readBytes()).allValid, "KP write must keep 68/68 ME7 checksums valid")
        }

        // 2b. WinOLS CSV standalone load + KRKTE write + WinOlsCsvParser/BinParser disk readback + ME7 checksums
        // Hand-derived KRKTE for ME7 2671cc/6cyl, 850 cc/min: 0.5755559833 / (0.01849786995 * 850) = 0.0366055 ms/%
        val handExpectedKrkte850 = 0.0366055
        val csvDraft = File(tmp, "csv_test.draft.bin")
        MxTAgentEngine(File(tmp, "store_csv")).use { engine ->
            val loadCsv = engine.callTool("mxt_load_ecu", buildJsonObject {
                put("definition_path", csvFile.absolutePath)
                put("bin_path", stockBin.absolutePath)
                put("platform", "ME7")
                put("create_draft", true)
                put("draft_path", csvDraft.absolutePath)
            })
            assertTrue(loadCsv["ok"]!!.jsonPrimitive.boolean, "CSV load failed: $loadCsv")
            val w = engine.callTool("mxt_calibrate_me7", buildJsonObject {
                put("calculator", "krkte"); put("injector_cc", 850.0); put("apply_to_draft", true)
            })
            assertTrue(w["ok"]!!.jsonPrimitive.boolean && w["write_result"]!!.jsonObject["ok"]!!.jsonPrimitive.boolean, "CSV krkte write failed: $w")
            assertEquals(handExpectedKrkte850, w["calculated_krkte"]!!.jsonPrimitive.double, 1e-5)
            val csvDefs = WinOlsCsvDefinitionAdapter.toTableDefinitions(WinOlsCsvParser.parseFile(csvFile))
            val csvReadback = FileInputStream(csvDraft).use { BinParser.parseToList(it, csvDefs) }.first { it.first.tableName == "KRKTE" }.second
            assertEquals(handExpectedKrkte850, csvReadback.zAxis[0][0], 2e-4, "CSV disk readback KRKTE mismatch vs hand-derived 0.0366055")
            assertTrue(Me7Checksum.verify(csvDraft.readBytes()).allValid, "CSV write must keep 68/68 ME7 checksums valid")
        }

        // 2c. A2L standalone load + KRKTE write + A2lParser/BinParser disk readback
        // Hand-derived KRKTE for MED9 1984cc/4cyl (cylDm3=0.496), 550 cc/min: (1.2929*0.496)/(0.01849786995*550) = 0.0630321 ms/%
        val handExpectedMed9Krkte550 = 0.0630321
        val a2lBin = File(tmp, "a2l_base.bin").apply {
            val b = ByteArray(256)
            ByteBuffer.wrap(b).order(ByteOrder.BIG_ENDIAN).putShort(0x40, 1000.toShort())
            writeBytes(b)
        }
        val a2lDraft = File(tmp, "a2l_base.draft.bin")
        val a2lFile = File(tmp, "mini.a2l").apply {
            writeText(
                """
                ASAP2_VERSION 1 60
                /begin PROJECT A2lSweep ""
                  /begin MODULE ECU ""
                    /begin RECORD_LAYOUT ScalarU16
                      FNC_VALUES 1 UWORD COLUMN_DIR DIRECT
                    /end RECORD_LAYOUT
                    /begin COMPU_METHOD CM_KRKTE "" RAT_FUNC "%6.5" "ms/%"
                      COEFFS 0 10000 0 0 0 1
                    /end COMPU_METHOD
                    /begin CHARACTERISTIC KRKTE "Injector scaling" VALUE 0x40 ScalarU16 0 CM_KRKTE 0 6.5
                    /end CHARACTERISTIC
                  /end MODULE
                /end PROJECT
                """.trimIndent()
            )
        }
        MxTAgentEngine(File(tmp, "store_a2l")).use { engine ->
            assertTrue(engine.callTool("mxt_load_ecu", buildJsonObject {
                put("definition_path", a2lFile.absolutePath)
                put("bin_path", a2lBin.absolutePath)
                put("platform", "MED9")
                put("create_draft", true)
                put("draft_path", a2lDraft.absolutePath)
            })["ok"]!!.jsonPrimitive.boolean)
            val w = engine.callTool("mxt_calibrate_me7", buildJsonObject {
                put("calculator", "krkte"); put("injector_cc", 550.0); put("apply_to_draft", true)
            })
            assertTrue(w["ok"]!!.jsonPrimitive.boolean && w["write_result"]!!.jsonObject["ok"]!!.jsonPrimitive.boolean, "A2L krkte write failed: $w")
            assertEquals(handExpectedMed9Krkte550, w["calculated_krkte"]!!.jsonPrimitive.double, 1e-5)
            val a2lDefs = A2lParser.parse(a2lFile).toTableDefinitions()
            val a2lReadback = FileInputStream(a2lDraft).use { BinParser.parseToList(it, a2lDefs) }.single().second
            assertEquals(handExpectedMed9Krkte550, a2lReadback.zAxis[0][0], 2e-4, "A2L disk readback KRKTE mismatch vs hand-derived 0.0630321")
        }

        // 3. Self-contained MED17 dual_injection (reverse_pfi_split) disk-readback physical invariant + Med17LogParser TimeStamp alias + Me7MapCatalog shadow exclusion!
        val pfiBuf = ByteBuffer.allocate(512).order(ByteOrder.LITTLE_ENDIAN)
        listOf(500, 1000, 1500, 2000).forEachIndexed { i, v -> pfiBuf.putShort(0x40 + i * 2, v.toShort()) } // X load: 50, 100, 150, 200%
        listOf(2000, 4000, 6000).forEachIndexed { i, v -> pfiBuf.putShort(0x60 + i * 2, v.toShort()) }      // Y RPM: 2000, 4000, 6000
        for (r in 0 until 3) for (c in 0 until 4) pfiBuf.put(0x80 + r * 4 + c, 10.toByte())                 // PFI share = 10%
        pfiBuf.putShort(0x100, 320.toShort()) // KRKATE GDI = 0.032
        pfiBuf.putShort(0x102, 480.toShort()) // KRKATEPFI = 0.048
        val pfiBin = File(tmp, "pfi_sweep.bin").apply { writeBytes(pfiBuf.array()) }
        val pfiDraft = File(tmp, "pfi_sweep.draft.bin")
        val pfiXdf = File(tmp, "pfi_sweep.xdf").apply {
            writeText(
                """
                <XDFFORMAT version="1.60">
                  <XDFHEADER>
                    <deftitle>PfiSweep</deftitle>
                    <DEFAULTS datasizeinbits="8" sigdigits="2" outputtype="1" signed="0" lsbfirst="1" float="0" />
                  </XDFHEADER>
                  <XDFTABLE uniqueid="0x1" flags="0x0">
                    <title>PFI share normal op HOM warm</title>
                    <XDFAXIS id="x"><EMBEDDEDDATA mmedaddress="0x40" mmedelementsizebits="16" mmedcolcount="4"/><indexcount>4</indexcount><units>%</units><MATH equation="0.1 * X"><VAR id="X"/></MATH></XDFAXIS>
                    <XDFAXIS id="y"><EMBEDDEDDATA mmedaddress="0x60" mmedelementsizebits="16" mmedcolcount="3"/><indexcount>3</indexcount><units>RPM</units><MATH equation="1.0 * X"><VAR id="X"/></MATH></XDFAXIS>
                    <XDFAXIS id="z"><EMBEDDEDDATA mmedaddress="0x80" mmedelementsizebits="8" mmedrowcount="3" mmedcolcount="4"/><units>%</units><MATH equation="1.0 * X"><VAR id="X"/></MATH></XDFAXIS>
                  </XDFTABLE>
                  <XDFTABLE uniqueid="0x2" flags="0x0">
                    <title>KRKATE</title>
                    <XDFAXIS id="x"><indexcount>1</indexcount></XDFAXIS><XDFAXIS id="y"><indexcount>1</indexcount></XDFAXIS>
                    <XDFAXIS id="z"><EMBEDDEDDATA mmedaddress="0x100" mmedelementsizebits="16" mmedrowcount="1" mmedcolcount="1"/><MATH equation="0.0001 * X"><VAR id="X"/></MATH></XDFAXIS>
                  </XDFTABLE>
                  <XDFTABLE uniqueid="0x3" flags="0x0">
                    <title>KRKATEPFI</title>
                    <XDFAXIS id="x"><indexcount>1</indexcount></XDFAXIS><XDFAXIS id="y"><indexcount>1</indexcount></XDFAXIS>
                    <XDFAXIS id="z"><EMBEDDEDDATA mmedaddress="0x102" mmedelementsizebits="16" mmedrowcount="1" mmedcolcount="1"/><MATH equation="0.0001 * X"><VAR id="X"/></MATH></XDFAXIS>
                  </XDFTABLE>
                </XDFFORMAT>
                """.trimIndent()
            )
        }
        MxTAgentEngine(File(tmp, "store_pfi")).use { engine ->
            assertTrue(engine.callTool("mxt_load_ecu", buildJsonObject {
                put("definition_path", pfiXdf.absolutePath)
                put("bin_path", pfiBin.absolutePath)
                put("platform", "MED17")
                put("create_draft", true)
                put("draft_path", pfiDraft.absolutePath)
            })["ok"]!!.jsonPrimitive.boolean)
            val pfiWrite = engine.callTool("mxt_calibrate_med17", buildJsonObject {
                put("calculator", "dual_injection")
                put("sub_action", "reverse_pfi_split")
                put("target_di_ms", 4.0)
                put("apply_to_draft", true)
            })
            assertTrue(pfiWrite["ok"]!!.jsonPrimitive.boolean && pfiWrite["write_result"]!!.jsonObject["ok"]!!.jsonPrimitive.boolean, "dual_injection failed: $pfiWrite")
        }
        val pfiDefs = FileInputStream(pfiXdf).use { XdfParser.parseToList(it).second }
        val pfiReadback = FileInputStream(pfiDraft).use { BinParser.parseToList(it, pfiDefs) }.first { it.first.tableName.contains("PFI share") }.second
        assertTrue(pfiReadback.zAxis.all { row -> row.all { it in 0.0..100.0 } } && pfiReadback.zAxis.last().last() > 10.0, "PFI split on disk must increase >10% at high load/RPM within 0..100%")

        // Med17LogParser TimeStamp alias check (include all required OPTIMIZER headers, using TimeStamp instead of TIME)
        val tsLog = File(tmp, "timestamp_alias.csv").apply {
            writeText(
                "TimeStamp,nmot_w,wdkba,pu_w,psrg_w,pvds_w,rl_w,tvldste_w,rlsol_w\n" +
                    "0.00,2500,99.0,1000.0,1800.0,1820.0,145.0,65.0,150.0\n" +
                    "0.10,2600,99.0,1000.0,1850.0,1870.0,150.0,68.0,155.0\n"
            )
        }
        val parsedTs = data.parser.med17log.Med17LogParser().parseLogFile(data.parser.med17log.Med17LogParser.LogType.OPTIMIZER, tsLog)
        assertEquals(2, parsedTs[data.contract.Med17LogFileContract.Header.TIME_STAMP_COLUMN_HEADER]?.size, "Med17LogParser must recognize TimeStamp column header")

        // Me7MapCatalog.resolveCanonicalMap shadow-exclusion check across all 7 added symbols
        val dummy2d = domain.math.map.Map3d(arrayOf(10.0, 20.0), arrayOf(1000.0, 2000.0), arrayOf(arrayOf(1.0, 2.0), arrayOf(3.0, 4.0)))
        val me7Catalog = ecu.registry.EcuModules.forPlatform(data.model.EcuPlatform.ME7).mapCatalog
        for (sym in listOf("KFMIOP", "KFMIRL", "KFZWOP", "KFVPDKSD", "WDKUGDN", "KFPBRK", "KFPBRKNW")) {
            val shadowDef = data.parser.xdf.TableDefinition("$sym - ADV Chassis 3", "", null, null, defs5120.first().zAxis.copy(rowCount = 2, columnCount = 2))
            val primaryDef = data.parser.xdf.TableDefinition("$sym (Primary)", "", null, null, defs5120.first().zAxis.copy(rowCount = 2, columnCount = 2))
            val resolved = assertNotNull(me7Catalog.resolveCanonicalMap(sym, listOf(shadowDef to dummy2d, primaryDef to dummy2d), false), "Me7MapCatalog must resolve $sym")
            assertEquals(primaryDef.tableName, resolved.first.tableName, "Me7MapCatalog must skip '- ADV Chassis 3' shadow for $sym")
        }
    }
}

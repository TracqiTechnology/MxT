package agent

import data.adapter.FileBinWriteGateway
import data.model.EcuPlatform
import data.parser.bin.BinParser
import data.parser.xdf.AxisDefinition
import data.parser.xdf.TableDefinition
import data.parser.xdf.XdfParser
import data.project.CarContext
import data.project.CarDefinitions
import data.project.ProjectStore
import data.project.draft.Draft
import data.project.draft.WriteTarget
import di.CarScopeOwner
import di.FakeBinWriteGateway
import di.FakeCalibrationRepository
import di.FakeLogSessionRepository
import di.FakeSharedAxisWorkspace
import di.MxTKoin
import di.TestDispatcherProvider
import di.fakeMxTModule
import domain.math.AxisRescaler
import domain.math.RescaleAxis
import domain.math.map.Map3d
import domain.model.kfzw.Kfzw
import domain.port.BinWriteGateway
import domain.port.BinWriteOutcome
import domain.port.CalibrationMapSlot
import domain.port.CalibrationState
import org.koin.dsl.module
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.double
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.koin.core.parameter.parametersOf
import ui.screens.kfzw.KfzwViewModel
import java.io.File
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.time.Instant
import kotlin.math.abs
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Reproduce-first TDD suite for Pass 1 parity bugs:
 * 1. [data.writer.SharedAxisBatch] unchanged-axis filtering + [Kfzw] sibling classifier safety
 *    (allows X-only `KFZW_0_A` rescale on legacy `example/med9/1K090711S.xdf`, clamps `KFZW_1_A..2_A`
 *    & `KFZW2_0_A..2_A`, and leaves `ZWMN` / non-ignition degree tables untouched).
 * 2. [Kfzw.generateKfzw] preserves existing rows `< -13.5°` (`-18.0°`) while keeping `-13.5°` floor
 *    for rows `>= -13.5°`.
 * 3. Desktop UI [KfzwViewModel] mismatched-length `KFMIOP` sync (`applySyncYAxisToSingle`,
 *    `applySyncXAxisToSwitch`, `applySyncYAxisToSwitch`) and `KfzwUiMapper.computeRescaledOutput` guards,
 *    plus headless shared-axis sibling boost chord clamping on ME7, MED9, and DS1 MED17 `cam`/`valve` titles.
 * 4. Pre-quantization axis snapping in `calcKfmiop` (`target_max_rpm`), `calcKfzwop`, and `me7Kfvpdksd`.
 * 5. [AgentProjectService] ADR 0003 multi-source definition merging (`XDF > CSV > KP > A2L`).
 */
class Pass1ParityAndMed9XdfTddTest {

    private fun axisDef(
        id: String,
        addr: Int,
        count: Int,
        bits: Int,
        eq: String,
        unit: String,
        signed: Boolean = false,
        rows: Int = 1,
        cols: Int = count,
    ) = AxisDefinition(
        id = id,
        type = if (signed) 1 else 0,
        address = addr,
        indexCount = count,
        sizeBits = bits,
        rowCount = rows,
        columnCount = cols,
        unit = unit,
        equation = eq,
        varId = "X",
        axisValues = emptyList(),
        lsbFirst = false,
    )

    private fun evalPiecewiseFlatTop(xs: Array<Double>, zs: Array<Double>, xq: Double): Double {
        if (xq <= xs.first()) return zs.first()
        if (xq >= xs.last()) return zs.last()
        for (i in 0 until xs.size - 1) {
            if (xq <= xs[i + 1]) {
                val span = xs[i + 1] - xs[i]
                if (span <= 0.0) return zs[i]
                val t = (xq - xs[i]) / span
                return zs[i] + t * (zs[i + 1] - zs[i])
            }
        }
        return zs.last()
    }

    @Test
    fun `Kfzw generateKfzw preserves rows below minus 13_5 deg while keeping minus 13_5 floor on normal rows`() {
        val oldX = arrayOf(50.0, 100.0, 150.0)
        // Row 0 already sits at -18.0 deg (stock KFZW2 / MED17 deep retard); Row 1 is normal positive->negative slope
        val oldZ = arrayOf(
            arrayOf(-12.0, -18.0, -18.0),
            arrayOf(15.0, 0.0, -12.0),
        )
        val newX = arrayOf(50.0, 150.0, 250.0)

        val generated = Kfzw.generateKfzw(oldX, oldZ, newX)

        // Row 0 must preserve -18.0 deg at 150% and 250%, NOT lift upward by +4.5 deg to -13.5!
        assertEquals(-18.0, generated[0][1], 1e-6, "Existing -18.0 deg cell at 150% must not be raised to -13.5 deg")
        assertEquals(-18.0, generated[0][2], 1e-6, "Extrapolated cell from -18.0 deg row must not be raised to -13.5 deg")
        // Row 1 (whose stock min is -12.0 >= -13.5) still floors at -13.5 deg at 250%
        assertEquals(-13.5, generated[1][2], 1e-6, "Row with min >= -13.5 deg must still floor at -13.5 deg")
    }

    @Test
    fun `SharedAxisBatch allows X-only KFZW rescale when untouched Y overlaps another geometry, clamps KFZW siblings, and leaves ZWMN un-clamped`(
        @TempDir tmp: File
    ) {
        val canonicalMed9Xdf = File("binaries/med9/1K0907115S.xdf")
        val med9Bin = File("binaries/med9/1K0907115S_STOCK.bin")
        assertTrue(canonicalMed9Xdf.isFile, "XDF not found: ${canonicalMed9Xdf.path}")
        assertTrue(med9Bin.isFile, "BIN not found: ${med9Bin.path}")

        // Derive an XDF from canonical 1K0907115S.xdf that adds a legacy 18-entry Y-axis view at 0x1CA924
        // (partially overlapping KFZW_0_A's 16-entry Y-axis at 0x1CA924), proving SharedAxisBatch ignores
        // geometry mismatches on UNCHANGED axes when rescaling ONLY X-axis (0x1CA982), while clamping
        // KFZW_1_A..2_A / KFZW2_0_A..2_A and leaving ZWMN un-clamped!
        val testXdfText = canonicalMed9Xdf.readText().replace(
            "</XDFFORMAT>",
            """
              <XDFTABLE uniqueid="0x9999" flags="0x30">
                <title>Legacy Overlapping Untouched RPM Table</title>
                <XDFAXIS id="x" uniqueid="0x0">
                  <EMBEDDEDDATA mmedaddress="0x1CA924" mmedelementsizebits="16" mmedcolcount="18" />
                  <indexcount>18</indexcount>
                  <MATH equation="X*0.25"><VAR id="X" /></MATH>
                </XDFAXIS>
                <XDFAXIS id="y" uniqueid="0x0"><indexcount>1</indexcount></XDFAXIS>
                <XDFAXIS id="z">
                  <EMBEDDEDDATA mmedaddress="0x1DA000" mmedelementsizebits="8" mmedrowcount="1" mmedcolcount="18" />
                  <MATH equation="X"><VAR id="X" /></MATH>
                </XDFAXIS>
              </XDFTABLE>
            </XDFFORMAT>
            """.trimIndent()
        )
        val testXdf = File(tmp, "med9_untouched_y_overlap.xdf").apply { writeText(testXdfText) }
        val workBin = med9Bin.copyTo(File(tmp, "med9_canonical.bin"), overwrite = true)
        val draftBin = File(tmp, "med9_canonical.draft.bin")

        val defs = FileInputStream(testXdf).use { XdfParser.parseToList(it).second }
        val beforeMaps = FileInputStream(workBin).use { BinParser.parseToList(it, defs) }.associateBy { it.first.tableName }
        val kfzw1Before = assertNotNull(beforeMaps["Ignition Timing KFZW_1_A"])
        val zwmnBefore = assertNotNull(beforeMaps["Minimum Ignition Angle (ZWMN)"])

        // Save original Y-axis bytes at 0x1CA924 (16 uint16 = 32 bytes) to prove untouched Y-axis is never rewritten
        val origBytes = workBin.readBytes()
        val origYAxisBytes = origBytes.copyOfRange(0x1CA924, 0x1CA924 + 32)

        MxTAgentEngine(File(tmp, "store")).use { engine ->
            val loadRes = engine.callTool("mxt_load_ecu", buildJsonObject {
                put("definition_path", testXdf.absolutePath)
                put("bin_path", workBin.absolutePath)
                put("platform", "MED9")
                put("create_draft", true)
                put("draft_path", draftBin.absolutePath)
            })
            assertTrue(loadRes["ok"]!!.jsonPrimitive.boolean, "loadEcu failed: $loadRes")

            // Rescale ONLY KFZW_0_A X-axis (load -> 220%) — Y-axis at 0x1CA924 is UNCHANGED!
            val zwRes = engine.callTool("mxt_calibrate_me7", buildJsonObject {
                put("calculator", "kfzw")
                put("map_name", "Ignition Timing KFZW_0_A")
                put("target_max_load", 220.0)
                put("apply_to_draft", true)
            })
            assertTrue(zwRes["ok"]!!.jsonPrimitive.boolean, "X-only KFZW rescale failed: $zwRes")
            val writeRes = assertNotNull(zwRes["write_result"]?.jsonObject, "Expected write_result: $zwRes")
            assertTrue(writeRes["ok"]!!.jsonPrimitive.boolean, "Expected write_result ok: $writeRes")
        }

        val afterBytes = draftBin.readBytes()
        assertTrue(
            origYAxisBytes.contentEquals(afterBytes.copyOfRange(0x1CA924, 0x1CA924 + 32)),
            "Unchanged Y-axis storage at 0x1CA924 must remain byte-for-byte untouched"
        )

        val afterMaps = FileInputStream(draftBin).use { BinParser.parseToList(it, defs) }.associateBy { it.first.tableName }
        val kfzw0After = assertNotNull(afterMaps["Ignition Timing KFZW_0_A"]).second
        val kfzw1After = assertNotNull(afterMaps["Ignition Timing KFZW_1_A"]).second
        val zwmnAfter = assertNotNull(afterMaps["Minimum Ignition Angle (ZWMN)"]).second

        assertEquals(220.0, kfzw0After.xAxis.last(), 0.1, "KFZW_0_A X-axis must rescale to ~220%")
        assertEquals(220.0, kfzw1After.xAxis.last(), 0.1, "Shared-axis KFZW_1_A X-axis must read ~220%")
        assertEquals(220.0, zwmnAfter.yAxis.last(), 0.1, "Shared-axis ZWMN Y-axis (0x1CA982) must read ~220%")

        // Every boost point >= 80% on KFZW_1_A must NOT exceed stock KFZW_1_A piecewise curve (clamped by siblingClamper)
        for (r in kfzw1After.yAxis.indices) {
            for (probeLoad in listOf(90.0, 115.0, 140.0, 165.0, 195.0, 220.0)) {
                val baseAdv = evalPiecewiseFlatTop(kfzw1Before.second.xAxis, kfzw1Before.second.zAxis[r], probeLoad)
                val newAdv = evalPiecewiseFlatTop(kfzw1After.xAxis, kfzw1After.zAxis[r], probeLoad)
                assertTrue(
                    newAdv <= baseAdv + 1e-4,
                    "KFZW_1_A row $r at load=$probeLoad advanced over stock ($newAdv > $baseAdv)"
                )
            }
        }

        // ZWMN is minimum ignition angle (-25..0 deg), NOT primary ignition advance; verify top-load column holds
        // stock top-load row value via pure SharedAxisBatch flat hold without Kfzw -13.5 deg floor distortion!
        val lastLoadRowIdx = zwmnAfter.yAxis.lastIndex
        for (c in zwmnAfter.xAxis.indices) {
            assertEquals(
                zwmnBefore.second.zAxis[lastLoadRowIdx][c],
                zwmnAfter.zAxis[lastLoadRowIdx][c],
                1e-4,
                "ZWMN top-load row col $c must hold stock min ignition angle without Kfzw clamping distortion"
            )
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `KfzwViewModel rescales mismatched KFMIOP sync axes across single and switch modes while Kfzw siblingPostProcessor clamps boost chords and preserves non-ignition degree siblings`(
        @TempDir tmp: File
    ) {
        val dispatcher = UnconfinedTestDispatcher()
        // Real binary buffer with 1.5*X 8-bit load axis @ 0x100 (4 cols), 40*X 8-bit RPM axis @ 0x110 (3 rows),
        // signed 0.75*X 8-bit KFZW @ 0x120 (3x4), signed 0.75*X 8-bit KFZW2 @ 0x140 (3x4 sharing X@0x100 & Y@0x110),
        // and non-ignition cam table KFNWSE @ 0x160 (3x4 sharing X@0x100 & Y@0x110, unit "grad KW").
        val binBytes = ByteArray(512)
        val rawX = byteArrayOf(40, 70, 80, 120) // [60.0, 105.0, 120.0, 180.0]
        System.arraycopy(rawX, 0, binBytes, 0x100, 4)
        val rawY = byteArrayOf(50, 100, 150.toByte()) // [2000.0, 4000.0, 6000.0]
        System.arraycopy(rawY, 0, binBytes, 0x110, 3)

        for (r in 0 until 3) {
            val rowBytes = byteArrayOf((32 + r).toByte(), (24 + r).toByte(), (20 + r).toByte(), (12 + r).toByte())
            System.arraycopy(rowBytes, 0, binBytes, 0x120 + r * 4, 4)
        }
        // KFZW2 @ 0x140: concave-up drop at col 2 (120% load): [21.0, 18.0, 7.5, 7.5] -> raw [28, 24, 10, 10]
        for (r in 0 until 3) {
            val rowBytes = byteArrayOf(28, 24, 10, 10)
            System.arraycopy(rowBytes, 0, binBytes, 0x140 + r * 4, 4)
        }
        // Non-ignition degree sibling KFNWSE (Intake Cam Phasing, unit "grad KW") @ 0x160: [0.0, 18.0, 6.0, 6.0]
        for (r in 0 until 3) {
            val rowBytes = byteArrayOf(0, 24, 8, 8)
            System.arraycopy(rowBytes, 0, binBytes, 0x160 + r * 4, 4)
        }

        val xAx = axisDef("x", 0x100, 4, 8, "1.5 * X", "%")
        val yAx = axisDef("y", 0x110, 3, 8, "40.0 * X", "RPM")
        val kfzwDef = TableDefinition("KFZW", "Ignition Timing", xAx, yAx, axisDef("z", 0x120, 12, 8, "0.75 * X", "grad KW", signed = true, rows = 3, cols = 4))
        val kfzw2Def = TableDefinition("KFZW2", "Ignition Timing Variant 2", xAx, yAx, axisDef("z", 0x140, 12, 8, "0.75 * X", "grad KW", signed = true, rows = 3, cols = 4))
        val camDef = TableDefinition("KFNWSE", "Intake Cam Target Angle", xAx, yAx, axisDef("z", 0x160, 12, 8, "0.75 * X", "grad KW", signed = true, rows = 3, cols = 4))

        // 5-row x 5-col KFMIOP (mismatched dimensions vs 3x4 KFZW!)
        val iopDef = TableDefinition(
            "KFMIOP", "Optimal Engine Torque",
            axisDef("x", 0x200, 5, 16, "0.0234375 * X", "%"),
            axisDef("y", 0x220, 5, 16, "0.25 * X", "RPM"),
            axisDef("z", 0x240, 25, 16, "0.0015258789 * X", "%", rows = 5, cols = 5)
        )
        val iopMap = Map3d(
            arrayOf(40.0, 90.0, 140.0, 190.0, 245.1),
            arrayOf(1500.0, 3000.0, 4500.0, 5800.0, 7015.0),
            Array(5) { Array(5) { 50.0 } }
        )

        val draftFile = File(tmp, "ui_kfzw_draft.bin").apply { writeBytes(binBytes) }
        val agentDraftFile = File(tmp, "agent_kfzw_draft.bin").apply { writeBytes(binBytes) }
        val allDefs = listOf(kfzwDef, kfzw2Def, camDef)
        val parsedInitial = FileInputStream(draftFile).use { BinParser.parseToList(it, allDefs) }
        val tablesWithIop = parsedInitial + (iopDef to iopMap)
        val defsWithIop = allDefs + iopDef

        val kfzwInitial = parsedInitial.first { it.first == kfzwDef }.second
        val kfzw2Initial = parsedInitial.first { it.first == kfzw2Def }.second
        val camInitial = parsedInitial.first { it.first == camDef }.second

        val cal = FakeCalibrationRepository(
            CalibrationState(
                tables = tablesWithIop,
                tableDefinitions = defsWithIop,
                binFile = draftFile,
                mapSource = draftFile
            )
        ).apply {
            assignSlot(CalibrationMapSlot.KFZW, kfzwDef to kfzwInitial)
            assignSlot(CalibrationMapSlot.KFMIOP, iopDef to iopMap)
            replaceAllKfzwSwitchMaps(listOf(kfzwDef))
        }
        val draft = Draft(carId = "c1", number = 1, parent = 0, binFile = draftFile, createdAt = Instant.EPOCH)
        val realGateway = FileBinWriteGateway(
            writeTargetFlow = MutableStateFlow(WriteTarget.ToDraft(draft)),
            knownDefinitionsProvider = { defsWithIop }
        )
        val koinApp = MxTKoin.createApplication(
            listOf(
                fakeMxTModule(
                    dispatchers = TestDispatcherProvider(dispatcher),
                    calibration = cal,
                    binWriter = FakeBinWriteGateway(WriteTarget.ToDraft(draft)),
                    sharedAxes = FakeSharedAxisWorkspace(),
                    logsFactory = { FakeLogSessionRepository() }
                ),
                module {
                    single<BinWriteGateway> { realGateway }
                    scope<CarScopeOwner> {
                        scoped<BinWriteGateway> { realGateway }
                    }
                }
            )
        )
        try {
            val ctx = CarContext.forPlatform(EcuPlatform.ME7)
            val (scope, _) = MxTKoin.openCarScope(koinApp.koin, ctx, "kfzw-pass1")
            val ttVm = scope.get<ui.screens.torquetiming.TorqueTimingViewModel> { parametersOf(ctx) }
            val vm = assertNotNull(ttVm.kfzw)

            // 1. Mismatched-length sync X (5 cols -> 4 cols) and sync Y (5 rows -> 3 rows) on Single mode
            vm.applySyncXAxisToSingle(iopMap.xAxis)
            vm.applySyncYAxisToSingle(iopMap.yAxis)

            val outSingle = assertNotNull(vm.uiState.value.outputKfzw, "Syncing 5-row KFMIOP Y-axis onto 3-row KFZW must rescale, not blank outputKfzw")
            assertEquals(4, outSingle.xAxis.size)
            assertEquals(3, outSingle.yAxis.size)
            assertEquals(245.1, outSingle.xAxis.last(), 1e-6, "KfzwViewModel displays RescaleAxis float target (245.1) before BinWriter truncation")
            assertEquals(7015.0, outSingle.yAxis.last(), 1e-6, "KfzwViewModel displays RescaleAxis RPM target (7015.0) before BinWriter truncation")

            // 2. Switch mode sync X & Y rescale mismatched lengths cleanly too
            vm.applySyncXAxisToSwitch(iopMap.xAxis)
            vm.applySyncYAxisToSwitch(iopMap.yAxis)
            val outSwitch = assertNotNull(vm.uiState.value.activeSwitchOutput, "Switch mode mismatched X/Y sync must produce output")
            assertEquals(245.1, outSwitch.xAxis.last(), 1e-6)
            assertEquals(7015.0, outSwitch.yAxis.last(), 1e-6)

            // 3. Commit Single write through real FileBinWriteGateway -> BinWriter and verify quantized disk readback
            ttVm.requestWrite()
            val outcome = ttVm.confirmWrite()
            assertEquals(BinWriteOutcome.Success, outcome, "TorqueTimingViewModel KFZW write failed: $outcome")

            val uiAfterDisk = FileInputStream(draftFile).use { BinParser.parseToList(it, allDefs) }.associateBy { it.first.tableName }
            val uiKfzwDisk = assertNotNull(uiAfterDisk["KFZW"]).second
            assertEquals(244.5, uiKfzwDisk.xAxis.last(), 1e-6, "BinWriter stores 245.1 as truncated 244.5 (163 * 1.5)")
            assertEquals(7000.0, uiKfzwDisk.yAxis.last(), 1e-6, "BinWriter stores 7015.0 as truncated 7000.0 (175 * 40)")
            scope.close()
        } finally {
            koinApp.close()
        }

        // 4. Headless mxt_calibrate_me7 kfzw (using Kfzw.siblingPostProcessor) clamps KFZW2 boost chords while leaving non-ignition KFNWSE untouched!
        val sibXdf = File(tmp, "sib_cam_test.xdf").apply {
            writeText(
                """
                <XDFFORMAT version="1.60">
                  <XDFHEADER>
                    <deftitle>SibCamTest</deftitle>
                    <DEFAULTS datasizeinbits="8" sigdigits="2" outputtype="1" signed="0" lsbfirst="0" float="0" />
                  </XDFHEADER>
                  <XDFTABLE uniqueid="0x1" flags="0x0">
                    <title>KFZW</title>
                    <XDFAXIS id="x"><EMBEDDEDDATA mmedaddress="0x100" mmedelementsizebits="8" mmedcolcount="4"/><indexcount>4</indexcount><units>%</units><MATH equation="1.5 * X"><VAR id="X"/></MATH></XDFAXIS>
                    <XDFAXIS id="y"><EMBEDDEDDATA mmedaddress="0x110" mmedelementsizebits="8" mmedcolcount="3"/><indexcount>3</indexcount><units>RPM</units><MATH equation="40.0 * X"><VAR id="X"/></MATH></XDFAXIS>
                    <XDFAXIS id="z"><EMBEDDEDDATA mmedtypeflags="0x01" mmedaddress="0x120" mmedelementsizebits="8" mmedrowcount="3" mmedcolcount="4"/><units>grad KW</units><MATH equation="0.75 * X"><VAR id="X"/></MATH></XDFAXIS>
                  </XDFTABLE>
                  <XDFTABLE uniqueid="0x2" flags="0x0">
                    <title>KFZW2</title>
                    <XDFAXIS id="x"><EMBEDDEDDATA mmedaddress="0x100" mmedelementsizebits="8" mmedcolcount="4"/><indexcount>4</indexcount><units>%</units><MATH equation="1.5 * X"><VAR id="X"/></MATH></XDFAXIS>
                    <XDFAXIS id="y"><EMBEDDEDDATA mmedaddress="0x110" mmedelementsizebits="8" mmedcolcount="3"/><indexcount>3</indexcount><units>RPM</units><MATH equation="40.0 * X"><VAR id="X"/></MATH></XDFAXIS>
                    <XDFAXIS id="z"><EMBEDDEDDATA mmedtypeflags="0x01" mmedaddress="0x140" mmedelementsizebits="8" mmedrowcount="3" mmedcolcount="4"/><units>grad KW</units><MATH equation="0.75 * X"><VAR id="X"/></MATH></XDFAXIS>
                  </XDFTABLE>
                  <XDFTABLE uniqueid="0x3" flags="0x0">
                    <title>KFNWSE</title>
                    <description>Intake Cam Target Angle</description>
                    <XDFAXIS id="x"><EMBEDDEDDATA mmedaddress="0x100" mmedelementsizebits="8" mmedcolcount="4"/><indexcount>4</indexcount><units>%</units><MATH equation="1.5 * X"><VAR id="X"/></MATH></XDFAXIS>
                    <XDFAXIS id="y"><EMBEDDEDDATA mmedaddress="0x110" mmedelementsizebits="8" mmedcolcount="3"/><indexcount>3</indexcount><units>RPM</units><MATH equation="40.0 * X"><VAR id="X"/></MATH></XDFAXIS>
                    <XDFAXIS id="z"><EMBEDDEDDATA mmedtypeflags="0x01" mmedaddress="0x160" mmedelementsizebits="8" mmedrowcount="3" mmedcolcount="4"/><units>grad KW</units><MATH equation="0.75 * X"><VAR id="X"/></MATH></XDFAXIS>
                  </XDFTABLE>
                </XDFFORMAT>
                """.trimIndent()
            )
        }
        val sibBaseBin = File(tmp, "sib_cam_base.bin").apply { writeBytes(binBytes) }
        MxTAgentEngine(File(tmp, "store_sib_cam")).use { engine ->
            assertTrue(engine.callTool("mxt_load_ecu", buildJsonObject {
                put("definition_path", sibXdf.absolutePath)
                put("bin_path", sibBaseBin.absolutePath)
                put("platform", "ME7")
                put("create_draft", true)
                put("draft_path", agentDraftFile.absolutePath)
            })["ok"]!!.jsonPrimitive.boolean)
            val zwRes = engine.callTool("mxt_calibrate_me7", buildJsonObject {
                put("calculator", "kfzw")
                put("target_max_load", 245.1)
                put("target_max_rpm", 7015.0)
                put("apply_to_draft", true)
            })
            assertTrue(zwRes["ok"]!!.jsonPrimitive.boolean && zwRes["write_result"]!!.jsonObject["ok"]!!.jsonPrimitive.boolean, "Agent kfzw failed: $zwRes")
        }

        val afterDisk = FileInputStream(agentDraftFile).use { BinParser.parseToList(it, allDefs) }.associateBy { it.first.tableName }
        val kfzw2Disk = assertNotNull(afterDisk["KFZW2"]).second
        val camDisk = assertNotNull(afterDisk["KFNWSE"]).second
        val kfzw2BaseAt120 = evalPiecewiseFlatTop(kfzw2Initial.xAxis, kfzw2Initial.zAxis[0], 120.0)
        val kfzw2DiskAt120 = evalPiecewiseFlatTop(kfzw2Disk.xAxis, kfzw2Disk.zAxis[0], 120.0)
        assertTrue(
            kfzw2DiskAt120 <= kfzw2BaseAt120 + 1e-4,
            "Kfzw.siblingPostProcessor allowed KFZW2 to advance at 120% load ($kfzw2DiskAt120 > $kfzw2BaseAt120)"
        )
        val expectedCamCol1 = evalPiecewiseFlatTop(camInitial.xAxis, camInitial.zAxis[0], camDisk.xAxis[1])
        assertEquals(
            kotlin.math.round(expectedCamCol1 / 0.75) * 0.75,
            camDisk.zAxis[0][1],
            0.75 + 1e-6,
            "Non-ignition cam table KFNWSE must keep pure interpolation without Kfzw boost clamping"
        )
    }

    @Test
    fun `calcKfmiop target_max_rpm, calcKfzwop, and me7Kfvpdksd snap rescaled axes to stored counts before evaluating Z`(
        @TempDir tmp: File
    ) {
        // Build a synthetic BIN with coarse axis steps so unquantized vs snapped breakpoint Z differs by >= 1 Z LSB!
        // - KFMIOP (4x4): X load @ 0x100 (16-bit 0.1*X), Y RPM @ 0x120 (8-bit 50.0*X! 7024 -> stores 7000 = 140*50),
        //   Z torque @ 0x140 (16-bit 0.01*X) with steep RPM gradient near top row so 7024 vs 7000 differs by > 0.4%!
        // - KFZWOP (3x4): X load @ 0x200 (8-bit 2.0*X! 241.0 -> stores 240.0 = 120*2), Y RPM @ 0x210 (8-bit 40.0*X),
        //   Z deg @ 0x220 (16-bit signed 0.01*X) with -1.0 deg/% load slope so 241.0 vs 240.0 differs by 1.00 deg!
        // - KFVPDKSD (2x4) + PSPVDKUG (1x1): X ratio @ 0x300 (8-bit 0.05*X! 1.974 -> stores 1.95 = 39*0.05),
        //   Y RPM @ 0x310 (16-bit 1.0*X), Z @ 0x320 (8-bit 0.01*X), PSPVDKUG @ 0x340 (16-bit 0.01*X = 0.95).
        val buf = ByteBuffer.allocate(1024).order(ByteOrder.BIG_ENDIAN)

        // KFMIOP X @ 0x100: [40.0, 90.0, 140.0, 190.0] -> raw [400, 900, 1400, 1900]
        listOf(400, 900, 1400, 1900).forEachIndexed { i, v -> buf.putShort(0x100 + i * 2, v.toShort()) }
        // KFMIOP Y @ 0x120 (8-bit 50.0*X): [1000, 3000, 5000, 6000] -> raw [20, 60, 100, 120]
        listOf(20, 60, 100, 120).forEachIndexed { i, v -> buf.put(0x120 + i, v.toByte()) }
        // KFMIOP Z @ 0x140 (4 rows x 4 cols, 16-bit 0.01*X): col 0 (40.0% load, fixed anchor) has +0.01%/RPM slope
        // between 5000 and 6000 RPM (20.00% -> 30.00%), so at snapped 7000 RPM col 0 = 40.00%, whereas unquantized 7024 RPM = 40.24%!
        val iopZRows = listOf(
            listOf(1500, 4500, 7000, 9000), // 1000 RPM
            listOf(1500, 4500, 7000, 9000), // 3000 RPM
            listOf(2000, 4500, 7000, 7500), // 5000 RPM: col 0 = 20.00%
            listOf(3000, 4500, 7000, 9500), // 6000 RPM: col 0 = 30.00%
        )
        for (r in 0 until 4) for (c in 0 until 4) {
            buf.putShort(0x140 + (r * 4 + c) * 2, iopZRows[r][c].toShort())
        }

        // KFZWOP X @ 0x200 (8-bit 2.0*X): [40, 100, 140, 180] -> raw [20, 50, 70, 90]
        listOf(20, 50, 70, 90).forEachIndexed { i, v -> buf.put(0x200 + i, v.toByte()) }
        // KFZWOP Y @ 0x210 (8-bit 40.0*X): [2000, 4000, 6000] -> raw [50, 100, 150]
        listOf(50, 100, 150).forEachIndexed { i, v -> buf.put(0x210 + i, v.toByte()) }
        // KFZWOP Z @ 0x220 (3x4, 16-bit signed 0.01*X): [40.0, 30.0, 20.0, 0.0] -> slope between 140..180 is -0.50 deg/%!
        // At unquantized 241.0 -> -30.5 -> floored at -13.5; let's use [40.0, 34.0, 30.0, 22.0] (slope -0.20 deg/% -> at 240.0 = 10.00 deg, at 241.0 = 9.80 deg -> 0.20 deg = 20 LSB difference!)
        for (r in 0 until 3) {
            listOf(4000, 3400, 3000, 2200).forEachIndexed { c, v ->
                buf.putShort(0x220 + (r * 4 + c) * 2, v.toShort())
            }
        }

        // KFVPDKSD X @ 0x300 (8-bit 0.05*X): [1.00, 1.20, 1.40, 1.60] -> raw [20, 24, 28, 32]
        listOf(20, 24, 28, 32).forEachIndexed { i, v -> buf.put(0x300 + i, v.toByte()) }
        // KFVPDKSD Y @ 0x310 (16-bit 1.0*X): [3000, 5000]
        buf.putShort(0x310, 3000.toShort())
        buf.putShort(0x312, 5000.toShort())
        // KFVPDKSD Z @ 0x320 (2x4, 16-bit unsigned 2/65536*X):
        // Row 0 (3000 RPM, unmeasured -> resampled by keepCurrentRows): [0.50, 0.60, 0.70, 0.80] -> counts [16384, 19661, 22938, 26214]
        // Slope +0.50 per 1.0 ratio -> at snapped 1.95 = 0.975, at unquantized 1.974 = 0.987!
        // Row 1 (5000 RPM, measured in log): [0.95, 0.95, 1.016, 1.016] -> counts [31130, 31130, 33292, 33292]
        listOf(16384, 19661, 22938, 26214).forEachIndexed { c, v -> buf.putShort(0x320 + c * 2, v.toShort()) }
        listOf(31130, 31130, 33292, 33292).forEachIndexed { c, v -> buf.putShort(0x320 + (4 + c) * 2, v.toShort()) }
        // PSPVDKUG @ 0x340 (1x1, 16-bit 2/65536*X): 31130 -> 0.95
        buf.putShort(0x340, 31130.toShort())

        val binFile = File(tmp, "snap_calc.bin").apply { writeBytes(buf.array()) }
        val draftFile = File(tmp, "snap_calc.draft.bin")
        val xdfFile = File(tmp, "snap_calc.xdf").apply {
            writeText(
                """
                <XDFFORMAT version="1.60">
                  <XDFHEADER>
                    <deftitle>SnapTest</deftitle>
                    <DEFAULTS datasizeinbits="8" sigdigits="2" outputtype="1" signed="0" lsbfirst="0" float="0" />
                  </XDFHEADER>
                  <XDFTABLE uniqueid="0x1" flags="0x0">
                    <title>KFMIOP</title>
                    <XDFAXIS id="x"><EMBEDDEDDATA mmedaddress="0x100" mmedelementsizebits="16" mmedcolcount="4"/><indexcount>4</indexcount><MATH equation="0.1 * X"><VAR id="X"/></MATH></XDFAXIS>
                    <XDFAXIS id="y"><EMBEDDEDDATA mmedaddress="0x120" mmedelementsizebits="8" mmedcolcount="4"/><indexcount>4</indexcount><MATH equation="50.0 * X"><VAR id="X"/></MATH></XDFAXIS>
                    <XDFAXIS id="z"><EMBEDDEDDATA mmedaddress="0x140" mmedelementsizebits="16" mmedrowcount="4" mmedcolcount="4"/><MATH equation="0.01 * X"><VAR id="X"/></MATH></XDFAXIS>
                  </XDFTABLE>
                  <XDFTABLE uniqueid="0x2" flags="0x0">
                    <title>KFZWOP</title>
                    <XDFAXIS id="x"><EMBEDDEDDATA mmedaddress="0x200" mmedelementsizebits="8" mmedcolcount="4"/><indexcount>4</indexcount><MATH equation="2.0 * X"><VAR id="X"/></MATH></XDFAXIS>
                    <XDFAXIS id="y"><EMBEDDEDDATA mmedaddress="0x210" mmedelementsizebits="8" mmedcolcount="3"/><indexcount>3</indexcount><MATH equation="40.0 * X"><VAR id="X"/></MATH></XDFAXIS>
                    <XDFAXIS id="z"><EMBEDDEDDATA mmedtypeflags="0x01" mmedaddress="0x220" mmedelementsizebits="16" mmedrowcount="3" mmedcolcount="4"/><MATH equation="0.01 * X"><VAR id="X"/></MATH></XDFAXIS>
                  </XDFTABLE>
                  <XDFTABLE uniqueid="0x3" flags="0x0">
                    <title>KFVPDKSD</title>
                    <XDFAXIS id="x"><EMBEDDEDDATA mmedaddress="0x300" mmedelementsizebits="8" mmedcolcount="4"/><indexcount>4</indexcount><units>-</units><MATH equation="0.05 * X"><VAR id="X"/></MATH></XDFAXIS>
                    <XDFAXIS id="y"><EMBEDDEDDATA mmedaddress="0x310" mmedelementsizebits="16" mmedcolcount="2"/><indexcount>2</indexcount><units>RPM</units><MATH equation="1.0 * X"><VAR id="X"/></MATH></XDFAXIS>
                    <XDFAXIS id="z"><EMBEDDEDDATA mmedaddress="0x320" mmedelementsizebits="16" mmedrowcount="2" mmedcolcount="4"/><MATH equation="0.000030517578125 * X"><VAR id="X"/></MATH></XDFAXIS>
                  </XDFTABLE>
                  <XDFTABLE uniqueid="0x4" flags="0x0">
                    <title>PSPVDKUG</title>
                    <XDFAXIS id="x"><indexcount>1</indexcount></XDFAXIS>
                    <XDFAXIS id="y"><indexcount>1</indexcount></XDFAXIS>
                    <XDFAXIS id="z"><EMBEDDEDDATA mmedaddress="0x340" mmedelementsizebits="16" mmedrowcount="1" mmedcolcount="1"/><MATH equation="0.000030517578125 * X"><VAR id="X"/></MATH></XDFAXIS>
                  </XDFTABLE>
                </XDFFORMAT>
                """.trimIndent()
            )
        }
        val kfvLog = File(tmp, "kfv.csv").apply {
            writeText(
                buildString {
                    appendLine("TIME,nmot,wdkba,pvdks_w,pus_w,ldtvm")
                    appendLine("s,RPM,%,mbar,mbar,%")
                    // At 5000 RPM (leaving 3000 RPM row unmeasured for keepCurrentRows): pvdks_w/pus_w = 1974 / 1000 = 1.974
                    for (k in 0 until 15) {
                        appendLine("${k * 0.1},5000,99.0,1974.0,1000.0,2.0")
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

            // 1. KFZWOP with target_max_load = 241.0 -> stored X top = 240.0 (2.0*X).
            // At stored X = 240.0, linear slope -0.20 deg/% from (180.0, 22.0) gives 22.0 - 0.20*(240-180) = 10.00 deg (NOT 9.80 deg!)
            val zwopRes = engine.callTool("mxt_calibrate_me7", buildJsonObject {
                put("calculator", "kfzwop")
                put("target_max_load", 241.0)
                put("apply_to_draft", true)
            })
            assertTrue(zwopRes["ok"]!!.jsonPrimitive.boolean, "kfzwop failed: $zwopRes")
            assertEquals(240.0, zwopRes["x_axis"]!!.jsonArray.last().jsonPrimitive.double, 1e-6, "KFZWOP x_axis must report stored 240.0")

            // 2. KFMIOP with target_map_mbar keeping ~190% load, target_max_rpm = 7024.0 -> stored Y top = 7000.0 (50.0*X).
            val iopRes = engine.callTool("mxt_calibrate_me7", buildJsonObject {
                put("calculator", "kfmiop")
                put("target_map_mbar", 2200.0)
                put("target_max_rpm", 7024.0)
                put("apply_to_draft", true)
                put("include_map", true)
            })
            assertTrue(iopRes["ok"]!!.jsonPrimitive.boolean, "kfmiop failed: $iopRes")
            assertEquals(7000.0, iopRes["rpm_axis"]!!.jsonArray.last().jsonPrimitive.double, 1e-6, "KFMIOP rpm_axis must snap 7024 to stored 7000")

            // 3. KFVPDKSD with achievedRatio max = 1.974 -> stored X top = 1.950 (0.05*X)
            assertTrue(engine.callTool("mxt_logs", buildJsonObject {
                put("action", "load")
                put("path", kfvLog.absolutePath)
            })["ok"]!!.jsonPrimitive.boolean)
            val kfvRes = engine.callTool("mxt_calibrate_me7", buildJsonObject {
                put("calculator", "kfvpdksd")
                put("apply_to_draft", true)
            })
            assertTrue(kfvRes["ok"]!!.jsonPrimitive.boolean, "kfvpdksd failed: $kfvRes")
            assertEquals(1.95, kfvRes["rescaled_ratio_axis"]!!.jsonArray.last().jsonPrimitive.double, 1e-6, "KFVPDKSD ratio axis must snap 1.974 to stored 1.95")
        }

        val defs = FileInputStream(xdfFile).use { XdfParser.parseToList(it).second }
        val diskMaps = FileInputStream(draftFile).use { BinParser.parseToList(it, defs) }.associateBy { it.first.tableName }
        val zwopDisk = assertNotNull(diskMaps["KFZWOP"]).second
        assertEquals(240.0, zwopDisk.xAxis.last(), 1e-6)
        assertEquals(10.00, zwopDisk.zAxis[0].last(), 1e-2, "KFZWOP Z must be evaluated at stored 240.0% load (10.00 deg), not unquantized 241.0% (9.80 deg)")
        val iopDisk = assertNotNull(diskMaps["KFMIOP"]).second
        assertEquals(7000.0, iopDisk.yAxis.last(), 1e-6)
        // Col 0 uniform torque scale factor k cancels in row ratios:
        // row0 (1000 RPM) = 15*k; row2 (snapped 5800 RPM, t=0.80 in [5000,6000]) = 28*k -> 28/15 = 1.8667
        // (vs unquantized 5819.2 RPM -> 28.192/15 = 1.8795, +0.0128 higher — >6x outside 0.002 tolerance!)
        // row3 (snapped 7000 RPM, flat-held past 6000 RPM) = 30*k -> 30/15 = 2.0
        assertEquals(28.0 / 15.0, iopDisk.zAxis[2][0] / iopDisk.zAxis[0][0], 0.002, "KFMIOP interior row 2 Z must be evaluated at snapped 5800 RPM, not unquantized 5819.2 RPM")
        assertEquals(2.0, iopDisk.zAxis[3][0] / iopDisk.zAxis[0][0], 0.002, "KFMIOP top row 3 Z must flat-hold 6000 RPM ceiling cleanly")
        val kfvDisk = assertNotNull(diskMaps["KFVPDKSD"]).second
        assertEquals(1.95, kfvDisk.xAxis.last(), 1e-6)
        // Interior col 1: unquantized = 1.00 + 0.20 * (0.974/0.60) = 1.3247 -> Z = 0.6623;
        // snapped to 0.05*X = 1.30 -> Z = 0.60 + 0.50*(1.30 - 1.20) = 0.650 (>6x outside 0.002 tolerance)!
        assertEquals(0.650, kfvDisk.zAxis[0][1], 0.002, "KFVPDKSD unmeasured row col 1 Z must be evaluated at stored 1.30 ratio (0.650), not unquantized 1.3247 (0.6623)")
    }

    @Test
    fun `DS1 MED17 Ignition GDI ex cam control std valve lift siblings are clamped against boost advance on shared load-axis rescale`(
        @TempDir tmp: File
    ) {
        // DS1 main ignition titles contain 'cam control' and 'valve lift' — must STILL be classified as ignition-advance siblings!
        val buf = ByteBuffer.allocate(512).order(ByteOrder.LITTLE_ENDIAN)
        // Shared X load @ 0x40 (4 cols, 16-bit 0.1*X): [40, 100, 150, 200] -> raw [400, 1000, 1500, 2000]
        listOf(400, 1000, 1500, 2000).forEachIndexed { i, v -> buf.putShort(0x40 + i * 2, v.toShort()) }
        // Shared Y RPM @ 0x60 (2 rows, 16-bit 1.0*X): [3000, 6000]
        buf.putShort(0x60, 3000.toShort()); buf.putShort(0x62, 6000.toShort())
        // Gasoline 0 @ 0x80 (2x4, signed 8-bit 0.75*X): [24.0, 15.0, 6.0, 6.0] -> raw [32, 20, 8, 8]
        // Gasoline 1 (shared-axis sibling when fuel_type=GASOLINE, map_switch=0!) @ 0xA0: concave valley at 150% load
        // [24.0, 18.0, 6.0, 12.0] -> raw [32, 24, 8, 16].
        // When rescaled to 300% (newX = [40.0, 137.5, 218.75, 300.0]), unclamped SharedAxisBatch.resample puts 9.0 deg at 137.5%
        // and 12.0 deg at 218.75%, so ECU interpolation at x = 150% load bridges the chord to 9.46 deg (+3.46 deg over stock 6.0 deg!).
        // Kfzw.siblingPostProcessor MUST pull the chord down so interpolated timing at 150% load never exceeds stock 6.0 deg!
        for (r in 0 until 2) {
            listOf(32, 20, 8, 8).forEachIndexed { c, v -> buf.put(0x80 + r * 4 + c, v.toByte()) }
            listOf(32, 24, 8, 16).forEachIndexed { c, v -> buf.put(0xA0 + r * 4 + c, v.toByte()) }
            listOf(32, 24, 8, 16).forEachIndexed { c, v -> buf.put(0xC0 + r * 4 + c, v.toByte()) } // Camshaft Phasing KFNWSE (Grad KW)
            listOf(32, 24, 8, 16).forEachIndexed { c, v -> buf.put(0xE0 + r * 4 + c, v.toByte()) } // Optimum ignition angle (KFZWOP)
            listOf(32, 24, 8, 16).forEachIndexed { c, v -> buf.put(0x100 + r * 4 + c, v.toByte()) } // Class for late possible ignition angle (KFZWMS)
        }
        listOf(32, 24, 8, 16).forEachIndexed { c, v -> buf.put(0x120 + c, v.toByte()) } // 1D curve (1x4) with dummy y indexcount=1
        val binFile = File(tmp, "ds1_ign_sib.bin").apply { writeBytes(buf.array()) }
        val draftFile = File(tmp, "ds1_ign_sib.draft.bin")
        val xdfFile = File(tmp, "ds1_ign_sib.xdf").apply {
            writeText(
                """
                <XDFFORMAT version="1.60">
                  <XDFHEADER>
                    <deftitle>Ds1IgnSib</deftitle>
                    <DEFAULTS datasizeinbits="8" sigdigits="2" outputtype="1" signed="1" lsbfirst="1" float="0" />
                  </XDFHEADER>
                  <XDFTABLE uniqueid="0x1" flags="0x0">
                    <title>Ignition GDI ex cam control/std valve lift (MAIN) Gasoline 0</title>
                    <XDFAXIS id="x"><EMBEDDEDDATA mmedtypeflags="0x02" mmedaddress="0x40" mmedelementsizebits="16" mmedcolcount="4"/><indexcount>4</indexcount><units>%</units><MATH equation="0.1 * X"><VAR id="X"/></MATH></XDFAXIS>
                    <XDFAXIS id="y"><EMBEDDEDDATA mmedtypeflags="0x02" mmedaddress="0x60" mmedelementsizebits="16" mmedcolcount="2"/><indexcount>2</indexcount><units>RPM</units><MATH equation="1.0 * X"><VAR id="X"/></MATH></XDFAXIS>
                    <XDFAXIS id="z"><EMBEDDEDDATA mmedtypeflags="0x03" mmedaddress="0x80" mmedelementsizebits="8" mmedrowcount="2" mmedcolcount="4"/><units>Grad KW</units><MATH equation="0.75 * X"><VAR id="X"/></MATH></XDFAXIS>
                  </XDFTABLE>
                  <XDFTABLE uniqueid="0x2" flags="0x0">
                    <title>Ignition GDI ex cam control/std valve lift (MAIN) Gasoline 1</title>
                    <XDFAXIS id="x"><EMBEDDEDDATA mmedtypeflags="0x02" mmedaddress="0x40" mmedelementsizebits="16" mmedcolcount="4"/><indexcount>4</indexcount><units>%</units><MATH equation="0.1 * X"><VAR id="X"/></MATH></XDFAXIS>
                    <XDFAXIS id="y"><EMBEDDEDDATA mmedtypeflags="0x02" mmedaddress="0x60" mmedelementsizebits="16" mmedcolcount="2"/><indexcount>2</indexcount><units>RPM</units><MATH equation="1.0 * X"><VAR id="X"/></MATH></XDFAXIS>
                    <XDFAXIS id="z"><EMBEDDEDDATA mmedtypeflags="0x03" mmedaddress="0xA0" mmedelementsizebits="8" mmedrowcount="2" mmedcolcount="4"/><units>Grad KW</units><MATH equation="0.75 * X"><VAR id="X"/></MATH></XDFAXIS>
                  </XDFTABLE>
                  <XDFTABLE uniqueid="0x3" flags="0x0">
                    <title>Camshaft Phasing KFNWSE</title>
                    <XDFAXIS id="x"><EMBEDDEDDATA mmedtypeflags="0x02" mmedaddress="0x40" mmedelementsizebits="16" mmedcolcount="4"/><indexcount>4</indexcount><units>%</units><MATH equation="0.1 * X"><VAR id="X"/></MATH></XDFAXIS>
                    <XDFAXIS id="y"><EMBEDDEDDATA mmedtypeflags="0x02" mmedaddress="0x60" mmedelementsizebits="16" mmedcolcount="2"/><indexcount>2</indexcount><units>RPM</units><MATH equation="1.0 * X"><VAR id="X"/></MATH></XDFAXIS>
                    <XDFAXIS id="z"><EMBEDDEDDATA mmedtypeflags="0x03" mmedaddress="0xC0" mmedelementsizebits="8" mmedrowcount="2" mmedcolcount="4"/><units>Grad KW</units><MATH equation="0.75 * X"><VAR id="X"/></MATH></XDFAXIS>
                  </XDFTABLE>
                  <XDFTABLE uniqueid="0x4" flags="0x0">
                    <title>Optimum ignition angle</title>
                    <XDFAXIS id="x"><EMBEDDEDDATA mmedtypeflags="0x02" mmedaddress="0x40" mmedelementsizebits="16" mmedcolcount="4"/><indexcount>4</indexcount><units>%</units><MATH equation="0.1 * X"><VAR id="X"/></MATH></XDFAXIS>
                    <XDFAXIS id="y"><EMBEDDEDDATA mmedtypeflags="0x02" mmedaddress="0x60" mmedelementsizebits="16" mmedcolcount="2"/><indexcount>2</indexcount><units>RPM</units><MATH equation="1.0 * X"><VAR id="X"/></MATH></XDFAXIS>
                    <XDFAXIS id="z"><EMBEDDEDDATA mmedtypeflags="0x03" mmedaddress="0xE0" mmedelementsizebits="8" mmedrowcount="2" mmedcolcount="4"/><units>Grad KW</units><MATH equation="0.75 * X"><VAR id="X"/></MATH></XDFAXIS>
                  </XDFTABLE>
                  <XDFTABLE uniqueid="0x5" flags="0x0">
                    <title>Class for late possible ignition angle / map with permanently late possible ignition angle</title>
                    <description>IgCtl_agCalcMS.IgCtl_agLteDurn_GM</description>
                    <XDFAXIS id="x"><EMBEDDEDDATA mmedtypeflags="0x02" mmedaddress="0x40" mmedelementsizebits="16" mmedcolcount="4"/><indexcount>4</indexcount><units>%</units><MATH equation="0.1 * X"><VAR id="X"/></MATH></XDFAXIS>
                    <XDFAXIS id="y"><EMBEDDEDDATA mmedtypeflags="0x02" mmedaddress="0x60" mmedelementsizebits="16" mmedcolcount="2"/><indexcount>2</indexcount><units>RPM</units><MATH equation="1.0 * X"><VAR id="X"/></MATH></XDFAXIS>
                    <XDFAXIS id="z"><EMBEDDEDDATA mmedtypeflags="0x03" mmedaddress="0x100" mmedelementsizebits="8" mmedrowcount="2" mmedcolcount="4"/><units>Grad KW</units><MATH equation="0.75 * X"><VAR id="X"/></MATH></XDFAXIS>
                  </XDFTABLE>
                  <XDFTABLE uniqueid="0x6" flags="0x0">
                    <title>Filter time constant due to late ignition angle</title>
                    <XDFAXIS id="x"><EMBEDDEDDATA mmedtypeflags="0x02" mmedaddress="0x40" mmedelementsizebits="16" mmedcolcount="4"/><indexcount>4</indexcount><units>%</units><MATH equation="0.1 * X"><VAR id="X"/></MATH></XDFAXIS>
                    <XDFAXIS id="y"><indexcount>1</indexcount></XDFAXIS>
                    <XDFAXIS id="z"><EMBEDDEDDATA mmedtypeflags="0x03" mmedaddress="0x120" mmedelementsizebits="8" mmedrowcount="1" mmedcolcount="4"/><units>s</units><MATH equation="0.75 * X"><VAR id="X"/></MATH></XDFAXIS>
                  </XDFTABLE>
                </XDFFORMAT>
                """.trimIndent()
            )
        }
        MxTAgentEngine(File(tmp, "store_ds1_sib")).use { engine ->
            assertTrue(engine.callTool("mxt_load_ecu", buildJsonObject {
                put("definition_path", xdfFile.absolutePath)
                put("bin_path", binFile.absolutePath)
                put("platform", "MED17")
                put("create_draft", true)
                put("draft_path", draftFile.absolutePath)
            })["ok"]!!.jsonPrimitive.boolean)

            val res = engine.callTool("mxt_calibrate_med17", buildJsonObject {
                put("calculator", "kfzw")
                put("fuel_type", "GASOLINE")
                put("map_switch", 0)
                put("target_max_load", 300.0)
                put("apply_to_draft", true)
            })
            assertTrue(res["ok"]!!.jsonPrimitive.boolean && res["write_result"]!!.jsonObject["ok"]!!.jsonPrimitive.boolean, "DS1 kfzw failed: $res")
        }
        val defs = FileInputStream(xdfFile).use { XdfParser.parseToList(it).second }
        val disk = FileInputStream(draftFile).use { BinParser.parseToList(it, defs) }.associateBy { it.first.tableName }
        val gas1 = assertNotNull(disk["Ignition GDI ex cam control/std valve lift (MAIN) Gasoline 1"]).second
        assertEquals(300.0, gas1.xAxis.last(), 0.2)
        val at150 = evalPiecewiseFlatTop(gas1.xAxis, gas1.zAxis[0], 150.0)
        assertTrue(
            at150 <= 6.0 + 1e-4,
            "DS1 sibling 'Ignition GDI ex cam control/std valve lift (MAIN) Gasoline 1' must not advance above stock 6.0 deg at 150% load (unclamped chord = 9.46 deg), got $at150"
        )
        for (nonAdvanceTitle in listOf(
            "Camshaft Phasing KFNWSE",
            "Optimum ignition angle",
            "Class for late possible ignition angle / map with permanently late possible ignition angle",
            "Filter time constant due to late ignition angle",
        )) {
            val nonAdv = assertNotNull(disk[nonAdvanceTitle], "Missing $nonAdvanceTitle").second
            val nonAdvAt150 = evalPiecewiseFlatTop(nonAdv.xAxis, nonAdv.zAxis[0], 150.0)
            assertTrue(
                nonAdvAt150 > 8.5,
                "Non-advance sibling '$nonAdvanceTitle' must NOT be clamped down to 6.0, got $nonAdvAt150"
            )
        }
    }

    @Test
    fun `AgentProjectService open_car merges XDF, WinOLS CSV, and A2L definitions by ADR 0003 priority`(
        @TempDir tmp: File
    ) {
        // Prepare a 512-byte stock BIN with non-zero counts at 0x40 (LDRXN), 0x80 (KRKTE), and 0xC0 (MLHFM)
        val binBytes = ByteArray(512)
        ByteBuffer.wrap(binBytes).order(ByteOrder.BIG_ENDIAN).apply {
            putShort(0x40, 100.toShort()) // LDRXN raw = 100 -> XDF: 1.0*X = 100.0; CSV: 2.0*X = 200.0 (XDF must win!)
            putShort(0x80, 200.toShort()) // KRKTE raw = 200 -> CSV: 0.001*X = 0.200; A2L: 0.01*X = 2.00 (CSV must win over A2L!)
            putShort(0xC0, 300.toShort()) // MLHFM raw = 300 -> only in A2L: 0.1*X = 30.0 (A2L fills gap!)
        }
        val stockBin = File(tmp, "merge_stock.bin").apply { writeBytes(binBytes) }

        // 1. XDF defines ONLY LDRXN (equation = 1.0 * X)
        val xdfFile = File(tmp, "partial.xdf").apply {
            writeText(
                """
                <XDFFORMAT version="1.60">
                  <XDFHEADER>
                    <deftitle>PartialXdf</deftitle>
                    <DEFAULTS datasizeinbits="8" sigdigits="2" outputtype="1" signed="0" lsbfirst="0" float="0" />
                  </XDFHEADER>
                  <XDFTABLE uniqueid="0x1" flags="0x0">
                    <title>LDRXN</title>
                    <XDFAXIS id="x"><indexcount>1</indexcount></XDFAXIS>
                    <XDFAXIS id="y"><indexcount>1</indexcount></XDFAXIS>
                    <XDFAXIS id="z"><EMBEDDEDDATA mmedaddress="0x40" mmedelementsizebits="16" mmedrowcount="1" mmedcolcount="1"/><MATH equation="1.0 * X"><VAR id="X"/></MATH></XDFAXIS>
                  </XDFTABLE>
                </XDFFORMAT>
                """.trimIndent()
            )
        }

        // 2. WinOLS CSV defines LDRXN (scale = 2.0 — must lose to XDF) and KRKTE (scale = 0.001 — must beat A2L)
        val csvFile = File(tmp, "supplement.csv").apply {
            writeText(
                """
                "ID";"Address";"Name";"Size";"Org";"Description";"Units";"XAddr";"YAddr";"XUnits";"YUnits";"Scale";"XScale";"YScale";"Min";"Max"
                "LDRXN";"0x40";"Max load CSV";"1x1";"16 Bit (HiLo)";"Max load CSV";"%";"-";"-";"-";"-";"2.0";"1.0";"1.0";"0";"500"
                "KRKTE";"0x80";"Injector scaling CSV";"1x1";"16 Bit (HiLo)";"Injector scaling CSV";"ms/%";"-";"-";"-";"-";"0.001";"1.0";"1.0";"0";"10"
                """.trimIndent()
            )
        }

        // 3. A2L defines KRKTE (0.01 * X — must lose to CSV) and MLHFM (0.1 * X — must be included)
        val a2lFile = File(tmp, "base.a2l").apply {
            writeText(
                """
                ASAP2_VERSION 1 60
                /begin PROJECT MergeTest ""
                  /begin MODULE ECU ""
                    /begin RECORD_LAYOUT ScalarU16
                      FNC_VALUES 1 UWORD COLUMN_DIR DIRECT
                    /end RECORD_LAYOUT
                    /begin COMPU_METHOD CM_KRKTE_A2L "" RAT_FUNC "%6.4" "ms/%"
                      COEFFS 0 100 0 0 0 1
                    /end COMPU_METHOD
                    /begin COMPU_METHOD CM_MLHFM_A2L "" RAT_FUNC "%6.2" "kg/h"
                      COEFFS 0 10 0 0 0 1
                    /end COMPU_METHOD
                    /begin CHARACTERISTIC KRKTE "KRKTE A2L" VALUE 0x80 ScalarU16 0 CM_KRKTE_A2L 0 100
                    /end CHARACTERISTIC
                    /begin CHARACTERISTIC MLHFM "MLHFM A2L" VALUE 0xC0 ScalarU16 0 CM_MLHFM_A2L 0 2000
                    /end CHARACTERISTIC
                  /end MODULE
                /end PROJECT
                """.trimIndent()
            )
        }

        val storeDir = File(tmp, "project_store")
        val store = ProjectStore(storeDir)
        val customer = store.addCustomer("ADR0003 Customer")
        val car = store.createCar(
            customerId = customer.id,
            name = "Merged Defs S4",
            family = EcuPlatform.ME7,
            stockBin = stockBin,
            definitions = CarDefinitions(
                xdf = xdfFile.absolutePath,
                winOlsCsv = csvFile.absolutePath,
                a2l = a2lFile.absolutePath,
            ),
            profileName = null,
            partNumber = null,
        )

        MxTAgentEngine(storeDir).use { engine ->
            val openRes = engine.callTool("mxt_project", buildJsonObject {
                put("action", "open_car")
                put("car_id", car.id)
            })
            assertTrue(openRes["ok"]!!.jsonPrimitive.boolean, "open_car failed: $openRes")
            assertEquals(3, openRes["maps_loaded"]!!.jsonPrimitive.int, "All 3 merged maps (XDF + CSV + A2L) must load: $openRes")

            val ldrxn = assertNotNull(engine.findMap("LDRXN"), "LDRXN from XDF must be present")
            val krkte = assertNotNull(engine.findMap("KRKTE"), "KRKTE from CSV must be merged in")
            val mlhfm = assertNotNull(engine.findMap("MLHFM"), "MLHFM from A2L must be merged in")

            assertEquals(100.0, ldrxn.second.zAxis[0][0], 1e-6, "XDF (100.0) must override CSV (200.0) for LDRXN (ADR 0003)")
            assertEquals(0.200, krkte.second.zAxis[0][0], 1e-6, "WinOLS CSV (0.200) must override A2L (2.00) for KRKTE (ADR 0003)")
            assertEquals(30.0, mlhfm.second.zAxis[0][0], 1e-6, "A2L (30.0) must supply MLHFM absent from XDF and CSV (ADR 0003)")
        }

        // Also verify parity with StoreCalibrationRepository: a corrupt/misassigned secondary A2L slot
        // does not block opening a car when XDF is valid.
        val badA2l = File(tmp, "corrupt.a2l").apply { writeBytes(byteArrayOf(0x00, 0x01, 0x02, 0x7F)) }
        val carWithBadSecondary = store.createCar(
            customerId = customer.id,
            name = "Valid XDF + Bad Secondary A2L",
            family = EcuPlatform.ME7,
            stockBin = stockBin,
            definitions = CarDefinitions(xdf = xdfFile.absolutePath, a2l = badA2l.absolutePath),
            profileName = null,
            partNumber = null,
        )
        MxTAgentEngine(storeDir).use { engine ->
            val openRes = engine.callTool("mxt_project", buildJsonObject {
                put("action", "open_car")
                put("car_id", carWithBadSecondary.id)
            })
            assertTrue(openRes["ok"]!!.jsonPrimitive.boolean, "Valid XDF must still open when secondary A2L is invalid: $openRes")
            assertNotNull(engine.findMap("LDRXN"))
        }
    }
}

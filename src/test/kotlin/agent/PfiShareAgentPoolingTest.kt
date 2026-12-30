package agent

import data.contract.Med17LogFileContract.Header
import data.model.EcuPlatform
import data.parser.bin.BinParser
import data.parser.xdf.XdfParser
import data.profile.ConfigurationProfile
import data.project.CarContext
import data.project.CarDefinitions
import data.project.MapAssignment
import di.MxTKoin
import domain.model.med17.switches.Med17FuelSwitchSelection
import domain.model.pfi.InjectionPressureContext
import domain.model.pfi.Med17InjectorCalculator
import domain.model.pfi.PfiShareCalculator
import domain.model.pfi.PressureCompensationMode
import domain.port.CalibrationMapSlot
import domain.session.CarFlowService
import domain.session.FlowStop
import domain.session.StepStatus
import domain.session.buildPfiShareWriteBatch
import domain.session.formatInjectorInput
import domain.session.normalizeReferenceGdiPressureBar
import ecu.api.EcuWorkflowDescriptor.CalibrationStepId.INJECTORS
import ecu.api.EcuWorkflowDescriptor.CalibrationStepId.PFI_SHARE
import ecu.registry.EcuModules
import java.io.File
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.double
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import support.TestCarFixture

/**
 * Verifies that `mxt_calibrate_med17` (`dual_injection`) matches the probe/page batch when
 * `map_switch` is omitted, filters by fuel when `fuel_type`/`ethanol_pct` is given without
 * `map_switch`, and uses the engine's default `target_di_ms` when `map_switch` is explicit.
 */
class PfiShareAgentPoolingTest {

    private fun buildSyntheticDs1Fixtures(
        dir: File,
        steepCurve: Boolean = false,
        includeKrkate: Boolean = true,
    ): Triple<File, File, File> {
        dir.mkdirs()
        val buf = ByteBuffer.allocate(0x400).order(ByteOrder.LITTLE_ENDIAN)
        // Axes: load 100%, 200% (0x20); rpm 4000, 6000 (0x30)
        buf.putShort(0x20, 1000.toShort())
        buf.putShort(0x22, 2000.toShort())
        buf.putShort(0x30, 4000.toShort())
        buf.putShort(0x32, 6000.toShort())
        // Blend curve X (0, 100) @ 0x40, Z (0, 100) @ 0x48
        buf.putShort(0x40, 0.toShort())
        buf.putShort(0x42, if (steepCurve) 20.toShort() else 100.toShort())
        buf.putShort(0x48, 0.toShort())
        buf.putShort(0x4A, 100.toShort())
        // KRKATE scalars (0.0001 * X):
        // Switch 0: PFI gas=0.0410 (410), eth=0.0620 (620); GDI gas=0.0320 (320), eth=0.0480 (480)
        // Switch 1: PFI gas=0.0410 (410), eth=0.0620 (620); GDI gas=0.0320 (320), eth=0.0480 (480)
        buf.putShort(0x60, 410.toShort())
        buf.putShort(0x62, 620.toShort())
        buf.putShort(0x64, 320.toShort())
        buf.putShort(0x66, 480.toShort())
        buf.putShort(0x68, 410.toShort())
        buf.putShort(0x6A, 620.toShort())
        buf.putShort(0x6C, 320.toShort())
        buf.putShort(0x6E, 480.toShort())
        // Warm tables (2x2 u8, 1.0 * X %): Gas 0 @ 0x100, Eth 0 @ 0x110, Gas 1 @ 0x120, Eth 1 @ 0x130
        // Avg temp tables (2x2 u8, 1.0 * X %): Gas 0 @ 0x140, Eth 0 @ 0x150, Gas 1 @ 0x160, Eth 1 @ 0x170
        // Pre-fill avg temp with 40% at (0,0) and 5% elsewhere to exercise raised-only
        for (base in listOf(0x140, 0x150, 0x160, 0x170)) {
            buf.put(base, 40.toByte())
            buf.put(base + 1, 5.toByte())
            buf.put(base + 2, 5.toByte())
            buf.put(base + 3, 5.toByte())
        }

        val bin = File(dir, "ds1_pool.bin").apply { writeBytes(buf.array()) }
        fun tableXml(uid: Int, title: String, desc: String, zAddr: Int): String = """
            <XDFTABLE uniqueid="0x$uid" flags="0x0">
              <title>$title</title>
              <description>$desc</description>
              <XDFAXIS id="x"><EMBEDDEDDATA mmedaddress="0x20" mmedelementsizebits="16" mmedcolcount="2"/><indexcount>2</indexcount><units>%</units><MATH equation="0.1 * X"><VAR id="X"/></MATH></XDFAXIS>
              <XDFAXIS id="y"><EMBEDDEDDATA mmedaddress="0x30" mmedelementsizebits="16" mmedcolcount="2"/><indexcount>2</indexcount><units>RPM</units><MATH equation="1.0 * X"><VAR id="X"/></MATH></XDFAXIS>
              <XDFAXIS id="z"><EMBEDDEDDATA mmedaddress="0x${zAddr.toString(16)}" mmedelementsizebits="8" mmedrowcount="2" mmedcolcount="2"/><units>%</units><MATH equation="1.0 * X"><VAR id="X"/></MATH></XDFAXIS>
            </XDFTABLE>
        """.trimIndent()
        fun scalarXml(uid: Int, title: String, zAddr: Int): String = """
            <XDFTABLE uniqueid="0x$uid" flags="0x0">
              <title>$title</title>
              <description>$title</description>
              <XDFAXIS id="x"><indexcount>1</indexcount></XDFAXIS><XDFAXIS id="y"><indexcount>1</indexcount></XDFAXIS>
              <XDFAXIS id="z"><EMBEDDEDDATA mmedaddress="0x${zAddr.toString(16)}" mmedelementsizebits="16" mmedrowcount="1" mmedcolcount="1"/><units>ms/%</units><MATH equation="0.0001 * X"><VAR id="X"/></MATH></XDFAXIS>
            </XDFTABLE>
        """.trimIndent().takeIf { includeKrkate }.orEmpty()

        val xdf = File(dir, "ds1_pool.xdf").apply {
            writeText(
                """
                <XDFFORMAT version="1.60">
                  <XDFHEADER>
                    <deftitle>DS1 Pool Test</deftitle>
                    <DEFAULTS datasizeinbits="8" sigdigits="2" outputtype="1" signed="0" lsbfirst="1" float="0" />
                  </XDFHEADER>
                  <XDFTABLE uniqueid="0x1" flags="0x0">
                    <title>${if (steepCurve) "Ethanol % to fuel blend" else "Fuel Blend Curve"}</title>
                    <description>DS1 Flex Fuel Blend Curve</description>
                    <XDFAXIS id="x"><EMBEDDEDDATA mmedaddress="0x40" mmedelementsizebits="16" mmedcolcount="2"/><indexcount>2</indexcount><units>%</units><MATH equation="1.0 * X"><VAR id="X"/></MATH></XDFAXIS>
                    <XDFAXIS id="y"><indexcount>1</indexcount></XDFAXIS>
                    <XDFAXIS id="z"><EMBEDDEDDATA mmedaddress="0x48" mmedelementsizebits="16" mmedrowcount="1" mmedcolcount="2"/><units>%</units><MATH equation="1.0 * X"><VAR id="X"/></MATH></XDFAXIS>
                  </XDFTABLE>
                  ${scalarXml(2, "KRKATEPFI Gasoline 0", 0x60)}
                  ${scalarXml(3, "KRKATEPFI Ethanol 0", 0x62)}
                  ${scalarXml(4, "KRKATE Gasoline 0", 0x64)}
                  ${scalarXml(5, "KRKATE Ethanol 0", 0x66)}
                  ${scalarXml(6, "KRKATEPFI Gasoline 1", 0x68)}
                  ${scalarXml(7, "KRKATEPFI Ethanol 1", 0x6A)}
                  ${scalarXml(8, "KRKATE Gasoline 1", 0x6C)}
                  ${scalarXml(9, "KRKATE Ethanol 1", 0x6E)}
                  ${tableXml(10, "PFI share normal op HOM warm Gasoline 0", "DS1 warm gas 0", 0x100)}
                  ${tableXml(11, "PFI share normal op HOM warm Ethanol 0", "DS1 warm eth 0", 0x110)}
                  ${tableXml(12, "PFI share normal op HOM warm Gasoline 1", "DS1 warm gas 1", 0x120)}
                  ${tableXml(13, "PFI share normal op HOM warm Ethanol 1", "DS1 warm eth 1", 0x130)}
                  ${tableXml(14, "PFI share normal op HOM avg temp Gasoline 0", "DS1 avg gas 0", 0x140)}
                  ${tableXml(15, "PFI share normal op HOM avg temp Ethanol 0", "DS1 avg eth 0", 0x150)}
                  ${tableXml(16, "PFI share normal op HOM avg temp Gasoline 1", "DS1 avg gas 1", 0x160)}
                  ${tableXml(17, "PFI share normal op HOM avg temp Ethanol 1", "DS1 avg eth 1", 0x170)}
                </XDFFORMAT>
                """.trimIndent()
            )
        }
        val log = File(dir, "ds1_pool_log.csv").apply {
            writeText(
                "TIME,nmot_w,rl_w,wdkba,ti_l,InjSys_facPrtnPfiTar,mapswitch,ethanolpercent\n" +
                    "0.0,4000,100,99,8.0,0.0,0,50\n" +
                    "0.1,4000,200,99,12.0,0.0,1,50\n"
            )
        }
        return Triple(xdf, bin, log)
    }

    @Test
    fun `agent auto_tune_from_log without map_switch matches probe write batch for the same car`(@TempDir dir: File) {
        val (xdf, bin, log) = buildSyntheticDs1Fixtures(dir)

        MxTAgentEngine(File(dir, "store")).use { engine ->
            val cust = engine.store.addCustomer("Cust")
            val car = engine.store.createCar(
                customerId = cust.id,
                name = "RS3",
                family = EcuPlatform.MED17,
                stockBin = bin,
                definitions = CarDefinitions(xdf = xdf.absolutePath),
                profileName = null,
                partNumber = null,
            )
            assertTrue(engine.callTool("mxt_project", buildJsonObject {
                put("action", "open_car"); put("car_id", car.id)
            })["ok"]!!.jsonPrimitive.boolean)
            assertTrue(engine.callTool("mxt_project", buildJsonObject {
                put("action", "create_draft")
            })["ok"]!!.jsonPrimitive.boolean)
            assertTrue(engine.callTool("mxt_logs", buildJsonObject {
                put("action", "load"); put("path", log.absolutePath)
            })["ok"]!!.jsonPrimitive.boolean)

            val res = engine.callTool("mxt_calibrate_med17", buildJsonObject {
                put("calculator", "dual_injection")
                put("sub_action", "auto_tune_from_log")
                put("dry_run", true)
            })
            assertTrue(res["ok"]!!.jsonPrimitive.boolean, "Expected pooled auto_tune_from_log to succeed: $res")
            val targets = res["pfi_warm_targets"]!!.jsonArray.map { it.jsonPrimitive.content }

            // Build the exact same batch the probe builds for this car
            val policy = EcuModules.forPlatform(EcuPlatform.MED17).writeTargetPolicy
            val catalog = PfiShareCalculator.enumerateDs1PfiShareTables(engine.mapList)
            val logMap = mapOf(
                Header.RPM_COLUMN_HEADER to listOf(4000.0, 4000.0),
                Header.ENGINE_LOAD_HEADER to listOf(100.0, 200.0),
                Header.THROTTLE_PLATE_ANGLE_HEADER to listOf(99.0, 99.0),
                Header.FUEL_INJECTOR_ON_TIME_HEADER to listOf(8.0, 12.0),
                Header.PFI_SPLIT_FACTOR_HEADER to listOf(0.0, 0.0),
                Header.MAP_SWITCH_HEADER to listOf(0.0, 1.0),
                Header.ETHANOL_CONTENT_HEADER to listOf(50.0, 50.0),
            )
            val dual = (engine.activeCar()!!.setup.settings ?: ConfigurationProfile()).dualInjection
            val targetDi = String.format(
                Locale.ROOT,
                "%.1f",
                Med17InjectorCalculator.defaultTargetDiOnTimeMs(
                    binFileName = engine.activeBinFile?.name,
                    tables = engine.mapList,
                    directInjectorFlowCcMin = dual.directInjectorFlowRateCcMin,
                    gdiKrkateMsPerPct = 0.040,
                ),
            ).toDouble()
            fun displayed(v: Double) = formatInjectorInput(v).toDouble()
            val pressure = InjectionPressureContext(
                mode = PressureCompensationMode.REFERENCE_TO_OPERATING,
                referencePfiDifferentialBar = displayed(dual.referencePortDifferentialPressureBar),
                operatingPfiRailGaugeBar = displayed(dual.portInjectorFuelPressureBar),
                operatingManifoldGaugeBar = displayed(dual.operatingManifoldPressureBarGauge),
                referenceGdiRailBarAbsolute = displayed(normalizeReferenceGdiPressureBar(dual.referenceDirectPressureBarAbsolute)),
                operatingGdiRailBarAbsolute = displayed(dual.directInjectorFuelPressureBar),
            )
            val probeBatch = buildPfiShareWriteBatch(
                catalog = catalog,
                tables = engine.mapList,
                policy = policy,
                targetSwitches = listOf(0, 1),
                logData = logMap,
                useLoggedDi = true,
                targetDi = targetDi,
                loadBins = PfiShareCalculator.selectLoadBinsForLog(logMap),
                fallbackPortKrkte = 0.0515,
                fallbackDirectKrkte = 0.040,
                pressure = pressure,
                lambda = 1.0,
                deadTime = 0.0,
                diWindowDeg = null,
            )

            assertEquals(probeBatch.map { it.first.tableName }, targets)
            assertEquals(targetDi, res["target_di_ms"]!!.jsonPrimitive.double, 0.01)

            // Apply and verify disk values match the probe batch on every table
            val applyRes = engine.callTool("mxt_calibrate_med17", buildJsonObject {
                put("calculator", "dual_injection")
                put("sub_action", "auto_tune_from_log")
                put("apply_to_draft", true)
            })
            assertTrue(applyRes["ok"]!!.jsonPrimitive.boolean, "apply failed: $applyRes")
            val defs = FileInputStream(xdf).use { XdfParser.parseToList(it).second }
            val diskMaps = FileInputStream(engine.writableDraftBin()!!).use { BinParser.parseToList(it, defs) }
                .associate { it.first.tableName to it.second }
            for ((def, expectedMap) in probeBatch) {
                val actual = diskMaps.getValue(def.tableName)
                for (r in expectedMap.zAxis.indices) {
                    for (c in expectedMap.zAxis[r].indices) {
                        assertEquals(expectedMap.zAxis[r][c], actual.zAxis[r][c], 1.0, "${def.tableName} ($r,$c)")
                    }
                }
            }
        }
    }

    @Test
    fun `agent auto_tune_from_log with fuel_type and no map_switch pools switches and writes only that fuel`(@TempDir dir: File) {
        val (xdf, bin, log) = buildSyntheticDs1Fixtures(dir)

        MxTAgentEngine(File(dir, "store")).use { engine ->
            val cust = engine.store.addCustomer("Cust")
            val car = engine.store.createCar(
                customerId = cust.id,
                name = "RS3",
                family = EcuPlatform.MED17,
                stockBin = bin,
                definitions = CarDefinitions(xdf = xdf.absolutePath),
                profileName = null,
                partNumber = null,
            )
            assertTrue(engine.callTool("mxt_project", buildJsonObject {
                put("action", "open_car"); put("car_id", car.id)
            })["ok"]!!.jsonPrimitive.boolean)
            assertTrue(engine.callTool("mxt_logs", buildJsonObject {
                put("action", "load"); put("path", log.absolutePath)
            })["ok"]!!.jsonPrimitive.boolean)

            val res = engine.callTool("mxt_calibrate_med17", buildJsonObject {
                put("calculator", "dual_injection")
                put("sub_action", "auto_tune_from_log")
                put("fuel_type", "GASOLINE")
                put("dry_run", true)
            })
            assertTrue(res["ok"]!!.jsonPrimitive.boolean, "Expected pooled gasoline-only auto_tune_from_log to succeed: $res")
            val targets = res["pfi_warm_targets"]!!.jsonArray.map { it.jsonPrimitive.content }
            assertEquals(
                listOf(
                    "PFI share normal op HOM warm Gasoline 0",
                    "PFI share normal op HOM avg temp Gasoline 0",
                    "PFI share normal op HOM warm Gasoline 1",
                    "PFI share normal op HOM avg temp Gasoline 1",
                ),
                targets,
            )
            assertFalse(targets.any { it.contains("Ethanol") })
        }
    }

    @Test
    fun `pooled reverse writes both positive shares and previews the larger share`(@TempDir dir: File) {
        val (mixed, _) = pooledSolve(dir.resolve("mixed"), "reverse_pfi_split", 15, fuelType = "GASOLINE")
        assertEquals(bothTargets, targetsOf(mixed).sorted())
        assertEquals(ethWarm0, mixed["pfi_warm_map_found"]!!.jsonPrimitive.content)
        assertEquals(0.062, mixed["krkte_pfi"]!!.jsonPrimitive.double, 1e-6)
        assertEquals(0.048, mixed["krkte_gdi"]!!.jsonPrimitive.double, 1e-6)
        // 100 % load requires 4.8 ms on the ethanol constant; a 4 ms target leaves 16.7 % for PFI.
        assertEquals(16.7, previewShare(mixed), 1e-6)
        assertFalse("warning" in mixed)

        val (pure, bytes) = pooledSolve(dir.resolve("pure"), "reverse_pfi_split", 30)
        assertEquals(ethTargets, targetsOf(pure).sorted())
        assertEquals(mixed["required_pfi_pct"], pure["required_pfi_pct"], "the ethanol preview is the same solve")
        assertEquals("Gasoline tables omitted", pure["warning"]!!.jsonPrimitive.content)
        for (range in listOf(0x100..0x103, 0x120..0x123)) {
            assertTrue(range.all { bytes[it] == 100.toByte() })
        }
        for (base in listOf(0x140, 0x160)) {
            assertEquals(listOf(40, 5, 5, 5), bytes.slice(base..base + 3).map { it.toInt() })
        }
        assertEquals(listOf(17, 58, 17, 58), bytes.slice(eth0Warm).map { it.toInt() })
        assertEquals(listOf(40, 58, 17, 58), bytes.slice(0x150..0x153).map { it.toInt() })
    }

    @Test
    fun `pooled log tune uses both banks only when the requested fuel has evidence`(@TempDir dir: File) {
        val (mixed, _) = pooledSolve(dir.resolve("mixed"), "auto_tune_from_log", 15, loggedContent = "15")
        assertEquals(bothTargets, targetsOf(mixed).sorted())
        assertEquals(ethWarm0, mixed["pfi_warm_map_found"]!!.jsonPrimitive.content)
        assertEquals(0.048, mixed["krkte_gdi"]!!.jsonPrimitive.double, 1e-6)
        assertEquals(2, mixed["measured_cells"]!!.jsonPrimitive.content.toInt())
        // At E15 the logged constant is 0.044 ms/%. Rescale the 8 ms row to 0.048, then solve to 4 ms.
        assertEquals(54.2, previewShare(mixed), 1e-6)
        assertFalse("warning" in mixed)

        val (missing, bytes) = pooledSolve(dir.resolve("missing"), "auto_tune_from_log", 15)
        assertEquals(ethTargets, targetsOf(missing).sorted())
        assertEquals("Gasoline tables omitted", missing["warning"]!!.jsonPrimitive.content)
        assertTrue(gas0Warm.all { bytes[it] == 100.toByte() })
    }

    @Test
    fun `pooled fuel targeting handles no curve named E85 and the logged blend`(@TempDir dir: File) {
        val (mixed, _) = pooledSolve(
            dir.resolve("mixed"), "auto_tune_from_log", 85, loggedContent = "85", steepCurve = false,
        )
        assertEquals(bothTargets, targetsOf(mixed).sorted())
        assertFalse("warning" in mixed)

        val (missing, _) = pooledSolve(dir.resolve("missing"), "auto_tune_from_log", 85, steepCurve = false)
        assertEquals(ethTargets, targetsOf(missing).sorted())
        assertEquals("Gasoline tables omitted", missing["warning"]!!.jsonPrimitive.content)

        val (tie, _) = pooledSolve(dir.resolve("tie"), "reverse_pfi_split", 10)
        assertEquals(bothTargets, targetsOf(tie).sorted())
        assertEquals("PFI share normal op HOM warm Gasoline 0", tie["pfi_warm_map_found"]!!.jsonPrimitive.content)

        val (named, _) = pooledSolve(dir.resolve("named"), "reverse_pfi_split", fuelType = "E85", steepCurve = false)
        assertEquals(ethTargets, targetsOf(named).sorted())

        val (logged, _) = pooledSolve(
            dir.resolve("logged"), "auto_tune_from_log", loggedContent = "100", loggedBlend = "0",
        )
        assertEquals(bothTargets, targetsOf(logged).sorted())
        assertEquals("PFI share normal op HOM warm Gasoline 0", logged["pfi_warm_map_found"]!!.jsonPrimitive.content)
        assertEquals(0.032, logged["krkte_gdi"]!!.jsonPrimitive.double, 1e-6)
        assertFalse("warning" in logged)
    }

    private fun previewShare(result: JsonObject): Double =
        result["required_pfi_pct"]!!.jsonArray[6].jsonArray[4].jsonPrimitive.double

    private val ethWarm0 = "PFI share normal op HOM warm Ethanol 0"
    private fun targets(bank: String) = listOf("avg temp", "warm").flatMap { mode ->
        (0..1).map { "PFI share normal op HOM $mode $bank $it" }
    }
    private val gasTargets get() = targets("Gasoline")
    private val ethTargets get() = targets("Ethanol")
    private val bothTargets get() = (gasTargets + ethTargets).sorted()

    private fun pooledSolve(
        dir: File,
        action: String,
        ethanol: Int? = null,
        fuelType: String? = null,
        loggedContent: String = "",
        loggedBlend: String = "",
        steepCurve: Boolean = true,
    ): Pair<JsonObject, ByteArray> {
        val (xdf, bin, log) = buildSyntheticDs1Fixtures(dir, steepCurve)
        bin.writeBytes(bin.readBytes().also { bytes ->
            for (base in listOf(0x100, 0x110, 0x120, 0x130)) {
                for (offset in 0..3) bytes[base + offset] = 100
            }
        })
        val contentColumn = if (loggedContent.isNotEmpty()) ",ethanolpercent" else ""
        val contentCell = if (loggedContent.isNotEmpty()) ",$loggedContent" else ""
        val blendColumn = if (loggedBlend.isNotEmpty()) ",blendfuel" else ""
        val blendCell = if (loggedBlend.isNotEmpty()) ",$loggedBlend" else ""
        log.writeText(
            "TIME,nmot_w,rl_w,wdkba,ti_l,InjSys_facPrtnPfiTar,mapswitch$contentColumn$blendColumn\n" +
                "0.0,4000,100,99,8.0,0.0,0$contentCell$blendCell\n" +
                "0.1,4000,200,99,12.0,0.0,1$contentCell$blendCell\n",
        )
        val draft = File(dir, "draft.bin")
        return MxTAgentEngine(File(dir, "store")).use { engine ->
            assertTrue(engine.callTool("mxt_load_ecu", buildJsonObject {
                put("platform", "MED17")
                put("definition_path", xdf.absolutePath)
                put("bin_path", bin.absolutePath)
                put("create_draft", true)
                put("draft_path", draft.absolutePath)
            })["ok"]!!.jsonPrimitive.boolean)
            if (action == "auto_tune_from_log") {
                assertTrue(engine.callTool("mxt_logs", buildJsonObject {
                    put("action", "load"); put("path", log.absolutePath)
                })["ok"]!!.jsonPrimitive.boolean)
            }
            val result = engine.callTool("mxt_calibrate_med17", buildJsonObject {
                put("calculator", "dual_injection")
                put("sub_action", action)
                put("target_di_ms", 4.0)
                put("pressure_compensated", true)
                put("apply_to_draft", true)
                ethanol?.let { put("ethanol_pct", it) }
                fuelType?.let { put("fuel_type", it) }
            })
            assertTrue(result["ok"]!!.jsonPrimitive.boolean, "$result")
            result to draft.readBytes()
        }
    }

    @Test
    fun `an assigned two by two table is never an agent injector constant`(@TempDir dir: File) {
        val (xdf, bin, _) = buildSyntheticDs1Fixtures(dir, includeKrkate = false)
        val wrong = "PFI share normal op HOM warm Gasoline 0"
        bin.writeBytes(bin.readBytes().also { it[0x100] = 2 })

        MxTAgentEngine(File(dir, "store")).use { engine ->
            val car = engine.store.createCar(
                engine.store.addCustomer("Shop").id, "Synthetic", EcuPlatform.MED17, bin,
                CarDefinitions(xdf = xdf.absolutePath), null, null,
            )
            engine.store.updateCar(car.id) {
                val assignment = MapAssignment(wrong, "DS1 warm gas 0", "%")
                it.copy(setup = it.setup.copy(maps = mapOf(
                    CalibrationMapSlot.KRKTE_PFI.storageKey to assignment,
                    CalibrationMapSlot.KRKTE_GDI.storageKey to assignment,
                )))
            }
            assertTrue(engine.callTool("mxt_project", buildJsonObject {
                put("action", "open_car"); put("car_id", car.id)
            })["ok"]!!.jsonPrimitive.boolean)
            assertEquals(wrong, engine.activeCar()!!.setup.maps.getValue(CalibrationMapSlot.KRKTE_GDI.storageKey).title)

            for (explicitSwitch in listOf(true, false)) {
                for (overrideValues in listOf(false, true)) {
                    val result = engine.callTool("mxt_calibrate_med17", buildJsonObject {
                        put("calculator", "dual_injection")
                        put("sub_action", "reverse_pfi_split")
                        put("fuel_type", "GASOLINE")
                        if (explicitSwitch) put("map_switch", 0)
                        if (overrideValues) {
                            put("krkte_pfi", 0.060)
                            put("krkte_gdi", 0.020)
                        }
                    })
                    assertTrue(result["ok"]!!.jsonPrimitive.boolean, "$result")
                    assertEquals(if (overrideValues) 0.060 else 0.032, result["krkte_pfi"]!!.jsonPrimitive.double, 1e-6)
                    assertEquals(if (overrideValues) 0.020 else 0.015, result["krkte_gdi"]!!.jsonPrimitive.double, 1e-6)
                    assertEquals(5.0, result["target_di_ms"]!!.jsonPrimitive.double, 0.01)
                }
            }
        }
    }

    @Test
    fun `an assigned injector table leaves the affected injector and PFI Share dots quiet`(@TempDir dir: File) {
        val (xdf, bin, _) = buildSyntheticDs1Fixtures(dir, includeKrkate = false)
        bin.writeBytes(bin.readBytes().also { it[0x100] = 2 })
        val slots = listOf(
            CalibrationMapSlot.KRKTE_PFI to "Port Injector",
            CalibrationMapSlot.KRKTE_GDI to "Direct Injector",
        )
        for ((slot, view) in slots) {
            TestCarFixture.unconfined(dir.resolve(view.replace(' ', '-'))).use { fixture ->
                fixture.openCar(family = EcuPlatform.MED17, xdf = xdf, bin = bin, openDraft = true)
                val table = fixture.awaitTables().single { it.first.tableName == "PFI share normal op HOM warm Gasoline 0" }
                fixture.selectMap(slot, table.first)
                val context = CarContext.forCar(checkNotNull(fixture.openCar))
                val (scope, _) = MxTKoin.openCarScope(fixture.koin, context)
                try {
                    val flow = scope.get<CarFlowService>()
                    flow.start()
                    val settled = runBlocking { withTimeout(30_000) { flow.state.first { it.settled } } }
                    assertEquals(StepStatus.NONE, settled.stops[FlowStop(INJECTORS, view)])
                    assertEquals(StepStatus.NONE, settled.stops[FlowStop(PFI_SHARE)])
                } finally {
                    scope.close()
                }
            }
        }
    }

    /** Tunes switch 0 from two full-throttle rows at [ethanol] % and returns the tables written and the BIN. */
    private fun tuneSwitch0(dir: File, ethanol: Int, fuelType: String? = null): Pair<kotlinx.serialization.json.JsonObject, ByteArray> {
        val (xdf, bin, _) = buildSyntheticDs1Fixtures(dir)
        val log = File(dir, "e$ethanol.csv").apply {
            writeText(
                "TIME,nmot_w,rl_w,wdkba,ti_l,InjSys_facPrtnPfiTar,mapswitch,ethanolpercent\n" +
                    "0.0,4000,100,99,8.0,0.0,0,$ethanol\n" +
                    "0.1,4000,200,99,12.0,0.0,0,$ethanol\n"
            )
        }
        // Both warm tables start at 100 %, so a table that is written is told from one that is not.
        bin.writeBytes(bin.readBytes().also { bytes -> (gas0Warm + eth0Warm).forEach { bytes[it] = 100 } })
        val draft = File(dir, "draft.bin")
        return MxTAgentEngine(File(dir, "store")).use { engine ->
            assertTrue(engine.callTool("mxt_load_ecu", buildJsonObject {
                put("platform", "MED17")
                put("definition_path", xdf.absolutePath)
                put("bin_path", bin.absolutePath)
                put("create_draft", true)
                put("draft_path", draft.absolutePath)
            })["ok"]!!.jsonPrimitive.boolean)
            assertTrue(engine.callTool("mxt_logs", buildJsonObject {
                put("action", "load"); put("path", log.absolutePath)
            })["ok"]!!.jsonPrimitive.boolean)
            val res = engine.callTool("mxt_calibrate_med17", buildJsonObject {
                put("calculator", "dual_injection")
                put("sub_action", "auto_tune_from_log")
                put("map_switch", 0)
                put("apply_to_draft", true)
                fuelType?.let { put("fuel_type", it) }
            })
            assertTrue(res["ok"]!!.jsonPrimitive.boolean, "$res")
            res to draft.readBytes()
        }
    }

    private val gas0Warm = 0x100..0x103
    private val eth0Warm = 0x110..0x113

    private fun targetsOf(result: kotlinx.serialization.json.JsonObject) =
        result["pfi_warm_targets"]!!.jsonArray.map { it.jsonPrimitive.content }

    @Test
    fun `agent PFI share from an E10 log writes the gasoline table and says which bank it took`(@TempDir dir: File) {
        val (res, bytes) = tuneSwitch0(dir, ethanol = 10)

        assertEquals(listOf("PFI share normal op HOM warm Gasoline 0"), targetsOf(res))
        assertEquals("GASOLINE", res["fuel_bank"]!!.jsonPrimitive.content)
        assertEquals("90", res["fuel_bank_share_pct"]!!.jsonPrimitive.content)
        assertTrue(res["warning"]!!.jsonPrimitive.content.contains("fuel_type='ETHANOL'"), "$res")
        assertTrue(gas0Warm.any { bytes[it] != 100.toByte() }, "the gasoline table is written")
        assertTrue(eth0Warm.all { bytes[it] == 100.toByte() }, "the ethanol table keeps its bytes")
    }

    @Test
    fun `agent PFI share from a log mostly on ethanol writes the ethanol table`(@TempDir dir: File) {
        val (res, bytes) = tuneSwitch0(dir, ethanol = 80)

        assertEquals(listOf("PFI share normal op HOM warm Ethanol 0"), targetsOf(res))
        assertEquals("ETHANOL", res["fuel_bank"]!!.jsonPrimitive.content)
        assertEquals("80", res["fuel_bank_share_pct"]!!.jsonPrimitive.content)
        assertTrue(eth0Warm.any { bytes[it] != 100.toByte() }, "the ethanol table is written")
        assertTrue(gas0Warm.all { bytes[it] == 100.toByte() }, "the gasoline table keeps its bytes")
    }

    @Test
    fun `agent PFI share takes the bank fuel_type names over the log's`(@TempDir dir: File) {
        val (res, bytes) = tuneSwitch0(dir, ethanol = 10, fuelType = "ETHANOL")

        assertEquals(listOf("PFI share normal op HOM warm Ethanol 0"), targetsOf(res))
        assertTrue(gas0Warm.all { bytes[it] == 100.toByte() })
    }

    @Test
    fun `agent with explicit map_switch uses engine default target_di_ms when omitted`(@TempDir dir: File) {
        val (xdf, bin, _) = buildSyntheticDs1Fixtures(dir)

        MxTAgentEngine(File(dir, "store")).use { engine ->
            assertTrue(engine.callTool("mxt_load_ecu", buildJsonObject {
                put("platform", "MED17")
                put("definition_path", xdf.absolutePath)
                put("bin_path", bin.absolutePath)
            })["ok"]!!.jsonPrimitive.boolean)

            val res = engine.callTool("mxt_calibrate_med17", buildJsonObject {
                put("calculator", "dual_injection")
                put("sub_action", "reverse_pfi_split")
                put("map_switch", 0)
            })
            assertTrue(res["ok"]!!.jsonPrimitive.boolean, "$res")
            // GDI KRKATE 0.032 -> DAZA default 6.0 ms (not old hardcoded 5.0 ms)
            assertEquals(6.0, res["target_di_ms"]!!.jsonPrimitive.double, 0.01)
        }
    }
}

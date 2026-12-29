package ecu

import data.logger.LoggerMode
import data.logs.LogKind
import data.logs.LogPolicy
import data.model.EcuPlatform
import data.parser.bin.BinParser
import data.parser.xdf.AxisDefinition
import data.parser.xdf.TableDefinition
import data.parser.xdf.XdfParser
import data.project.CarContext
import domain.math.map.Map3d
import domain.model.simulator.PidSimulator
import ecu.api.EcuLogAdapter.LogConsumer
import ecu.api.EcuPhysicsModel
import ecu.api.EcuWorkflowDescriptor.CalibrationGroup
import ecu.api.EcuWorkflowDescriptor.CalibrationGroupId
import ecu.api.EcuWorkflowDescriptor.CalibrationStepId
import ecu.api.MapWriteTargetPolicy.CalibrationMapFamily
import ecu.registry.EcuModules
import org.junit.jupiter.api.Test
import support.PrivateTestData
import support.RequiresPrivateTestData
import ui.navigation.ToolsTab
import ui.screens.kfmiop.KfmiopAxisConvention
import ui.screens.logs.LogTool
import java.io.File
import java.io.FileInputStream
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Architectural & contract tests for the plug-in [ecu.api.EcuModule] architecture.
 *
 * Verifies:
 * 1. Complete registry coverage for every [EcuPlatform].
 * 2. Strict UI-free boundary for `src/main/kotlin/ecu/` (zero Compose or `ui.*` imports).
 * 3. Authentic per-ECU physics laws (`ME7` velocity/100 + Finding 10 vs `MED17` parallel/1000 + adaptive VE, `MED9` transposed KFMIOP).
 * 4. Authoritative DS1 map-switching discovery & active-switch routing across real DAZA (`404E`) & DNWA (`404H`) XDFs.
 * 5. Exact parity between `EcuModules` workflow/log adapters and `CalibrationTab`, `ToolsTab`, `LogPolicy`, `LogTool`.
 * 6. Regression guard preventing scattered `EcuPlatform.*` branches from returning to the 28 refactored shell/domain files.
 */
class EcuModuleArchitectureTest {

    @Test
    fun `every EcuPlatform is registered uniquely in EcuModules`() {
        val allPlatforms = EcuModules.all.map { it.platform }
        assertEquals(EcuPlatform.entries.toSet(), allPlatforms.toSet())
        assertEquals(EcuPlatform.entries.size, allPlatforms.size)
        for (platform in EcuPlatform.entries) {
            val module = EcuModules.forPlatform(platform)
            assertEquals(platform, module.platform)
            assertEquals(platform, module.workflow.platform)
        }
    }

    @Test
    fun `core and ecu subprojects remain strictly UI-free and isolated from each other`() {
        val subprojectRoots = mapOf(
            "core" to File("core/src/main/kotlin"),
            "ecu-me7" to File("ecu-me7/src/main/kotlin"),
            "ecu-med17" to File("ecu-med17/src/main/kotlin"),
            "ecu-med9" to File("ecu-med9/src/main/kotlin"),
            "ecu-motronic" to File("ecu-motronic/src/main/kotlin")
        )
        for ((name, dir) in subprojectRoots) {
            assertTrue(dir.isDirectory, "Expected Gradle subproject source dir: ${dir.path}")
            if (name.startsWith("ecu-")) {
                val serviceFile = File("$name/src/main/resources/META-INF/services/ecu.api.EcuModule")
                assertTrue(serviceFile.isFile && serviceFile.readText().isNotBlank(), "Missing ServiceLoader descriptor: ${serviceFile.path}")
            }
        }

        val ecuFiles = subprojectRoots.filterKeys { it.startsWith("ecu-") }
            .values
            .flatMap { it.walkTopDown().filter { f -> f.isFile && f.extension == "kt" }.toList() }
        assertTrue(ecuFiles.size >= 20, "Expected >= 20 files across :ecu-* subprojects, found ${ecuFiles.size}")

        val forbiddenUi = Regex("""^\s*import\s+(androidx\.compose|ui\.)""", RegexOption.MULTILINE)
        val uiViolations = subprojectRoots.values
            .flatMap { it.walkTopDown().filter { f -> f.isFile && f.extension == "kt" }.toList() }
            .mapNotNull { file ->
                val match = forbiddenUi.find(file.readText())
                if (match != null) "${file.path}: ${match.value.trim()}" else null
            }
        assertTrue(uiViolations.isEmpty(), "UI imports found inside :core or :ecu-*:\n${uiViolations.joinToString("\n")}")

        val forbiddenConcreteEcu = Regex("""^\s*import\s+ecu\.(me7|med17|med9|motronic)\.""", RegexOption.MULTILINE)
        val crossEcuViolations = (subprojectRoots.values + File("src/main/kotlin"))
            .flatMap { it.walkTopDown().filter { f -> f.isFile && f.extension == "kt" }.toList() }
            .mapNotNull { file ->
                val match = forbiddenConcreteEcu.find(file.readText())
                if (match != null) "${file.path}: ${match.value.trim()}" else null
            }
        assertTrue(
            crossEcuViolations.isEmpty(),
            "Concrete ecu.<family> imports must stay encapsulated inside each :ecu-* subproject:\n${crossEcuViolations.joinToString("\n")}"
        )
    }

    @Test
    fun `ME7 vs MED17 physics enforce authentic boost PID control laws and D-gain rules`() {
        val me7 = EcuModules.forPlatform(EcuPlatform.ME7).physics
        val med17 = EcuModules.forPlatform(EcuPlatform.MED17).physics

        assertEquals(EcuPhysicsModel.PidControlLaw.ME7_VELOCITY_PER_100_HPA, me7.pidControlLaw)
        assertEquals(EcuPhysicsModel.PidControlLaw.MED17_PARALLEL_PER_1000_HPA, med17.pidControlLaw)
        assertTrue(me7.supportsNativeChecksums)
        assertFalse(med17.supportsNativeChecksums)
        assertFalse(me7.supportsMdnormScaling)
        assertTrue(med17.supportsMdnormScaling)
        assertFalse(me7.usesAdaptiveVeModel)
        assertTrue(med17.usesAdaptiveVeModel)

        // ME7 velocity form: P = (Q0 - Q2) * lde / 100
        val me7Step = me7.computePidStep(
            mode = PidSimulator.PidMode.DYNAMIC,
            stepIndex = 1,
            lde = 200.0,
            previousLde = 150.0,
            q0 = 5.0,
            q1 = 1.0,
            q2 = 2.0,
            ldrq0s = 0.4,
            ldrq1st = 0.05,
            dtMs = 20.0
        )
        assertEquals(6.0, me7Step.ldptv, 1e-6)        // (5 - 2) * 200 / 100
        assertEquals(1.5, me7Step.deltaLditv, 1e-6)   // 1.0 * 150 / 100
        assertEquals(1.0, me7Step.ldrdtv, 1e-6)       // 2.0 * (200 - 150) / 100

        // MED17 parallel form: P = Q0 * lde / 1000 (does NOT subtract Q2 from Q0)
        val med17Step = med17.computePidStep(
            mode = PidSimulator.PidMode.DYNAMIC,
            stepIndex = 1,
            lde = 200.0,
            previousLde = 150.0,
            q0 = 50.0,
            q1 = 10.0,
            q2 = 20.0,
            ldrq0s = 0.4,
            ldrq1st = 0.05,
            dtMs = 20.0
        )
        assertEquals(10.0, med17Step.ldptv, 1e-6)     // 50 * 200 / 1000
        assertEquals(1.5, med17Step.deltaLditv, 1e-6) // 10 * 150 / 1000
        assertEquals(1.0, med17Step.ldrdtv, 1e-6)     // 20 * (200 - 150) / 1000

        // ME7 Finding 10: D-gain forbidden below 2500 RPM and capped at 0.6 * P
        val q0Map = Map3d(arrayOf(100.0, 200.0), arrayOf(2000.0, 4000.0), arrayOf(arrayOf(10.0, 10.0), arrayOf(10.0, 10.0)))
        val badQ2 = Map3d(arrayOf(100.0, 200.0), arrayOf(2000.0, 4000.0), arrayOf(arrayOf(3.0, 3.0), arrayOf(9.5, 9.5)))
        assertTrue(me7.validatePidDMap(badQ2, effectiveMaxP = 10.0).size == 2)
        assertTrue(med17.validatePidDMap(badQ2, effectiveMaxP = 10.0).isEmpty())
        assertTrue(me7.isPidDForbiddenAtRpm(2000.0))
        assertFalse(med17.isPidDForbiddenAtRpm(2000.0))
        assertEquals(0.0, me7.enforcePidDConstraints(4.0, rpm = 2000.0, lde = 100.0, referencePMap = q0Map), 1e-6)
        assertEquals(6.0, me7.enforcePidDConstraints(9.0, rpm = 4000.0, lde = 100.0, referencePMap = q0Map), 1e-6)
        assertEquals(9.0, med17.enforcePidDConstraints(9.0, rpm = 2000.0, lde = 100.0, referencePMap = q0Map), 1e-6)

        // MED17 native PLSOL round-trip: psrs_w = rl / fupsrls + pbrints
        val med17Params = EcuPhysicsModel.LoadPressureParams(fupsrls = 0.105, pbrintsMbar = 340.0, useNativeMed17Model = true)
        val rl = med17.pressureToLoad(3500.0, med17Params)
        assertEquals(3500.0, med17.loadToPressure(rl, med17Params), 1e-6)
    }

    @Test
    fun `MED9 defaults KFMIOP to transposed RPM-on-X while preserving metadata-first precedence`() {
        fun axis(id: String, unit: String) = AxisDefinition(
            id = id,
            type = 0,
            address = 0,
            indexCount = 11,
            sizeBits = 16,
            rowCount = 1,
            columnCount = 11,
            unit = unit,
            equation = "X",
            varId = "X",
            axisValues = emptyList()
        )
        val zAxis = axis("z", "%")

        val unlabeled = TableDefinition(
            tableName = "KFMIOP",
            tableDescription = "",
            xAxis = axis("", ""),
            yAxis = axis("", ""),
            zAxis = zAxis
        )
        assertTrue(KfmiopAxisConvention.storedRpmOnX(unlabeled, EcuPlatform.MED9))
        assertFalse(KfmiopAxisConvention.storedRpmOnX(unlabeled, EcuPlatform.ME7))
        assertFalse(KfmiopAxisConvention.storedRpmOnX(unlabeled, EcuPlatform.MED17))

        val explicitLoadOnX = TableDefinition(
            tableName = "KFMIOP",
            tableDescription = "",
            xAxis = axis("rl_w", "%"),
            yAxis = axis("nmot_w", "1/min"),
            zAxis = zAxis
        )
        assertFalse(KfmiopAxisConvention.storedRpmOnX(explicitLoadOnX, EcuPlatform.MED9))
    }

    @Test
    fun `workflow descriptors, tabs, log policy, and log tools are consistent across all platforms`() {
        for (platform in EcuPlatform.entries) {
            val module = EcuModules.forPlatform(platform)
            assertEquals(module.logs.acceptedLogKinds, LogPolicy.accepted(platform))

            val expectedTools = module.workflow.toolsWorkflows.toSet()
            val actualTools = ToolsTab.entries.filter { platform in it.platforms }.map { it.workflowId }.toSet()
            assertEquals(expectedTools, actualTools, "ToolsTab mismatch for $platform")

            for (tool in LogTool.entries) {
                // VE Model reads Optimizer logs but is a calibration step, which not every family has.
                // Range reads PLSOL logs and is a calibration step of the same kind.
                val step = when (tool) {
                    LogTool.VE_MODEL -> CalibrationStepId.VE_MODEL
                    LogTool.RANGE -> CalibrationStepId.RANGE
                    LogTool.LAMBDA_TARGET -> CalibrationStepId.LAMBDA_TARGET
                    else -> null
                }
                val offered = step == null || module.workflow.calibrationGroups.any { step in it.steps }
                assertEquals(
                    module.logs.supportsConsumer(tool.consumer) && offered,
                    tool.appliesTo(platform),
                    "LogTool.${tool.name} mismatch for $platform"
                )
            }
            assertEquals(
                platform == EcuPlatform.ME7 || platform == EcuPlatform.MED9,
                LogTool.VE_MODEL.appliesTo(platform),
                "VE Model is an ME7 and MED9 tool: $platform"
            )
            assertEquals(platform == EcuPlatform.MED17, LogTool.RANGE.appliesTo(platform), "Range is a MED17 tool: $platform")
            assertEquals(
                platform == EcuPlatform.ME7 || platform == EcuPlatform.MED17,
                LogTool.LAMBDA_TARGET.appliesTo(platform),
                "Lambda Target is an ME7 and MED17 tool: $platform"
            )
        }

        // Exact calibration groups and steps per family (section 3.2)
        assertEquals(
            listOf(
                CalibrationGroup(CalibrationGroupId.FUELING, listOf(CalibrationStepId.INJECTORS, CalibrationStepId.CLOSED_LOOP, CalibrationStepId.OPEN_LOOP, CalibrationStepId.LAMBDA_TARGET)),
                CalibrationGroup(CalibrationGroupId.AIR_MODEL, listOf(
                    CalibrationStepId.MAP_SENSOR, CalibrationStepId.VE_MODEL, CalibrationStepId.ALPHA_N, CalibrationStepId.DISPLACEMENT,
                )),
                CalibrationGroup(CalibrationGroupId.TORQUE_TIMING, listOf(CalibrationStepId.TORQUE_TIMING)),
                CalibrationGroup(CalibrationGroupId.BOOST, listOf(CalibrationStepId.SIGNAL_CHAIN, CalibrationStepId.BOOST_REQUEST, CalibrationStepId.THROTTLE_HANDOFF, CalibrationStepId.BOOST_CONTROL, CalibrationStepId.INTAKE_TEMP)),
                CalibrationGroup(CalibrationGroupId.ENGINE_SPEED, listOf(CalibrationStepId.REV_LIMIT, CalibrationStepId.IDLE)),
                CalibrationGroup(CalibrationGroupId.DRIVETRAIN, listOf(CalibrationStepId.SPEED_LIMIT, CalibrationStepId.WHEELS_GEARS, CalibrationStepId.TRACTION)),
            ),
            EcuModules.forPlatform(EcuPlatform.ME7).workflow.calibrationGroups,
        )
        assertEquals(
            listOf(
                CalibrationGroup(CalibrationGroupId.RANGE, listOf(CalibrationStepId.RANGE)),
                CalibrationGroup(CalibrationGroupId.FUELING, listOf(CalibrationStepId.INJECTORS, CalibrationStepId.PFI_SHARE, CalibrationStepId.FUEL_TRIM, CalibrationStepId.LAMBDA_TARGET)),
                CalibrationGroup(CalibrationGroupId.AIR_MODEL, listOf(CalibrationStepId.PRESSURE_SENSORS)),
                CalibrationGroup(CalibrationGroupId.TORQUE_TIMING, listOf(CalibrationStepId.TORQUE_TIMING)),
                CalibrationGroup(CalibrationGroupId.BOOST, listOf(CalibrationStepId.SIGNAL_CHAIN, CalibrationStepId.BOOST_REQUEST, CalibrationStepId.BOOST_CONTROL)),
            ),
            EcuModules.forPlatform(EcuPlatform.MED17).workflow.calibrationGroups,
        )
        assertEquals(
            listOf(
                CalibrationGroup(CalibrationGroupId.FUELING, listOf(CalibrationStepId.INJECTORS, CalibrationStepId.CLOSED_LOOP, CalibrationStepId.OPEN_LOOP)),
                CalibrationGroup(CalibrationGroupId.AIR_MODEL, listOf(CalibrationStepId.VE_MODEL, CalibrationStepId.ALPHA_N)),
                CalibrationGroup(CalibrationGroupId.TORQUE_TIMING, listOf(CalibrationStepId.TORQUE_TIMING)),
                CalibrationGroup(CalibrationGroupId.BOOST, listOf(CalibrationStepId.SIGNAL_CHAIN, CalibrationStepId.BOOST_REQUEST, CalibrationStepId.THROTTLE_HANDOFF, CalibrationStepId.BOOST_CONTROL)),
            ),
            EcuModules.forPlatform(EcuPlatform.MED9).workflow.calibrationGroups,
        )
        assertEquals(
            listOf(
                CalibrationGroup(CalibrationGroupId.FUELING, listOf(CalibrationStepId.INJECTORS, CalibrationStepId.CLOSED_LOOP, CalibrationStepId.OPEN_LOOP)),
                CalibrationGroup(CalibrationGroupId.AIR_MODEL, listOf(CalibrationStepId.ALPHA_N)),
                CalibrationGroup(CalibrationGroupId.TORQUE_TIMING, listOf(CalibrationStepId.TORQUE_TIMING)),
                CalibrationGroup(CalibrationGroupId.BOOST, listOf(CalibrationStepId.BOOST_CONTROL)),
            ),
            EcuModules.forPlatform(EcuPlatform.MOTRONIC).workflow.calibrationGroups,
        )

        // Cross-family group/step invariants
        val stepToGroup = mutableMapOf<CalibrationStepId, CalibrationGroupId>()
        for (platform in EcuPlatform.entries) {
            val module = EcuModules.forPlatform(platform)
            val groups = module.workflow.calibrationGroups
            assertEquals(platform == EcuPlatform.MED17, groups.any { it.id == CalibrationGroupId.RANGE }, "$platform RANGE group")
            val allSteps = groups.flatMap { it.steps }
            assertEquals(allSteps.size, allSteps.toSet().size, "$platform lists a step more than once")
            assertEquals(platform == EcuPlatform.MED17, CalibrationStepId.RANGE in allSteps, "$platform RANGE step")
            assertEquals(platform == EcuPlatform.MED17, CalibrationStepId.PRESSURE_SENSORS in allSteps, "$platform PRESSURE_SENSORS availability")
            assertEquals(
                platform == EcuPlatform.ME7 || platform == EcuPlatform.MED17,
                CalibrationStepId.LAMBDA_TARGET in allSteps,
                "$platform LAMBDA_TARGET availability"
            )
            assertEquals(
                module.workflow.capabilities.supportsOptimizer,
                CalibrationStepId.SIGNAL_CHAIN in allSteps,
                "SIGNAL_CHAIN parity with supportsOptimizer for $platform"
            )
            assertEquals(
                module.optimizer.hasStaticVeTab,
                CalibrationStepId.VE_MODEL in allSteps,
                "VE_MODEL parity with optimizer.hasStaticVeTab for $platform"
            )
            for (group in groups) {
                for (step in group.steps) {
                    val prev = stepToGroup.putIfAbsent(step, group.id)
                    if (prev != null) {
                        assertEquals(prev, group.id, "Step $step sits in different groups across families")
                    }
                }
            }
        }

        // PFI Share gating: MED17 offers PFI_SHARE only when port-injection tables exist; other families offer all steps.
        val med17Workflow = EcuModules.forPlatform(EcuPlatform.MED17).workflow
        assertFalse(med17Workflow.offersStep(CalibrationStepId.PFI_SHARE, emptyList()))
        val scalarAxis = AxisDefinition(id = "z", type = 0, address = 0x1000, indexCount = 1, sizeBits = 16, rowCount = 1, columnCount = 1, unit = "", equation = "X", varId = "", axisValues = emptyList())
        val map2dAxis = AxisDefinition(id = "z", type = 0, address = 0x2000, indexCount = 2, sizeBits = 16, rowCount = 2, columnCount = 2, unit = "", equation = "X", varId = "", axisValues = emptyList())
        val gdiOnly = TableDefinition("KRKATE GDI", "KRKATE", null, null, scalarAxis) to Map3d(emptyArray(), emptyArray(), arrayOf(arrayOf(0.03)))
        assertFalse(med17Workflow.offersStep(CalibrationStepId.PFI_SHARE, listOf(gdiOnly)))
        val krkatePfi = TableDefinition("Port injector constant", "KRKATEPFI", null, null, scalarAxis) to Map3d(emptyArray(), emptyArray(), arrayOf(arrayOf(0.02)))
        assertTrue(med17Workflow.offersStep(CalibrationStepId.PFI_SHARE, listOf(krkatePfi)))
        val pfiShareWarm = TableDefinition("PFI share normal op HOM warm", "", map2dAxis, map2dAxis, map2dAxis) to
            Map3d(arrayOf(1000.0, 2000.0), arrayOf(50.0, 100.0), arrayOf(arrayOf(0.5, 0.5), arrayOf(0.5, 0.5)))
        assertTrue(med17Workflow.offersStep(CalibrationStepId.PFI_SHARE, listOf(pfiShareWarm)))
        assertFalse(med17Workflow.offersStep(CalibrationStepId.LAMBDA_TARGET, emptyList()))
        val kflbts = TableDefinition("KFLBTS", "Lambda for component protection", map2dAxis, map2dAxis, map2dAxis) to
            Map3d(arrayOf(1000.0, 2000.0), arrayOf(100.0, 150.0), arrayOf(arrayOf(0.95, 0.90), arrayOf(0.85, 0.80)))
        assertTrue(med17Workflow.offersStep(CalibrationStepId.LAMBDA_TARGET, listOf(kflbts)))

        val me7Workflow = EcuModules.forPlatform(EcuPlatform.ME7).workflow
        assertFalse(me7Workflow.offersStep(CalibrationStepId.LAMBDA_TARGET, emptyList()))
        val lamfa = TableDefinition("LAMFA", "Lambda driver request", map2dAxis, map2dAxis, map2dAxis) to
            Map3d(arrayOf(50.0, 100.0), arrayOf(2000.0, 5000.0), arrayOf(arrayOf(1.0, 0.85), arrayOf(1.0, 0.80)))
        assertTrue(me7Workflow.offersStep(CalibrationStepId.LAMBDA_TARGET, listOf(lamfa)))
        for (step in CalibrationStepId.entries.filter { it != CalibrationStepId.LAMBDA_TARGET }) {
            assertTrue(me7Workflow.offersStep(step, emptyList()), "ME7.offersStep($step, empty) must be true")
        }
        for (platform in listOf(EcuPlatform.MED9, EcuPlatform.MOTRONIC)) {
            val wf = EcuModules.forPlatform(platform).workflow
            for (step in CalibrationStepId.entries) {
                assertTrue(wf.offersStep(step, emptyList()), "$platform.offersStep($step, empty) must be true")
            }
        }

        // Spot-check key nomenclature and capability distinctions
        assertEquals("KFLMIOP", EcuModules.forPlatform(EcuPlatform.MED17).workflow.nomenclature.kfmiopLabel)
        assertEquals("KFLMIRL", EcuModules.forPlatform(EcuPlatform.MED17).workflow.nomenclature.kfmirlLabel)
        assertEquals("KFMDOPT", EcuModules.forPlatform(EcuPlatform.MOTRONIC).workflow.nomenclature.kfmiopLabel)
        assertEquals("KFVPDKLD", EcuModules.forPlatform(EcuPlatform.MED9).workflow.nomenclature.kfvpdksdLabel)
        assertEquals("KRKATE", EcuModules.forPlatform(EcuPlatform.MED17).workflow.nomenclature.krkteLabel)
        assertEquals("FGAT0", EcuModules.forPlatform(EcuPlatform.MOTRONIC).workflow.nomenclature.fuelingPrimaryTabLabel)
        assertFalse(EcuModules.forPlatform(EcuPlatform.MOTRONIC).optimizer.supported)
        assertNull(EcuModules.forPlatform(EcuPlatform.MOTRONIC).writeTargetPolicy.nativeWriteOverwriteWarning(CalibrationMapFamily.KFZW_MAIN, emptyList()))
        assertTrue(EcuModules.forPlatform(EcuPlatform.MED17).logs.acceptedLogKinds.contains(LogKind.DS1_CSV))
        assertTrue(EcuModules.forPlatform(EcuPlatform.ME7).logs.supportsConsumer(LogConsumer.OPEN_LOOP_AFR))
        assertFalse(EcuModules.forPlatform(EcuPlatform.MED17).logs.supportsConsumer(LogConsumer.OPEN_LOOP_AFR))

        // Map catalog & logger adapter parity across all 4 platforms
        assertEquals(19, EcuModules.forPlatform(EcuPlatform.ME7).mapCatalog.setupSlots.size)
        assertEquals(14, EcuModules.forPlatform(EcuPlatform.MED17).mapCatalog.setupSlots.size)
        assertEquals(16, EcuModules.forPlatform(EcuPlatform.MED9).mapCatalog.setupSlots.size)
        assertEquals(11, EcuModules.forPlatform(EcuPlatform.MOTRONIC).mapCatalog.setupSlots.size)
        for (platform in EcuPlatform.entries) {
            val module = EcuModules.forPlatform(platform)
            assertTrue(module.mapCatalog.agentKeyMapNames.isNotEmpty())
            assertTrue(module.logger.supportedModes.isNotEmpty())
            for (mode in LoggerMode.entries) {
                assertEquals(
                    mode in module.logger.supportedModes,
                    platform in mode.platforms,
                    "LoggerMode.${mode.name} mismatch for $platform"
                )
            }
        }
        assertEquals(listOf(LoggerMode.NATIVE_UDS), EcuModules.forPlatform(EcuPlatform.MED17).logger.supportedModes)
        assertEquals(
            listOf(LoggerMode.ME7LOGGER_EXE, LoggerMode.NATIVE_KWP2000),
            EcuModules.forPlatform(EcuPlatform.ME7).logger.supportedModes
        )

        // CarContext scoping respects platform capabilities
        val med17Ctx = CarContext.forPlatform(EcuPlatform.MED17)
        assertEquals(EcuPlatform.MED17, med17Ctx.family)
        assertEquals(EcuModules.forPlatform(EcuPlatform.MED17), med17Ctx.module)
        assertFalse(med17Ctx.hack5120)
    }

    @Test
    @RequiresPrivateTestData
    fun `Ds1MapWriteTargetPolicy discovers all DS1 switch families on real 404E DAZA and 404H DNWA XDFs`() {
        val policy = EcuModules.forPlatform(EcuPlatform.MED17).writeTargetPolicy
        assertTrue(policy.supportsMapSwitching)

        fun loadMaps(xdfRel: String, binRel: String): List<Pair<TableDefinition, Map3d>> {
            val xdfFile = PrivateTestData.file(xdfRel)
            val binFile = PrivateTestData.file(binRel)
            val (_, defs) = FileInputStream(xdfFile).use { XdfParser.parseToList(it) }
            return FileInputStream(binFile).use { BinParser.parseToList(it, defs) }
        }

        // DAZA 404E
        val maps404e = loadMaps("example/med17/404E/404E_normal.xdf", "example/med17/404E/MED17_1_62_STOCK.bin")
        val warm404e = policy.discoverTargets(CalibrationMapFamily.PFI_SHARE_WARM, maps404e)
        val avg404e = policy.discoverTargets(CalibrationMapFamily.PFI_SHARE_AVG_TEMP, maps404e)
        val kfzw404e = policy.discoverTargets(CalibrationMapFamily.KFZW_MAIN, maps404e)
        val krktePfi404e = policy.discoverTargets(CalibrationMapFamily.KRKATE_PFI, maps404e)
        val krkteGdi404e = policy.discoverTargets(CalibrationMapFamily.KRKATE_GDI, maps404e)
        val rkw404e = policy.discoverTargets(CalibrationMapFamily.RKW_TRIM, maps404e)

        assertEquals(20, warm404e.totalSwitchSlots, "404E warm PFI share slots")
        assertEquals(20, avg404e.totalSwitchSlots, "404E avg temp PFI share slots")
        assertEquals(20, kfzw404e.totalSwitchSlots, "404E KFZW MAIN switch slots")
        assertTrue(krktePfi404e.totalSwitchSlots >= 18, "404E KRKATEPFI switch slots")
        assertTrue(krkteGdi404e.totalSwitchSlots >= 18, "404E KRKATE GDI switch slots")
        assertTrue(rkw404e.totalSwitchSlots >= 18, "404E rk_w switch slots")
        assertNotNull(policy.nativeWriteOverwriteWarning(CalibrationMapFamily.PFI_SHARE_WARM, maps404e))

        // Active-switch targeting: E85 -> Ethanol 2, E10 -> Gasoline 2, E40 -> both
        val e85Targets = policy.resolveActiveTargets(CalibrationMapFamily.PFI_SHARE_WARM, maps404e, mapSwitch = 2, ethanolPercent = 85.0)
        assertEquals(1, e85Targets.size)
        assertTrue(e85Targets.single().first.tableName.endsWith("Ethanol 2"))

        val e10Targets = policy.resolveActiveTargets(CalibrationMapFamily.PFI_SHARE_WARM, maps404e, mapSwitch = 2, ethanolPercent = 10.0)
        assertEquals(1, e10Targets.size)
        assertTrue(e10Targets.single().first.tableName.endsWith("Gasoline 2"))

        val flexTargets = policy.resolveActiveTargets(CalibrationMapFamily.PFI_SHARE_WARM, maps404e, mapSwitch = 2, ethanolPercent = 40.0)
        assertEquals(2, flexTargets.size)

        // DNWA 404H
        val maps404h = loadMaps("example/med17/404H/404H_normal.xdf", "example/med17/404H/MED17_1_62_STOCK.bin")
        assertEquals(20, policy.discoverTargets(CalibrationMapFamily.PFI_SHARE_WARM, maps404h).totalSwitchSlots, "404H warm PFI share slots")
        assertEquals(20, policy.discoverTargets(CalibrationMapFamily.KFZW_MAIN, maps404h).totalSwitchSlots, "404H DNWA GDI+-PFI MAIN KFZW switch slots")
    }

    @Test
    fun `MapWriteTargetPolicy resolveFuelSlotWeights handles per-bank asymmetric fallback and non-DS1 default`() {
        val med17Policy = EcuModules.forPlatform(EcuPlatform.MED17).writeTargetPolicy
        val me7Policy = EcuModules.forPlatform(EcuPlatform.ME7).writeTargetPolicy
        val unit2x2 = Map3d(arrayOf(50.0, 200.0), arrayOf(2000.0, 6000.0), arrayOf(arrayOf(0.5, 0.5), arrayOf(0.5, 0.5)))
        val gas1Def = TableDefinition(
            "PFI share normal op HOM warm Gasoline 1", "PFI Gas 1", null, null,
            data.parser.xdf.AxisDefinition("z", 0x02, 0x10, 4, 16, 2, 2, "-", "0.000030517578125 * X", "X", emptyList())
        )
        val eth0Def = TableDefinition(
            "PFI share normal op HOM warm Ethanol 0", "PFI Eth 0", null, null,
            data.parser.xdf.AxisDefinition("z", 0x02, 0x20, 4, 16, 2, 2, "-", "0.000030517578125 * X", "X", emptyList())
        )
        val asymMaps = listOf(gas1Def to unit2x2, eth0Def to unit2x2)

        // Asymmetric per-bank fallback with targetDef == null across all 4 ethanolPercent branches:
        val e85 = med17Policy.resolveFuelSlotWeights(CalibrationMapFamily.PFI_SHARE_WARM, asymMaps, targetDef = null, mapSwitch = 99, ethanolPercent = 85.0)
        assertEquals("Ethanol 0", e85.primaryLabel)
        assertNull(e85.secondaryLabel)

        val e10 = med17Policy.resolveFuelSlotWeights(CalibrationMapFamily.PFI_SHARE_WARM, asymMaps, targetDef = null, mapSwitch = 99, ethanolPercent = 10.0)
        assertEquals("Gasoline 1", e10.primaryLabel)
        assertNull(e10.secondaryLabel)

        val e40 = med17Policy.resolveFuelSlotWeights(CalibrationMapFamily.PFI_SHARE_WARM, asymMaps, targetDef = null, mapSwitch = 99, ethanolPercent = 40.0)
        assertEquals("Gasoline 1", e40.primaryLabel)
        assertEquals("Ethanol 0", e40.secondaryLabel)
        assertEquals(0.40, e40.secondaryWeight, 1e-6)

        val noEth = med17Policy.resolveFuelSlotWeights(CalibrationMapFamily.PFI_SHARE_WARM, asymMaps, targetDef = null, mapSwitch = 99, ethanolPercent = null)
        assertEquals("Gasoline 1", noEth.primaryLabel)
        assertNull(noEth.secondaryLabel)

        // Non-DS1 default interface method:
        val me7Default = me7Policy.resolveFuelSlotWeights(CalibrationMapFamily.PFI_SHARE_WARM, asymMaps, targetDef = null, mapSwitch = 2, ethanolPercent = 85.0)
        assertEquals("Gasoline 0", me7Default.primaryLabel)
        assertNull(me7Default.secondaryLabel)
    }

    @Test
    fun `Me7MapCatalog rejects unpatched MapSwitching and ADV shadow tables for KFLDRL and KFZW`() {
        val me7Catalog = EcuModules.forPlatform(EcuPlatform.ME7).mapCatalog
        fun def2d(title: String, desc: String, unit: String, addr: Int): TableDefinition {
            val xAxis = AxisDefinition("x", 0x02, addr - 0x20, 2, 16, 1, 2, "", "X", "X", emptyList())
            val yAxis = AxisDefinition("y", 0x02, addr - 0x10, 2, 16, 2, 1, "1/min", "X", "X", emptyList())
            val zAxis = AxisDefinition("z", 0x02, addr, 4, 16, 2, 2, unit, "X", "X", emptyList())
            return TableDefinition(title, desc, xAxis, yAxis, zAxis)
        }
        val rpm = arrayOf(2000.0, 5000.0)
        val duty = arrayOf(20.0, 80.0)
        val load = arrayOf(50.0, 150.0)

        // Sorted alphabetically just like XdfParser: 'K' (75) precedes '[' (91).
        val kfldrlPatchUnpatched = def2d("KFLDRL - Map for linearising charge pressure", "KFLDRL", "%", 0xE8600) to
            Map3d(duty, rpm, arrayOf(arrayOf(254.82, 186.54), arrayOf(231.59, 321.94)))
        val kfldrlAdvUnpatched = def2d("KFLDRL - Map for linearising charge pressure - ADV", "KFLDRL", "%", 0xE8740) to
            Map3d(duty, rpm, arrayOf(arrayOf(23.89, 180.99), arrayOf(101.52, 327.67)))
        val kfldrlPrimary = def2d("[KFLDRL] - Map for linearising charge pressure", "KFLDRL", "%", 0x2C152) to
            Map3d(duty, rpm, arrayOf(arrayOf(15.0, 75.0), arrayOf(20.0, 95.0)))

        val kfzwPatchUnpatched = def2d("KFZW - Target ignition angle", "-", "gradKW", 0xE8000) to
            Map3d(rpm, load, arrayOf(arrayOf(-96.0, 95.25), arrayOf(-45.0, 88.5)))
        val kfzwAdvUnpatched = def2d("KFZW - Target ignition angle - ADV", "-", "gradKW", 0xE8300) to
            Map3d(rpm, load, arrayOf(arrayOf(-94.5, 95.25), arrayOf(-55.5, 60.0)))
        val kfzwUm = def2d("KFZW_UM", "Monitoring ignition", "deg", 0x140D8) to
            Map3d(rpm, load, arrayOf(arrayOf(10.0, 20.0), arrayOf(12.0, 22.0)))
        val kfzw2 = def2d("KFZW2", "Cam 2 ignition", "deg", 0x11D32) to
            Map3d(rpm, load, arrayOf(arrayOf(11.0, 21.0), arrayOf(13.0, 23.0)))
        val kfzwPrimary = def2d("[KFZW] - Target ignition angle - Chassis 1,2", "-", "gradKW", 0x1322E) to
            Map3d(rpm, load, arrayOf(arrayOf(-9.75, 26.25), arrayOf(5.25, 46.5)))

        val mapList = listOf(
            kfldrlPatchUnpatched,
            kfldrlAdvUnpatched,
            kfldrlPrimary,
            kfzwPatchUnpatched,
            kfzwAdvUnpatched,
            kfzwUm,
            kfzw2,
            kfzwPrimary
        )

        // Canonical resolution must pick primary [KFLDRL] (0x2C152) and [KFZW] (0x1322E)
        val resolvedLdrl = assertNotNull(me7Catalog.resolveCanonicalMap("KFLDRL", mapList))
        assertEquals(0x2C152, resolvedLdrl.first.zAxis.address)
        val resolvedKfzw = assertNotNull(me7Catalog.resolveCanonicalMap("KFZW", mapList))
        assertEquals(0x1322E, resolvedKfzw.first.zAxis.address)

        // Snapshot resolution must resolve valid primary tables BOTH with profile=null AND with default MBox profile
        // (regression: MBox profile name-only fallback must never shadow resolveKfldrl/resolveKfzw on non-MBox XDFs!)
        val snapNoProfile = domain.model.simulator.plant.EcuCalibrationSnapshot.fromMapList(
            mapList = mapList,
            platform = EcuPlatform.ME7,
            label = "volvo-synth-no-profile",
            profile = null
        )
        assertEquals(95.0, assertNotNull(snapNoProfile.kfldrl).zAxis[1][1], 1e-6)
        assertEquals(46.5, assertNotNull(snapNoProfile.kfzw).zAxis[1][1], 1e-6)

        val exactTitleShadowLdrl = def2d("KFLDRL", "Unpatched MapSwitching", "%", 0xE8600) to
            Map3d(duty, rpm, arrayOf(arrayOf(250.0, 310.0), arrayOf(400.0, 510.0)))
        val exactTitleShadowKfzw = def2d("KFZW", "Unpatched MapSwitching", "gradKW", 0xE8000) to
            Map3d(rpm, load, arrayOf(arrayOf(10.0, 40.0), arrayOf(65.0, 84.0)))
        val snapDefaultProfile = domain.model.simulator.plant.EcuCalibrationSnapshot.fromMapList(
            mapList = listOf(exactTitleShadowLdrl, kfldrlPrimary, exactTitleShadowKfzw, kfzwPrimary),
            platform = EcuPlatform.ME7,
            label = "volvo-synth-default-profile"
        )
        assertEquals(95.0, assertNotNull(snapDefaultProfile.kfldrl).zAxis[1][1], 1e-6)
        assertEquals(46.5, assertNotNull(snapDefaultProfile.kfzw).zAxis[1][1], 1e-6)

        // Even when an - ADV table has physically valid values and sorts first, primary non-ADV must win
        val kfldrlAdvValid = def2d("KFLDRL - Sport - ADV", "KFLDRL", "%", 0xE8740) to
            Map3d(duty, rpm, arrayOf(arrayOf(30.0, 85.0), arrayOf(40.0, 98.0)))
        val kfzwAdvValid = def2d("KFZW - Sport - ADV", "KFZW", "gradKW", 0xE8300) to
            Map3d(rpm, load, arrayOf(arrayOf(0.0, 20.0), arrayOf(8.0, 38.0)))
        val validAdvList = listOf(kfldrlAdvValid, kfldrlPrimary, kfzwAdvValid, kfzwPrimary)
        assertEquals(0x2C152, assertNotNull(me7Catalog.resolveCanonicalMap("KFLDRL", validAdvList)).first.zAxis.address)
        assertEquals(0x1322E, assertNotNull(me7Catalog.resolveCanonicalMap("KFZW", validAdvList)).first.zAxis.address)

        // 16-bit KFZW variant titles ("KFZW (16-bit load)" and "KFZW(16-bit)") resolve while KFZW_UM / KFZW2 are skipped
        val kfzw16 = def2d("KFZW (16-bit load)", "Ignition angle map", "deg", 0x11C72) to
            Map3d(rpm, load, arrayOf(arrayOf(5.0, 25.0), arrayOf(10.0, 35.0)))
        val kfzw16NoSpace = def2d("KFZW(16-bit)", "Ignition angle map", "deg", 0x11C74) to
            Map3d(rpm, load, arrayOf(arrayOf(5.0, 25.0), arrayOf(10.0, 35.0)))
        assertEquals(0x11C72, assertNotNull(me7Catalog.resolveCanonicalMap("KFZW", listOf(kfzwUm, kfzw2, kfzw16))).first.zAxis.address)
        assertEquals(0x11C74, assertNotNull(me7Catalog.resolveCanonicalMap("KFZW", listOf(kfzwUm, kfzw2, kfzw16NoSpace))).first.zAxis.address)

        // Exact profile match (MBox 16-bit KFZW, custom profile KFLDRL/KFZW/KRKTE) and explicit bySlot override resolve*
        val kfzw8Bit = def2d("KFZW", "Ignition angle map", "grad KW", 0x11C72) to
            Map3d(arrayOf(10.0, 191.25), rpm, arrayOf(arrayOf(5.0, 15.0), arrayOf(10.0, 20.0)))
        val kfzw16BitMbox = def2d("KFZW", "Ignition angle map, 16 bit load", "grad KW", 0x11C72) to
            Map3d(arrayOf(10.0, 250.0), rpm, arrayOf(arrayOf(5.0, 15.0), arrayOf(10.0, 20.0)))
        val mbox16Snap = domain.model.simulator.plant.EcuCalibrationSnapshot.fromMapList(
            mapList = listOf(kfzw8Bit, kfzw16BitMbox),
            platform = EcuPlatform.ME7,
            label = "mbox-16bit-kfzw"
        )
        assertEquals(250.0, assertNotNull(mbox16Snap.kfzw).xAxis.last(), 1e-6, "MBox exact profile must pick 16-bit KFZW over 8-bit KFZW")

        // Real 551M 16-bit KFZW BIN + 20190711 XDF with default MBox profile must resolve 16-bit 0x10032 (191.23%), not 8-bit 0x100FF (191.25%)
        val xdf551m = java.io.File("example/me7/xdf/8D0907551M-20190711.xdf")
        val bin16BitKfzw = java.io.File("example/me7/bin/8D0907551M-0002 (16Bit KFZW).bin")
        assertTrue(xdf551m.exists(), "Public 551M XDF missing: ${xdf551m.path}")
        assertTrue(bin16BitKfzw.exists(), "Public 16-bit KFZW BIN missing: ${bin16BitKfzw.path}")
        val (_, defs551m) = xdf551m.inputStream().use { data.parser.xdf.XdfParser.parseToList(it) }
        val mbox16RealSnap = domain.model.simulator.plant.EcuCalibrationSnapshot.fromBin(
            binFile = bin16BitKfzw,
            definitions = defs551m,
            platform = EcuPlatform.ME7,
            label = "551M-16bit-real"
        )
        assertEquals(191.23, assertNotNull(mbox16RealSnap.kfzw).xAxis.last(), 0.01, "Real 551M 16-bit KFZW must use 16-bit 0x10032 axis (191.23), not 8-bit 0x100FF (191.25)")

        // Custom ConfigurationProfile exact match & explicit selectedMaps slot & loose byProfile fallback
        val customLdrl = def2d("KFLDRL_CUSTOM", "Custom WGDC", "%", 0x2D000) to
            Map3d(duty, rpm, arrayOf(arrayOf(30.0, 60.0), arrayOf(35.0, 70.0)))
        val customKfzw = def2d("KFZW_CUSTOM", "Custom timing", "deg", 0x2D100) to
            Map3d(rpm, load, arrayOf(arrayOf(8.0, 22.0), arrayOf(12.0, 30.0)))
        val customKrkte = TableDefinition("KRKTE_E85", "E85 KRKTE", null, null, AxisDefinition("z", 0x02, 0x2D200, 1, 16, 1, 1, "ms/%", "X", "X", emptyList())) to
            Map3d(emptyArray(), emptyArray(), arrayOf(arrayOf(0.115)))
        val stockKrkte = TableDefinition("KRKTE", "Stock KRKTE", null, null, AxisDefinition("z", 0x02, 0x1C2BC, 1, 16, 1, 1, "ms/%", "X", "X", emptyList())) to
            Map3d(emptyArray(), emptyArray(), arrayOf(arrayOf(0.0835)))
        val customProfile = data.profile.ConfigurationProfile(
            name = "Custom ME7",
            mapDefinitions = mapOf(
                "KFLDRL" to data.profile.MapDefinitionRef("KFLDRL_CUSTOM", "Custom WGDC", "%"),
                "KFZW" to data.profile.MapDefinitionRef("KFZW_CUSTOM", "Custom timing", "deg"),
                "KRKTE" to data.profile.MapDefinitionRef("KRKTE_E85", "E85 KRKTE", "ms/%"),
            )
        )
        val customList = listOf(kfldrlPrimary, customLdrl, kfzwPrimary, customKfzw, stockKrkte, customKrkte)
        val customProfileSnap = domain.model.simulator.plant.EcuCalibrationSnapshot.fromMapList(
            mapList = customList,
            platform = EcuPlatform.ME7,
            label = "custom-profile",
            profile = customProfile
        )
        assertEquals(70.0, assertNotNull(customProfileSnap.kfldrl).zAxis[1][1], 1e-6)
        assertEquals(30.0, assertNotNull(customProfileSnap.kfzw).zAxis[1][1], 1e-6)
        assertEquals(0.115, assertNotNull(customProfileSnap.krkte), 1e-6)

        // Explicit Setup slots (bySlot) override even exact profile match
        val slotOverrideSnap = domain.model.simulator.plant.EcuCalibrationSnapshot.fromMapList(
            mapList = customList,
            platform = EcuPlatform.ME7,
            label = "slot-override",
            profile = customProfile,
            selectedMaps = mapOf(
                domain.port.CalibrationMapSlot.KFLDRL.storageKey to data.project.MapAssignment(kfldrlPrimary.first.tableName, kfldrlPrimary.first.tableDescription, "%"),
                domain.port.CalibrationMapSlot.KFZW.storageKey to data.project.MapAssignment(kfzwPrimary.first.tableName, kfzwPrimary.first.tableDescription, "gradKW"),
                domain.port.CalibrationMapSlot.KRKTE.storageKey to data.project.MapAssignment(stockKrkte.first.tableName, stockKrkte.first.tableDescription, "ms/%"),
            )
        )
        assertEquals(95.0, assertNotNull(slotOverrideSnap.kfldrl).zAxis[1][1], 1e-6)
        assertEquals(46.5, assertNotNull(slotOverrideSnap.kfzw).zAxis[1][1], 1e-6)
        assertEquals(0.0835, assertNotNull(slotOverrideSnap.krkte), 1e-6)

        // Profile name-match fallback with drifted unit/description (e.g. ABox "KFZW (16-bit load)" with "deg KW" vs "grad KW")
        // MUST STILL beat bare "KFZW" when the named profile table is physically valid!
        val bareKfzwDeg = def2d("KFZW", "Ignition angle map", "deg KW", 0x11C70) to
            Map3d(rpm, load, arrayOf(arrayOf(5.0, 10.0), arrayOf(12.0, 20.0)))
        val named16KfzwDeg = def2d("KFZW (16-bit load)", "Ignition angle map", "deg KW", 0x11C72) to
            Map3d(rpm, load, arrayOf(arrayOf(8.0, 18.0), arrayOf(22.0, 32.0)))
        val driftedUnitProfile = data.profile.ConfigurationProfile(
            name = "ABox drifted unit",
            mapDefinitions = mapOf("KFZW" to data.profile.MapDefinitionRef("KFZW (16-bit load)", "Ignition angle map", "grad KW"))
        )
        val driftedUnitSnap = domain.model.simulator.plant.EcuCalibrationSnapshot.fromMapList(
            mapList = listOf(bareKfzwDeg, named16KfzwDeg),
            platform = EcuPlatform.ME7,
            label = "abox-drifted-unit",
            profile = driftedUnitProfile
        )
        assertEquals(32.0, assertNotNull(driftedUnitSnap.kfzw).zAxis[1][1], 1e-6, "Profile tableName 'KFZW (16-bit load)' must beat bare 'KFZW' even when unit differs")

        // Loose byProfile fallback when resolve* finds no canonical symbol and map fails strict validity (e.g. flat custom KFZW)
        val looseLdrl = def2d("BOOST_WGDC_LIN", "Drifted desc", "%", 0x2E000) to customLdrl.second
        val looseFlatKfzw = def2d("TIMING_CUSTOM", "Drifted desc", "deg", 0x2E100) to
            Map3d(rpm, load, arrayOf(arrayOf(15.0, 15.0), arrayOf(15.0, 15.0)))
        val looseProfile = data.profile.ConfigurationProfile(
            name = "Drifted ME7",
            mapDefinitions = mapOf(
                "KFLDRL" to data.profile.MapDefinitionRef("BOOST_WGDC_LIN", "Old desc", "%"),
                "KFZW" to data.profile.MapDefinitionRef("TIMING_CUSTOM", "Old desc", "deg"),
            )
        )
        val looseSnap = domain.model.simulator.plant.EcuCalibrationSnapshot.fromMapList(
            mapList = listOf(looseLdrl, looseFlatKfzw),
            platform = EcuPlatform.ME7,
            label = "loose-profile-fallback",
            profile = looseProfile
        )
        assertEquals(70.0, assertNotNull(looseSnap.kfldrl).zAxis[1][1], 1e-6)
        assertEquals(15.0, assertNotNull(looseSnap.kfzw).zAxis[1][1], 1e-6)

        // Intentionally zeroed exact "KFLDRL" (spring-only base tune) MUST beat secondary "KFLDRL_2"
        val exactZeroKfldrl = def2d("KFLDRL", "Zeroed spring-only", "%", 0x1D7AE) to
            Map3d(duty, rpm, arrayOf(arrayOf(0.0, 0.0), arrayOf(0.0, 0.0)))
        val secondaryKfldrl2 = def2d("KFLDRL_2", "Secondary table", "%", 0x1D900) to kfldrlPrimary.second
        assertEquals(
            0x1D7AE,
            assertNotNull(me7Catalog.resolveCanonicalMap("KFLDRL", listOf(exactZeroKfldrl, secondaryKfldrl2))).first.zAxis.address,
            "Intentionally zeroed primary 'KFLDRL' must beat secondary 'KFLDRL_2'"
        )
        val zeroPrimarySnap = domain.model.simulator.plant.EcuCalibrationSnapshot.fromMapList(
            mapList = listOf(exactZeroKfldrl, secondaryKfldrl2),
            platform = EcuPlatform.ME7,
            label = "spring-only-zeroed"
        )
        assertEquals(0.0, assertNotNull(zeroPrimarySnap.kfldrl).zAxis[1][1], 1e-6)
        // Intentionally zeroed primary "[KFLDRL]" or custom-profile KFLDRL (spring-only tune) MUST beat secondary "KFLDRL_2"!
        val bracketedZeroKfldrl = def2d("[KFLDRL] - Map for linearising charge pressure", "KFLDRL", "%", 0x2C152) to
            Map3d(duty, rpm, arrayOf(arrayOf(0.0, 0.0), arrayOf(0.0, 0.0)))
        assertEquals(
            0x2C152,
            assertNotNull(me7Catalog.resolveCanonicalMap("KFLDRL", listOf(bracketedZeroKfldrl, secondaryKfldrl2))).first.zAxis.address,
            "Intentionally zeroed '[KFLDRL]' must beat secondary 'KFLDRL_2'"
        )
        val bracketedZeroSnap = domain.model.simulator.plant.EcuCalibrationSnapshot.fromMapList(
            mapList = listOf(bracketedZeroKfldrl, secondaryKfldrl2),
            platform = EcuPlatform.ME7,
            label = "volvo-spring-only-zeroed"
        )
        assertEquals(0.0, assertNotNull(bracketedZeroSnap.kfldrl).zAxis[1][1], 1e-6)

        val profileZeroKfldrl = def2d("Boost Linearization (KFLDRL)", "Custom spring-only", "%", 0x2C200) to
            Map3d(duty, rpm, arrayOf(arrayOf(0.0, 0.0), arrayOf(0.0, 0.0)))
        val springProfile = data.profile.ConfigurationProfile(
            name = "Custom spring-only",
            mapDefinitions = mapOf("KFLDRL" to data.profile.MapDefinitionRef("Boost Linearization (KFLDRL)", "Custom spring-only", "%"))
        )
        val kfldrl1x2Profile = TableDefinition("KFLDRL", "1x2", null, null, AxisDefinition("z", 0x02, 0x106, 2, 16, 1, 2, "%", "X", "X", emptyList())) to
            Map3d(arrayOf(20.0, 80.0), emptyArray(), arrayOf(arrayOf(20.0, 80.0)))
        val exactErased100Kfldrl = def2d("KFLDRL", "Erased 0xFF", "%", 0xE8601) to
            Map3d(duty, rpm, arrayOf(arrayOf(100.0, 100.0), arrayOf(100.0, 100.0)))
        val profileZeroSnap = domain.model.simulator.plant.EcuCalibrationSnapshot.fromMapList(
            mapList = listOf(profileZeroKfldrl, secondaryKfldrl2, kfldrlPatchUnpatched, kfldrl1x2Profile, kfldrlAdvValid, kfzw2, exactErased100Kfldrl),
            platform = EcuPlatform.ME7,
            label = "profile-spring-only-zeroed",
            profile = springProfile
        )
        assertEquals(0.0, assertNotNull(profileZeroSnap.kfldrl).zAxis[1][1], 1e-6)

        // Custom-profile inclusive <= 1.0% boundary is preserved over secondary KFLDRL_2, while constant > 1.0%
        // (e.g. 100% erased NOR flash or flat 5%) is rejected by maxVal > 1.0 even when only secondary KFLDRL_2 exists
        val profileOnePctKfldrl = def2d("Boost Linearization (KFLDRL)", "Custom spring-only", "%", 0x2C202) to
            Map3d(duty, rpm, arrayOf(arrayOf(1.0, 1.0), arrayOf(1.0, 1.0)))
        val onePctProfileSnap = domain.model.simulator.plant.EcuCalibrationSnapshot.fromMapList(
            mapList = listOf(profileOnePctKfldrl, secondaryKfldrl2),
            platform = EcuPlatform.ME7,
            label = "profile-const-1pct-preserved",
            profile = springProfile
        )
        assertEquals(1.0, assertNotNull(onePctProfileSnap.kfldrl).zAxis[1][1], 1e-6)

        // Unsigned erased NOR flash >= 99.5% (exact 99.5% boundary, 8-bit 0xFF 99.609375%, 16-bit 0xFFFF 99.9985%, 100.0%)
        // is rejected even on custom profiles, while valid non-erased fixed-duty < 99.5% (e.g. 99.4% or 50.0%) is preserved!
        for (erasedVal in listOf(99.5, 99.609375, 99.9985, 100.0)) {
            val profileErasedKfldrl = def2d("Boost Linearization (KFLDRL)", "Custom spring-only", "%", 0x2C204) to
                Map3d(duty, rpm, arrayOf(arrayOf(erasedVal, erasedVal), arrayOf(erasedVal, erasedVal)))
            val erasedProfileSnap = domain.model.simulator.plant.EcuCalibrationSnapshot.fromMapList(
                mapList = listOf(profileErasedKfldrl, secondaryKfldrl2),
                platform = EcuPlatform.ME7,
                label = "profile-erased-rejected",
                profile = springProfile
            )
            assertEquals(95.0, assertNotNull(erasedProfileSnap.kfldrl).zAxis[1][1], 1e-6)
        }
        val profileNonErased994 = def2d("Boost Linearization (KFLDRL)", "Custom spring-only", "%", 0x2C205) to
            Map3d(duty, rpm, arrayOf(arrayOf(99.4, 99.4), arrayOf(99.4, 99.4)))
        val nonErased994Snap = domain.model.simulator.plant.EcuCalibrationSnapshot.fromMapList(
            mapList = listOf(profileNonErased994, secondaryKfldrl2),
            platform = EcuPlatform.ME7,
            label = "profile-const-99-4-preserved",
            profile = springProfile
        )
        assertEquals(99.4, assertNotNull(nonErased994Snap.kfldrl).zAxis[1][1], 1e-6)

        // Canonical & snapshot KFLDRL: erased >=99.5% (99.5%, 8-bit 0xFF 99.609375%, 16-bit 0xFFFF 99.9985%, 100.0%)
        // AND signed-erased <0% (0xFFFF -0.005%, 0xFF -0.5%) "KFLDRL" must yield to calibrated "KFLDRL_2" AND to zeroed
        // "[KFLDRL]" and return null when sole table, while inclusive 0.0%..1.0% & fixed-duty primary "KFLDRL" beat "KFLDRL_2"
        val exactErased995Kfldrl = def2d("KFLDRL", "Erased 99.5% boundary", "%", 0xE8605) to
            Map3d(duty, rpm, arrayOf(arrayOf(99.5, 99.5), arrayOf(99.5, 99.5)))
        val exactErased8BitFfKfldrl = def2d("KFLDRL", "Erased 8-bit 0xFF", "%", 0xE8606) to
            Map3d(duty, rpm, arrayOf(arrayOf(99.609375, 99.609375), arrayOf(99.609375, 99.609375)))
        val exactSignedErased16Kfldrl = def2d("KFLDRL", "Signed erased 0xFFFF", "%", 0xE8603) to
            Map3d(duty, rpm, arrayOf(arrayOf(-0.005, -0.005), arrayOf(-0.005, -0.005)))
        val exactSignedErased8Kfldrl = def2d("KFLDRL", "Signed erased 0xFF", "%", 0xE8604) to
            Map3d(duty, rpm, arrayOf(arrayOf(-0.5, -0.5), arrayOf(-0.5, -0.5)))
        for (erasedShadow in listOf(
            exactErased995Kfldrl,
            exactErased8BitFfKfldrl,
            exactErased100Kfldrl,
            exactSignedErased16Kfldrl,
            exactSignedErased8Kfldrl,
        )) {
            assertEquals(
                0x1D900,
                assertNotNull(me7Catalog.resolveCanonicalMap("KFLDRL", listOf(erasedShadow, secondaryKfldrl2))).first.zAxis.address,
                "Erased '${erasedShadow.first.tableDescription}' 'KFLDRL' must yield to calibrated secondary 'KFLDRL_2'"
            )
            assertEquals(
                0x2C152,
                assertNotNull(me7Catalog.resolveCanonicalMap("KFLDRL", listOf(erasedShadow, bracketedZeroKfldrl))).first.zAxis.address,
                "Erased '${erasedShadow.first.tableDescription}' 'KFLDRL' must yield to genuinely zeroed spring-only '[KFLDRL]'"
            )
            for (useDefaultProfile in listOf(false, true)) {
                val erasedVsSecondarySnap = if (useDefaultProfile) {
                    domain.model.simulator.plant.EcuCalibrationSnapshot.fromMapList(
                        mapList = listOf(erasedShadow, secondaryKfldrl2),
                        platform = EcuPlatform.ME7,
                        label = "erased-vs-secondary-default"
                    )
                } else {
                    domain.model.simulator.plant.EcuCalibrationSnapshot.fromMapList(
                        mapList = listOf(erasedShadow, secondaryKfldrl2),
                        platform = EcuPlatform.ME7,
                        label = "erased-vs-secondary-null",
                        profile = null
                    )
                }
                assertEquals(95.0, assertNotNull(erasedVsSecondarySnap.kfldrl).zAxis[1][1], 1e-6)

                val erasedVsZeroedSnap = if (useDefaultProfile) {
                    domain.model.simulator.plant.EcuCalibrationSnapshot.fromMapList(
                        mapList = listOf(erasedShadow, bracketedZeroKfldrl),
                        platform = EcuPlatform.ME7,
                        label = "erased-vs-zeroed-default"
                    )
                } else {
                    domain.model.simulator.plant.EcuCalibrationSnapshot.fromMapList(
                        mapList = listOf(erasedShadow, bracketedZeroKfldrl),
                        platform = EcuPlatform.ME7,
                        label = "erased-vs-zeroed-null",
                        profile = null
                    )
                }
                assertEquals(0.0, assertNotNull(erasedVsZeroedSnap.kfldrl).zAxis[1][1], 1e-6)

                val soleErasedSnap = if (useDefaultProfile) {
                    domain.model.simulator.plant.EcuCalibrationSnapshot.fromMapList(
                        mapList = listOf(erasedShadow),
                        platform = EcuPlatform.ME7,
                        label = "sole-erased-default"
                    )
                } else {
                    domain.model.simulator.plant.EcuCalibrationSnapshot.fromMapList(
                        mapList = listOf(erasedShadow),
                        platform = EcuPlatform.ME7,
                        label = "sole-erased-null",
                        profile = null
                    )
                }
                assertNull(soleErasedSnap.kfldrl, "Sole erased KFLDRL (${erasedShadow.first.tableDescription}) must not saturate snapshot")
            }
        }
        val exactOnePctKfldrl = def2d("KFLDRL", "1% spring-only boundary", "%", 0x1D7AF) to
            Map3d(duty, rpm, arrayOf(arrayOf(1.0, 1.0), arrayOf(1.0, 1.0)))
        assertEquals(
            0x1D7AF,
            assertNotNull(me7Catalog.resolveCanonicalMap("KFLDRL", listOf(exactOnePctKfldrl, secondaryKfldrl2))).first.zAxis.address,
            "Inclusive 1.0% primary 'KFLDRL' must beat secondary 'KFLDRL_2'"
        )
        val onePctSnap = domain.model.simulator.plant.EcuCalibrationSnapshot.fromMapList(
            mapList = listOf(exactOnePctKfldrl, secondaryKfldrl2),
            platform = EcuPlatform.ME7,
            label = "exact-1pct-vs-secondary"
        )
        assertEquals(1.0, assertNotNull(onePctSnap.kfldrl).zAxis[1][1], 1e-6)
        assertNull(
            me7Catalog.resolveCanonicalMap("KFLDRL", listOf(exactErased100Kfldrl)),
            "Sole erased 100% 'KFLDRL' must return null from canonical lookup rather than leaking erased flash"
        )

        // Exact "KFLDRL" zeroed (0x00) or erased (0xFF -> 100%) shadow yields to calibrated "[KFLDRL]" or calibrated "KFLDRL"
        // in BOTH canonical resolution AND EcuCalibrationSnapshot with default MBox profile!
        for (constShadow in listOf(exactZeroKfldrl, exactErased100Kfldrl)) {
            assertEquals(
                0x2C152,
                assertNotNull(me7Catalog.resolveCanonicalMap("KFLDRL", listOf(constShadow, kfldrlPrimary))).first.zAxis.address
            )
            val shadowVsBracketedSnap = domain.model.simulator.plant.EcuCalibrationSnapshot.fromMapList(
                mapList = listOf(constShadow, kfldrlPrimary),
                platform = EcuPlatform.ME7,
                label = "const-shadow-vs-bracketed"
            )
            assertEquals(95.0, assertNotNull(shadowVsBracketedSnap.kfldrl).zAxis[1][1], 1e-6)
        }
        val exactCalibratedKfldrl = def2d("KFLDRL", "OEM calibrated", "%", 0x1D7B0) to kfldrlPrimary.second
        assertEquals(
            0x1D7B0,
            assertNotNull(me7Catalog.resolveCanonicalMap("KFLDRL", listOf(exactZeroKfldrl, exactCalibratedKfldrl))).first.zAxis.address
        )
        val zeroShadowSnap = domain.model.simulator.plant.EcuCalibrationSnapshot.fromMapList(
            mapList = listOf(exactZeroKfldrl, exactCalibratedKfldrl),
            platform = EcuPlatform.ME7,
            label = "exact-zero-shadow-vs-calibrated"
        )
        assertEquals(95.0, assertNotNull(zeroShadowSnap.kfldrl).zAxis[1][1], 1e-6)

        // Profile pointing to - ADV KFLDRL, - ADV KFZW, erased flat (-0.75°) KFZW, or 1D (1x2) KFLDRL/KFZW is rejected in favor of calibrated 2D primaries
        val exactFlatKfzw = def2d("KFZW", "Erased flash", "gradKW", 0xE8000) to
            Map3d(rpm, load, arrayOf(arrayOf(-0.75, -0.75), arrayOf(-0.75, -0.75)))
        val advProfile = data.profile.ConfigurationProfile(
            name = "ADV shadow profile",
            mapDefinitions = mapOf(
                "KFLDRL" to data.profile.MapDefinitionRef("KFLDRL - Sport - ADV", "KFLDRL", "%"),
                "KFZW" to data.profile.MapDefinitionRef("KFZW - Sport - ADV", "KFZW", "gradKW"),
            )
        )
        val advProfileSnap = domain.model.simulator.plant.EcuCalibrationSnapshot.fromMapList(
            mapList = listOf(kfldrlAdvValid, kfldrlPrimary, kfzwAdvValid, kfzwPrimary),
            platform = EcuPlatform.ME7,
            label = "adv-profile-rejected",
            profile = advProfile
        )
        assertEquals(95.0, assertNotNull(advProfileSnap.kfldrl).zAxis[1][1], 1e-6)
        assertEquals(46.5, assertNotNull(advProfileSnap.kfzw).zAxis[1][1], 1e-6)

        val flatKfzwSnap = domain.model.simulator.plant.EcuCalibrationSnapshot.fromMapList(
            mapList = listOf(exactFlatKfzw, kfzwPrimary),
            platform = EcuPlatform.ME7,
            label = "flat-kfzw-profile-rejected"
        )
        assertEquals(46.5, assertNotNull(flatKfzwSnap.kfzw).zAxis[1][1], 1e-6)

        val kfzw1x2Profile = TableDefinition("KFZW", "1x2", null, null, AxisDefinition("z", 0x02, 0x10C, 2, 16, 1, 2, "deg", "X", "X", emptyList())) to
            Map3d(arrayOf(2000.0, 5000.0), emptyArray(), arrayOf(arrayOf(10.0, 25.0)))
        val non2dProfileSnap = domain.model.simulator.plant.EcuCalibrationSnapshot.fromMapList(
            mapList = listOf(kfldrl1x2Profile, kfldrlPrimary, kfzw1x2Profile, kfzwPrimary),
            platform = EcuPlatform.ME7,
            label = "1d-profile-rejected"
        )
        assertEquals(2, assertNotNull(non2dProfileSnap.kfldrl).zAxis.size)
        assertEquals(95.0, assertNotNull(non2dProfileSnap.kfldrl).zAxis[1][1], 1e-6)
        assertEquals(2, assertNotNull(non2dProfileSnap.kfzw).zAxis.size)
        assertEquals(46.5, assertNotNull(non2dProfileSnap.kfzw).zAxis[1][1], 1e-6)

        // Erased NOR flash (0xFF -> -0.75° flat KFZW) and zeroed flash (0x00 -> 0.0% flat KFLDRL)
        // at %MapSwitching addresses must yield to calibrated non-constant OEM tables
        val kfldrlZeroShadow = def2d("KFLDRL - Map for linearising charge pressure", "KFLDRL", "%", 0xE8600) to
            Map3d(duty, rpm, arrayOf(arrayOf(0.0, 0.0), arrayOf(0.0, 0.0)))
        val kfzwErasedShadow = def2d("KFZW - Target ignition angle", "-", "gradKW", 0xE8000) to
            Map3d(rpm, load, arrayOf(arrayOf(-0.75, -0.75), arrayOf(-0.75, -0.75)))
        assertEquals(
            0x2C152,
            assertNotNull(me7Catalog.resolveCanonicalMap("KFLDRL", listOf(kfldrlZeroShadow, kfldrlPrimary))).first.zAxis.address,
            "Zeroed 0x00 %MapSwitching KFLDRL shadow must yield to calibrated [KFLDRL]"
        )
        assertEquals(
            0x1322E,
            assertNotNull(me7Catalog.resolveCanonicalMap("KFZW", listOf(kfzwErasedShadow, kfzwPrimary))).first.zAxis.address,
            "Erased 0xFF (-0.75°) %MapSwitching KFZW shadow must yield to calibrated [KFZW]"
        )
        // Single intentionally zeroed KFLDRL (spring-only tune) still resolves via calibrated.ifEmpty fallback
        assertEquals(
            0xE8600,
            assertNotNull(me7Catalog.resolveCanonicalMap("KFLDRL", listOf(kfldrlZeroShadow))).first.zAxis.address
        )

        // All alternate map-switch naming patterns, independent min/max bounds, exact tie-breakers, and fallbacks
        // Each decoy is tested against NON-EXACT [KFLDRL] / [KFZW] first so exact-title tie-breaking cannot mask filters!
        val kfldrlParenAdv = def2d("KFLDRL (ADV)", "KFLDRL", "%", 0xE8741) to kfldrlPrimary.second
        val kfldrlMapMove = def2d("KFLDRL Map Move", "-", "-", 0xDD708) to kfldrlPrimary.second
        val kfldrlMapPage = def2d("KFLDRL Map Page", "-", "-", 0xDD70E) to kfldrlPrimary.second
        val kfzwSubCall = def2d("KFZW Sub Call", "-", "-", 0x51C7E) to kfzwPrimary.second
        val kfldrlNegInvalid = def2d("KFLDRL Neg", "KFLDRL", "%", 0xE8745) to
            Map3d(duty, rpm, arrayOf(arrayOf(-20.0, 50.0), arrayOf(10.0, 80.0)))
        val kfzwHighOnlyInvalid = def2d("KFZW High", "KFZW", "deg", 0xE8010) to
            Map3d(rpm, load, arrayOf(arrayOf(5.0, 25.0), arrayOf(35.0, 85.0))) // min >= -35, max > 70
        val kfzwLowOnlyInvalid = def2d("KFZW Low", "KFZW", "deg", 0xE8020) to
            Map3d(rpm, load, arrayOf(arrayOf(-60.0, 10.0), arrayOf(5.0, 25.0))) // max <= 70, min < -35
        val kfzwAxisView = def2d("KFZW Axis", "x axis", "1/min", 0xE8030) to
            Map3d(rpm, load, arrayOf(arrayOf(10.0, 20.0), arrayOf(25.0, 35.0)))
        val kfldrlExact = def2d("KFLDRL", "Exact", "%", 0x1D7AE) to kfldrlPrimary.second
        val kfzwExact = def2d("KFZW", "Exact", "deg", 0x11C72) to kfzwPrimary.second
        val kfldrl1d = TableDefinition("KFLDRL", "1D", null, null, AxisDefinition("z", 0x02, 0x100, 1, 16, 1, 1, "%", "X", "X", emptyList())) to
            Map3d(emptyArray(), emptyArray(), arrayOf(arrayOf(50.0)))
        val kfldrl2x1 = TableDefinition("KFLDRL", "2x1", null, null, AxisDefinition("z", 0x02, 0x104, 2, 16, 2, 1, "%", "X", "X", emptyList())) to
            Map3d(emptyArray(), arrayOf(2000.0, 5000.0), arrayOf(arrayOf(20.0), arrayOf(80.0)))
        val kfldrl1x2 = TableDefinition("KFLDRL", "1x2", null, null, AxisDefinition("z", 0x02, 0x106, 2, 16, 1, 2, "%", "X", "X", emptyList())) to
            Map3d(arrayOf(20.0, 80.0), emptyArray(), arrayOf(arrayOf(20.0, 80.0)))
        val kfzw2x1 = TableDefinition("KFZW", "2x1", null, null, AxisDefinition("z", 0x02, 0x108, 2, 16, 2, 1, "deg", "X", "X", emptyList())) to
            Map3d(emptyArray(), arrayOf(2000.0, 5000.0), arrayOf(arrayOf(10.0), arrayOf(25.0)))
        val kfzw1x2 = TableDefinition("KFZW", "1x2", null, null, AxisDefinition("z", 0x02, 0x10C, 2, 16, 1, 2, "deg", "X", "X", emptyList())) to
            Map3d(arrayOf(2000.0, 5000.0), emptyArray(), arrayOf(arrayOf(10.0, 25.0)))

        for (decoy in listOf(kfldrl1d, kfldrl2x1, kfldrl1x2, kfldrlParenAdv, kfldrlMapMove, kfldrlMapPage, kfldrlNegInvalid)) {
            assertEquals(
                0x2C152,
                assertNotNull(me7Catalog.resolveCanonicalMap("KFLDRL", listOf(decoy, kfldrlPrimary))).first.zAxis.address,
                "[KFLDRL] must beat decoy '${decoy.first.tableName}' without exact-title tie-breaking"
            )
        }
        for (decoy in listOf(kfzw2x1, kfzw1x2, kfzwSubCall, kfzwHighOnlyInvalid, kfzwLowOnlyInvalid, kfzwAxisView)) {
            assertEquals(
                0x1322E,
                assertNotNull(me7Catalog.resolveCanonicalMap("KFZW", listOf(decoy, kfzwPrimary))).first.zAxis.address,
                "[KFZW] must beat decoy '${decoy.first.tableName}' without exact-title tie-breaking"
            )
        }
        assertNull(me7Catalog.resolveCanonicalMap("KFLDRL", emptyList()))
        assertNull(me7Catalog.resolveCanonicalMap("KFZW", emptyList()))
        assertNull(me7Catalog.resolveCanonicalMap("KFZW", listOf(kfzwAxisView)))

        // Exact title wins when both bracketed and exact valid calibrated tables exist
        assertEquals(
            0x1D7AE,
            assertNotNull(me7Catalog.resolveCanonicalMap("KFLDRL", listOf(kfldrlPrimary, kfldrlExact))).first.zAxis.address
        )
        assertEquals(
            0x11C72,
            assertNotNull(me7Catalog.resolveCanonicalMap("KFZW", listOf(kfzwPrimary, kfzwExact))).first.zAxis.address
        )

        // Sole valid secondary KFLDRL_2 still resolves; sole invalid - ADV, 1D, or out-of-range KFLDRL returns null (never leaks unpatched flash)
        assertEquals(0x1D900, assertNotNull(me7Catalog.resolveCanonicalMap("KFLDRL", listOf(secondaryKfldrl2))).first.zAxis.address)
        assertNull(me7Catalog.resolveCanonicalMap("KFLDRL", listOf(kfldrlParenAdv)))
        assertNull(me7Catalog.resolveCanonicalMap("KFLDRL", listOf(kfldrlNegInvalid)))
        assertNull(me7Catalog.resolveCanonicalMap("KFLDRL", listOf(kfldrl1x2)))

        // KFLDRL(0-100%) and description-only "KFLDRL" beat out-of-range KFLDRL - ADV in both canonical and snapshot lookup;
        // axis/pointer table with desc="KFLDRL" is rejected by matchesSymbolOrExactDescription!
        val kfldrlAxisDesc = def2d("Axis: N75", "KFLDRL", "%", 0x2C2F0) to
            Map3d(duty, rpm, arrayOf(arrayOf(10.0, 20.0), arrayOf(30.0, 40.0)))
        assertEquals(0x2C152, assertNotNull(me7Catalog.resolveCanonicalMap("KFLDRL", listOf(kfldrlAxisDesc, kfldrlPrimary))).first.zAxis.address)

        val kfldrlParenTitle = def2d("KFLDRL(0-100%)", "Linearization", "%", 0x2C300) to kfldrlPrimary.second
        val kfldrlDescOnly = def2d("Boost linearization", "KFLDRL", "%", 0x2C310) to kfldrlPrimary.second
        for (validLdrl in listOf(kfldrlParenTitle, kfldrlDescOnly)) {
            assertEquals(
                validLdrl.first.zAxis.address,
                assertNotNull(me7Catalog.resolveCanonicalMap("KFLDRL", listOf(kfldrlAdvUnpatched, validLdrl))).first.zAxis.address
            )
            val snapValid = domain.model.simulator.plant.EcuCalibrationSnapshot.fromMapList(
                mapList = listOf(kfldrlAdvUnpatched, validLdrl),
                platform = EcuPlatform.ME7,
                label = "kfldrl-alt-naming"
            )
            assertEquals(95.0, assertNotNull(snapValid.kfldrl).zAxis[1][1], 1e-6)
        }
        // Snapshot never lets an out-of-range, erased-100%, signed-erased, OR - ADV KFLDRL (exact OR non-exact!)
        // shadow valid non-prefix fallback maps (skipping axis views & unrelated 2D tables), and returns null if no valid KFLDRL exists
        val kfldrlContainsValid = def2d("Main KFLDRL Linearization", "WGDC", "%", 0x2C320) to kfldrlPrimary.second
        val kfldrlAxisName = def2d("Axis: KFLDRL", "x axis", "%", 0x2C2F1) to
            Map3d(duty, rpm, arrayOf(arrayOf(10.0, 20.0), arrayOf(30.0, 40.0)))
        val kfldrlErased100Shadow = def2d("KFLDRL - Map for linearising charge pressure", "KFLDRL", "%", 0xE8602) to
            Map3d(duty, rpm, arrayOf(arrayOf(100.0, 100.0), arrayOf(100.0, 100.0)))
        for (shadow in listOf(
            kfldrlAdvUnpatched,
            kfldrlAdvValid,
            kfldrlPatchUnpatched,
            kfldrlNegInvalid,
            kfldrlErased100Shadow,
            exactTitleShadowLdrl,
            exactErased100Kfldrl,
            exactSignedErased16Kfldrl,
        )) {
            for (useDefaultProfile in listOf(false, true)) {
                val snapFallbackLdrl = if (useDefaultProfile) {
                    domain.model.simulator.plant.EcuCalibrationSnapshot.fromMapList(
                        mapList = listOf(shadow, kfzw2, kfldrlAxisName, kfldrlContainsValid),
                        platform = EcuPlatform.ME7,
                        label = "kfldrl-no-invalid-shadow-default"
                    )
                } else {
                    domain.model.simulator.plant.EcuCalibrationSnapshot.fromMapList(
                        mapList = listOf(shadow, kfzw2, kfldrlAxisName, kfldrlContainsValid),
                        platform = EcuPlatform.ME7,
                        label = "kfldrl-no-invalid-shadow-null",
                        profile = null
                    )
                }
                assertEquals(95.0, assertNotNull(snapFallbackLdrl.kfldrl).zAxis[1][1], 1e-6)
            }
        }
        assertNull(
            domain.model.simulator.plant.EcuCalibrationSnapshot.fromMapList(
                mapList = listOf(exactTitleShadowLdrl),
                platform = EcuPlatform.ME7,
                label = "sole-unpatched-kfldrl-null"
            ).kfldrl
        )
        assertNull(
            domain.model.simulator.plant.EcuCalibrationSnapshot.fromMapList(
                mapList = listOf(kfldrl1x2Profile),
                platform = EcuPlatform.ME7,
                label = "sole-1d-kfldrl-null"
            ).kfldrl
        )
        assertNull(
            domain.model.simulator.plant.EcuCalibrationSnapshot.fromMapList(
                mapList = listOf(kfldrlAdvValid),
                platform = EcuPlatform.ME7,
                label = "sole-adv-kfldrl-null",
                profile = advProfile
            ).kfldrl
        )
        // Description-identified ME7 KFLDRL (multi-word description containing "KFLDRL") resolves in snapshot,
        // while sibling KFL* tables mentioning KFLDRL in description (e.g. KFLDIMX) are excluded;
        // non-erased fixed-duty (50%) KFLDRL resolves when no calibrated KFLDRL exists (both default profile and profile=null)
        val kfldimxMentioningKfldrl = def2d("KFLDIMX", "Max I-reg input to KFLDRL", "%", 0x2C322) to
            Map3d(duty, rpm, arrayOf(arrayOf(10.0, 40.0), arrayOf(20.0, 60.0)))
        val kfldrlDescContainsValid = def2d("KF to linearize boost pressure = fTV", "KFLDRL ldtvr_w(%) vs nmot_w(1/min) = %", "%", 0x2C324) to kfldrlPrimary.second
        val descContainsLdrlSnap = domain.model.simulator.plant.EcuCalibrationSnapshot.fromMapList(
            mapList = listOf(exactErased100Kfldrl, kfzw2, kfldrlAxisName, kfldimxMentioningKfldrl, kfldrlDescContainsValid),
            platform = EcuPlatform.ME7,
            label = "kfldrl-desc-contains-valid"
        )
        assertEquals(95.0, assertNotNull(descContainsLdrlSnap.kfldrl).zAxis[1][1], 1e-6)
        assertNull(me7Catalog.resolveCanonicalMap("KFLDRL", listOf(kfldimxMentioningKfldrl)))
        // Canonical KFLDRL also skips - ADV / out-of-range in favor of valid non-prefix "Main KFLDRL Linearization",
        // while canonical "KFLDRL(0-100%)" (startsWith("$symbol(")) and exact-description "KFLDRL" beat earlier non-prefix fallback!
        assertEquals(
            0x2C320,
            assertNotNull(me7Catalog.resolveCanonicalMap("KFLDRL", listOf(kfldrlAdvUnpatched, kfldrlContainsValid))).first.zAxis.address
        )
        assertEquals(
            0x2C300,
            assertNotNull(me7Catalog.resolveCanonicalMap("KFLDRL", listOf(kfldrlContainsValid, kfldrlParenTitle))).first.zAxis.address,
            "Canonical 'KFLDRL(0-100%)' must beat earlier non-prefix 'Main KFLDRL Linearization'"
        )
        assertEquals(
            0x2C310,
            assertNotNull(me7Catalog.resolveCanonicalMap("KFLDRL", listOf(kfldrlContainsValid, kfldrlDescOnly))).first.zAxis.address,
            "Canonical exact-description 'KFLDRL' must beat earlier non-prefix 'Main KFLDRL Linearization'"
        )
        val exactFixed50Kfldrl = def2d("KFLDRL", "Fixed 50% duty dyno test", "%", 0x1D7B2) to
            Map3d(duty, rpm, arrayOf(arrayOf(50.0, 50.0), arrayOf(50.0, 50.0)))
        val bracketedFixed50Kfldrl = def2d("KFLDRL (Main)", "Fixed 50% duty main", "%", 0x1D7B4) to
            Map3d(duty, rpm, arrayOf(arrayOf(50.0, 50.0), arrayOf(50.0, 50.0)))
        val descNonPrefixFixed50Kfldrl = def2d("Boost Linearization (KFLDRL)", "Map for linearization of boost pressure", "%", 0x1D7B5) to
            Map3d(duty, rpm, arrayOf(arrayOf(50.0, 50.0), arrayOf(50.0, 50.0)))
        val otherFlat50 = def2d("OTHER_BOOST", "Unrelated 50%", "%", 0x1D7B6) to
            Map3d(duty, rpm, arrayOf(arrayOf(50.0, 50.0), arrayOf(50.0, 50.0)))
        for (useDefaultProfile in listOf(false, true)) {
            val fixed50Snap = if (useDefaultProfile) {
                domain.model.simulator.plant.EcuCalibrationSnapshot.fromMapList(
                    mapList = listOf(otherFlat50, exactFixed50Kfldrl),
                    platform = EcuPlatform.ME7,
                    label = "kfldrl-fixed-50-default"
                )
            } else {
                domain.model.simulator.plant.EcuCalibrationSnapshot.fromMapList(
                    mapList = listOf(otherFlat50, exactFixed50Kfldrl),
                    platform = EcuPlatform.ME7,
                    label = "kfldrl-fixed-50-null",
                    profile = null
                )
            }
            assertEquals(50.0, assertNotNull(fixed50Snap.kfldrl).zAxis[1][1], 1e-6)
        }
        // Fixed-duty 50% primary KFLDRL must beat secondary KFLDRL_2, blank 0% MapSwitching shadow, AND desc-matched non-canonical tables;
        // sole non-prefix "Boost Linearization (KFLDRL)" at 50% must also resolve (never dropped to null)!
        for (competitor in listOf(secondaryKfldrl2, kfldrlZeroShadow, kfldrlDescContainsValid)) {
            assertEquals(
                0x1D7B2,
                assertNotNull(me7Catalog.resolveCanonicalMap("KFLDRL", listOf(competitor, exactFixed50Kfldrl))).first.zAxis.address,
                "Fixed-duty 50% primary 'KFLDRL' must beat '${competitor.first.tableName}'"
            )
            for (useDefaultProfile in listOf(false, true)) {
                val fixedVsCompSnap = if (useDefaultProfile) {
                    domain.model.simulator.plant.EcuCalibrationSnapshot.fromMapList(
                        mapList = listOf(competitor, exactFixed50Kfldrl),
                        platform = EcuPlatform.ME7,
                        label = "kfldrl-fixed-50-beats-comp-default"
                    )
                } else {
                    domain.model.simulator.plant.EcuCalibrationSnapshot.fromMapList(
                        mapList = listOf(competitor, exactFixed50Kfldrl),
                        platform = EcuPlatform.ME7,
                        label = "kfldrl-fixed-50-beats-comp-null",
                        profile = null
                    )
                }
                assertEquals(50.0, assertNotNull(fixedVsCompSnap.kfldrl).zAxis[1][1], 1e-6)
            }
        }
        assertEquals(
            0x1D7B5,
            assertNotNull(me7Catalog.resolveCanonicalMap("KFLDRL", listOf(descNonPrefixFixed50Kfldrl))).first.zAxis.address,
            "Sole non-prefix fixed-duty 'Boost Linearization (KFLDRL)' must resolve"
        )
        assertEquals(
            50.0,
            assertNotNull(
                domain.model.simulator.plant.EcuCalibrationSnapshot.fromMapList(
                    mapList = listOf(descNonPrefixFixed50Kfldrl),
                    platform = EcuPlatform.ME7,
                    label = "kfldrl-non-prefix-fixed-50",
                    profile = null
                ).kfldrl
            ).zAxis[1][1],
            1e-6
        )
        // Non-exact blank 0%/1.0% shadows vs fixed-duty 1.1%/50% ("KFLDRL (Main)"): pins maxVal > 1.0 boundary without exact-title masking;
        // also pins KFLDRL_WORD_REGEX lookbehind/lookahead so XKFLDRL / KFLDRL2 / KFLDRL_ALT never match validFallback!
        val bracketedOnePctKfldrl = def2d("KFLDRL (1pct)", "1% boundary", "%", 0x1D7B7) to
            Map3d(duty, rpm, arrayOf(arrayOf(1.0, 1.0), arrayOf(1.0, 1.0)))
        val bracketedOnePointOneKfldrl = def2d("KFLDRL (1.1pct)", "1.1% fixed duty", "%", 0x1D7B8) to
            Map3d(duty, rpm, arrayOf(arrayOf(1.1, 1.1), arrayOf(1.1, 1.1)))
        assertEquals(
            0x1D7B4,
            assertNotNull(me7Catalog.resolveCanonicalMap("KFLDRL", listOf(kfldrlZeroShadow, bracketedFixed50Kfldrl))).first.zAxis.address,
            "Fixed-duty 50% 'KFLDRL (Main)' must beat earlier blank 0% MapSwitching shadow without exact-title tie-breaking"
        )
        assertEquals(
            0x1D7B8,
            assertNotNull(me7Catalog.resolveCanonicalMap("KFLDRL", listOf(bracketedOnePctKfldrl, bracketedOnePointOneKfldrl))).first.zAxis.address,
            "Fixed-duty 1.1% (> 1.0%) must beat earlier 1.0% spring-only shadow"
        )
        assertEquals(
            0xE8600,
            assertNotNull(me7Catalog.resolveCanonicalMap("KFLDRL", listOf(kfldrlZeroShadow, bracketedOnePctKfldrl))).first.zAxis.address,
            "1.0% (not > 1.0%) must NOT outrank earlier 0.0% shadow via > 1.0 preference"
        )
        val kfldrlWordDecoys = listOf(
            def2d("Alt boost", "KFLDRL2 ldtvr_w", "%", 0x2C330) to kfldrlPrimary.second,
            def2d("Alt boost 2", "KFLDRL_ALT ldtvr_w", "%", 0x2C331) to kfldrlPrimary.second,
            def2d("Alt KFLDRL2", "boost", "%", 0x2C332) to kfldrlPrimary.second,
            def2d("Boost KFLDRL_ALT", "boost", "%", 0x2C342) to kfldrlPrimary.second,
            def2d("XKFLDRL", "boost", "%", 0x2C333) to kfldrlPrimary.second,
            def2d("Duty ALT_KFLDRL", "boost", "%", 0x2C33F) to kfldrlPrimary.second,
            def2d("Alt boost 3", "XKFLDRL map", "%", 0x2C334) to kfldrlPrimary.second,
            def2d("KFLDRL2", "KFLDRL", "%", 0x2C343) to kfldrlPrimary.second,
            def2d("KFLDRL2", "KFLDRL - secondary", "%", 0x2C344) to kfldrlPrimary.second,
            def2d("[KFLDIMX] LDR I-Regulator limit", "I-term limit feeding KFLDRL", "%", 0x2C335) to kfldrlPrimary.second,
            def2d("KFMIOP", "Optimal torque map (feeds KFLDRL path)", "%", 0x2C337) to kfldrlPrimary.second,
            def2d("KFWDKMSN", "Throttle plate map (unrelated to KFLDRL)", "%", 0x2C338) to kfldrlPrimary.second,
            def2d("KFPBRK", "Combustion chamber factor (see KFLDRL)", "-", 0x2C339) to Map3d(duty, rpm, arrayOf(arrayOf(0.8, 1.0), arrayOf(0.9, 1.2))),
            def2d("LDR Duty Limit", "I-term limit feeding KFLDRL", "%", 0x2C336) to
                Map3d(duty, rpm, arrayOf(arrayOf(10.0, 40.0), arrayOf(20.0, 60.0))),
            def2d("KFLDRL", "Erased float NaN", "%", 0x2C345) to
                Map3d(duty, rpm, arrayOf(arrayOf(Double.NaN, Double.NaN), arrayOf(Double.NaN, Double.NaN))),
        )
        assertEquals(
            0x2C324,
            assertNotNull(me7Catalog.resolveCanonicalMap("KFLDRL", kfldrlWordDecoys + kfldrlDescContainsValid)).first.zAxis.address
        )
        assertNull(me7Catalog.resolveCanonicalMap("KFLDRL", kfldrlWordDecoys))
        assertNull(
            domain.model.simulator.plant.EcuCalibrationSnapshot.fromMapList(
                mapList = kfldrlWordDecoys,
                platform = EcuPlatform.ME7,
                label = "kfldrl-foreign-bosch-desc-decoy-null",
                profile = null
            ).kfldrl
        )
        // KFLDRL2 with exact description "KFLDRL" must NEVER suppress a valid 0.0% spring-only profile, while a
        // real calibrated exact-description "KFLDRL" table ("Boost linearization") MUST override a 0.0% shadow!
        val kfldrl2ExactDesc = def2d("KFLDRL2", "KFLDRL", "%", 0x2C343) to kfldrlPrimary.second
        assertEquals(
            0.0,
            assertNotNull(
                domain.model.simulator.plant.EcuCalibrationSnapshot.fromMapList(
                    mapList = listOf(exactZeroKfldrl, kfldrl2ExactDesc),
                    platform = EcuPlatform.ME7,
                    label = "kfldrl-zero-profile-kept-over-kfldrl2-exact-desc"
                ).kfldrl
            ).zAxis[1][1],
            1e-6
        )
        assertEquals(
            95.0,
            assertNotNull(
                domain.model.simulator.plant.EcuCalibrationSnapshot.fromMapList(
                    mapList = listOf(exactZeroKfldrl, kfldrlDescOnly),
                    platform = EcuPlatform.ME7,
                    label = "kfldrl-zero-profile-yields-to-exact-desc-calibrated"
                ).kfldrl
            ).zAxis[1][1],
            1e-6
        )
        // Sub-1e-3 quantization jitter (5e-4 spread) is treated as constant/zeroed shadow and yields to calibrated primary
        val exactJitterZeroKfldrl = def2d("KFLDRL", "Quantized zero shadow", "%", 0x2C346) to
            Map3d(duty, rpm, arrayOf(arrayOf(0.0, 0.0005), arrayOf(0.0, 0.0005)))
        assertEquals(0x2C152, assertNotNull(me7Catalog.resolveCanonicalMap("KFLDRL", listOf(exactJitterZeroKfldrl, kfldrlPrimary))).first.zAxis.address)
        assertEquals(
            95.0,
            assertNotNull(
                domain.model.simulator.plant.EcuCalibrationSnapshot.fromMapList(
                    mapList = listOf(exactJitterZeroKfldrl, kfldrlPrimary),
                    platform = EcuPlatform.ME7,
                    label = "kfldrl-jitter-zero-yields-to-calibrated"
                ).kfldrl
            ).zAxis[1][1],
            1e-6
        )
        // Exact inclusive bounds [-5.0, 105.0] and padded description prefix ("  KFLDRL - ...") resolve cleanly;
        // 0-indexed DAMOS [KFLDRL_0_A] / Boost Linearization (KFLDRL_0_A) resolve AND calibrated primary/name-matched
        // KFLDRL beats a blank all-0.0% shadow in both canonical and snapshot paths!
        val kfldrlExactBounds = def2d("KFLDRL", "Exact -5..105 bounds", "%", 0x2C347) to
            Map3d(duty, rpm, arrayOf(arrayOf(-5.0, 50.0), arrayOf(25.0, 105.0)))
        val kfldrlPaddedDesc = def2d("WGDC Map", "  KFLDRL - Padded desc", "%", 0x2C348) to kfldrlPrimary.second
        val kfldrl0ABracketed = def2d("[KFLDRL_0_A]", "DAMOS primary KFLDRL", "%", 0x2C349) to kfldrlPrimary.second
        val kfldrl0AParen = def2d("Boost Linearization (KFLDRL_0_A)", "DAMOS primary KFLDRL", "%", 0x2C34A) to kfldrlPrimary.second
        val kfldrl0ACanon = def2d("KFLDRL_0_A", "DAMOS primary KFLDRL", "%", 0x2C34B) to kfldrlPrimary.second
        assertEquals(0x2C347, assertNotNull(me7Catalog.resolveCanonicalMap("KFLDRL", listOf(kfldrlExactBounds))).first.zAxis.address)
        assertEquals(0x2C348, assertNotNull(me7Catalog.resolveCanonicalMap("KFLDRL", listOf(kfldrlPaddedDesc))).first.zAxis.address)
        assertEquals(0x2C349, assertNotNull(me7Catalog.resolveCanonicalMap("KFLDRL", listOf(kfldrl0ABracketed))).first.zAxis.address)
        assertEquals(0x2C34A, assertNotNull(me7Catalog.resolveCanonicalMap("KFLDRL", listOf(kfldrl0AParen))).first.zAxis.address)
        assertEquals(95.0, assertNotNull(domain.model.simulator.plant.EcuCalibrationSnapshot.fromMapList(listOf(kfldrl0ABracketed), EcuPlatform.ME7, "kfldrl-0a-bracketed", profile = null).kfldrl).zAxis[1][1], 1e-6)
        assertEquals(0x2C34B, assertNotNull(me7Catalog.resolveCanonicalMap("KFLDRL", listOf(exactZeroKfldrl, kfldrl0ACanon))).first.zAxis.address)
        assertEquals(95.0, assertNotNull(domain.model.simulator.plant.EcuCalibrationSnapshot.fromMapList(listOf(exactZeroKfldrl, kfldrl0ACanon), EcuPlatform.ME7, "kfldrl-0a-beats-zero-shadow").kfldrl).zAxis[1][1], 1e-6)
        assertEquals(0x2C320, assertNotNull(me7Catalog.resolveCanonicalMap("KFLDRL", listOf(exactZeroKfldrl, kfldrlContainsValid))).first.zAxis.address)
        assertEquals(95.0, assertNotNull(domain.model.simulator.plant.EcuCalibrationSnapshot.fromMapList(listOf(exactZeroKfldrl, kfldrlContainsValid), EcuPlatform.ME7, "kfldrl-fallback-cal-beats-zero-shadow").kfldrl).zAxis[1][1], 1e-6)
        // All-caps descriptive titles ("BOOST Linearization", "WGDC Linearization") with description starting with
        // "KFLDRL" or "[KFLDRL]" resolve cleanly; table-name match ("Main KFLDRL Linearization") still beats desc-prefix match!
        val boostAllCapsDescKfldrl = def2d("BOOST Linearization", "KFLDRL - Map for linearization of boost pressure = f(TV)", "%", 0x2C340) to
            Map3d(duty, rpm, arrayOf(arrayOf(10.0, 40.0), arrayOf(20.0, 60.0)))
        val bracketedDescKfldrl = def2d("WGDC Linearization", "[KFLDRL] - Boost pressure linearization", "%", 0x2C341) to kfldrlPrimary.second
        assertEquals(0x2C340, assertNotNull(me7Catalog.resolveCanonicalMap("KFLDRL", listOf(boostAllCapsDescKfldrl))).first.zAxis.address)
        assertEquals(60.0, assertNotNull(domain.model.simulator.plant.EcuCalibrationSnapshot.fromMapList(listOf(boostAllCapsDescKfldrl), EcuPlatform.ME7, "kfldrl-allcaps-desc", profile = null).kfldrl).zAxis[1][1], 1e-6)
        assertEquals(0x2C341, assertNotNull(me7Catalog.resolveCanonicalMap("KFLDRL", listOf(bracketedDescKfldrl))).first.zAxis.address)
        assertEquals(
            0x2C320,
            assertNotNull(me7Catalog.resolveCanonicalMap("KFLDRL", listOf(boostAllCapsDescKfldrl, kfldrlContainsValid))).first.zAxis.address
        )
        assertEquals(
            95.0,
            assertNotNull(
                domain.model.simulator.plant.EcuCalibrationSnapshot.fromMapList(
                    mapList = listOf(boostAllCapsDescKfldrl, kfldrlContainsValid),
                    platform = EcuPlatform.ME7,
                    label = "kfldrl-name-beats-desc-prefix",
                    profile = null
                ).kfldrl
            ).zAxis[1][1],
            1e-6
        )
        // Non-prefix calibrated KFLDRL still beats earlier non-prefix constant 50% KFLDRL, AND fallback 3-tier priority
        // ranks fixed-duty (>1.0%) ahead of zeroed 0..1% shadows (with 1.0% NOT outranking 0.0%)!
        assertEquals(
            0x2C320,
            assertNotNull(me7Catalog.resolveCanonicalMap("KFLDRL", listOf(descNonPrefixFixed50Kfldrl, kfldrlContainsValid))).first.zAxis.address
        )
        val nonCanonZeroKfldrl = def2d("MapSwitch Slot 1 (KFLDRL)", "Blank flash shadow", "%", 0x2C33A) to
            Map3d(duty, rpm, arrayOf(arrayOf(0.0, 0.0), arrayOf(0.0, 0.0)))
        val nonCanonOnePctKfldrl = def2d("MapSwitch Slot 2 (KFLDRL)", "1% boundary shadow", "%", 0x2C33B) to
            Map3d(duty, rpm, arrayOf(arrayOf(1.0, 1.0), arrayOf(1.0, 1.0)))
        val nonCanon11PctKfldrl = def2d("Boost Linearization 1.1 (KFLDRL)", "1.1% fixed duty", "%", 0x2C33C) to
            Map3d(duty, rpm, arrayOf(arrayOf(1.1, 1.1), arrayOf(1.1, 1.1)))
        assertEquals(
            0x1D7B5,
            assertNotNull(me7Catalog.resolveCanonicalMap("KFLDRL", listOf(nonCanonZeroKfldrl, descNonPrefixFixed50Kfldrl))).first.zAxis.address
        )
        assertEquals(
            50.0,
            assertNotNull(
                domain.model.simulator.plant.EcuCalibrationSnapshot.fromMapList(
                    mapList = listOf(nonCanonZeroKfldrl, descNonPrefixFixed50Kfldrl),
                    platform = EcuPlatform.ME7,
                    label = "kfldrl-fallback-fixed-50-beats-zero",
                    profile = null
                ).kfldrl
            ).zAxis[1][1],
            1e-6
        )
        assertEquals(
            0x2C33C,
            assertNotNull(me7Catalog.resolveCanonicalMap("KFLDRL", listOf(nonCanonOnePctKfldrl, nonCanon11PctKfldrl))).first.zAxis.address
        )
        assertEquals(
            0x2C33A,
            assertNotNull(me7Catalog.resolveCanonicalMap("KFLDRL", listOf(nonCanonZeroKfldrl, nonCanonOnePctKfldrl))).first.zAxis.address
        )
        // Calibrated KFLDRL reaching 100.0% or small negative -2.0% is non-erased and resolves in fast suite;
        // calibrated primary KFLDRL beats earlier constant fixed-duty 50% KFLDRL in BOTH canonical & snapshot/profile!
        val calibrated100Kfldrl = def2d("KFLDRL", "OEM 0..100% calibrated", "%", 0x2C33D) to
            Map3d(duty, rpm, arrayOf(arrayOf(0.0, 50.0), arrayOf(25.0, 100.0)))
        val calibratedNegCellKfldrl = def2d("KFLDRL", "OEM -2..95% calibrated", "%", 0x2C33E) to
            Map3d(duty, rpm, arrayOf(arrayOf(-2.0, 50.0), arrayOf(20.0, 95.0)))
        assertEquals(0x2C33D, assertNotNull(me7Catalog.resolveCanonicalMap("KFLDRL", listOf(calibrated100Kfldrl))).first.zAxis.address)
        assertEquals(100.0, assertNotNull(domain.model.simulator.plant.EcuCalibrationSnapshot.fromMapList(listOf(calibrated100Kfldrl), EcuPlatform.ME7, "kfldrl-cal-100").kfldrl).zAxis[1][1], 1e-6)
        assertEquals(0x2C33E, assertNotNull(me7Catalog.resolveCanonicalMap("KFLDRL", listOf(calibratedNegCellKfldrl))).first.zAxis.address)
        assertEquals(95.0, assertNotNull(domain.model.simulator.plant.EcuCalibrationSnapshot.fromMapList(listOf(calibratedNegCellKfldrl), EcuPlatform.ME7, "kfldrl-cal-neg").kfldrl).zAxis[1][1], 1e-6)
        assertEquals(
            0x2C152,
            assertNotNull(me7Catalog.resolveCanonicalMap("KFLDRL", listOf(exactFixed50Kfldrl, kfldrlPrimary))).first.zAxis.address
        )
        assertEquals(
            95.0,
            assertNotNull(
                domain.model.simulator.plant.EcuCalibrationSnapshot.fromMapList(
                    mapList = listOf(exactFixed50Kfldrl, kfldrlPrimary),
                    platform = EcuPlatform.ME7,
                    label = "kfldrl-fixed-50-default-profile-yields-to-calibrated"
                ).kfldrl
            ).zAxis[1][1],
            1e-6
        )
        // Zeroed 0..1% "KFLDRL" shadow under default MBox profile MUST yield to fixed-duty >1.0% primary KFLDRL
        // (matching resolveKfldrl 3-tier priority: calibrated > fixed-duty >1% > zeroed 0..1%), while a fixed-duty 50%
        // custom profile is NOT suppressed by another fixed-duty 25% primary and 1.0% does NOT outrank 0.5%!
        val zeroVsFixedSnap = domain.model.simulator.plant.EcuCalibrationSnapshot.fromMapList(
            mapList = listOf(exactZeroKfldrl, bracketedFixed50Kfldrl),
            platform = EcuPlatform.ME7,
            label = "kfldrl-zero-profile-yields-to-fixed-50"
        )
        assertEquals(50.0, assertNotNull(zeroVsFixedSnap.kfldrl).zAxis[1][1], 1e-6)
        val zeroVsExactFixedSnap = domain.model.simulator.plant.EcuCalibrationSnapshot.fromMapList(
            mapList = listOf(exactZeroKfldrl, exactFixed50Kfldrl),
            platform = EcuPlatform.ME7,
            label = "kfldrl-zero-profile-yields-to-exact-fixed-50"
        )
        assertEquals(50.0, assertNotNull(zeroVsExactFixedSnap.kfldrl).zAxis[1][1], 1e-6)
        val onePctVs11Snap = domain.model.simulator.plant.EcuCalibrationSnapshot.fromMapList(
            mapList = listOf(exactOnePctKfldrl, bracketedOnePointOneKfldrl),
            platform = EcuPlatform.ME7,
            label = "kfldrl-1pct-profile-yields-to-1-1pct"
        )
        assertEquals(1.1, assertNotNull(onePctVs11Snap.kfldrl).zAxis[1][1], 1e-6)
        val zeroVs1PctSnap = domain.model.simulator.plant.EcuCalibrationSnapshot.fromMapList(
            mapList = listOf(exactZeroKfldrl, bracketedOnePctKfldrl),
            platform = EcuPlatform.ME7,
            label = "kfldrl-0pct-profile-kept-over-1pct"
        )
        assertEquals(0.0, assertNotNull(zeroVs1PctSnap.kfldrl).zAxis[1][1], 1e-6)
        // Custom 0.5% spring profile vs 1.0% (kept at 0.5%) and vs 1.1% (yields to 1.1%) — pins otherMap > 1.0 directly without exact-title masking
        val profileHalfPctKfldrl = def2d("Boost Linearization (KFLDRL)", "Custom spring-only", "%", 0x2C207) to
            Map3d(duty, rpm, arrayOf(arrayOf(0.5, 0.5), arrayOf(0.5, 0.5)))
        assertEquals(
            0.5,
            assertNotNull(
                domain.model.simulator.plant.EcuCalibrationSnapshot.fromMapList(
                    mapList = listOf(profileHalfPctKfldrl, bracketedOnePctKfldrl),
                    platform = EcuPlatform.ME7,
                    label = "kfldrl-half-pct-custom-profile-kept-over-1pct",
                    profile = springProfile
                ).kfldrl
            ).zAxis[1][1],
            1e-6
        )
        assertEquals(
            1.1,
            assertNotNull(
                domain.model.simulator.plant.EcuCalibrationSnapshot.fromMapList(
                    mapList = listOf(profileHalfPctKfldrl, bracketedOnePointOneKfldrl),
                    platform = EcuPlatform.ME7,
                    label = "kfldrl-half-pct-custom-profile-yields-to-1-1pct",
                    profile = springProfile
                ).kfldrl
            ).zAxis[1][1],
            1e-6
        )
        // Erased >=99.5% primary KFLDRL MUST NOT suppress a valid 0.0% spring-only profile!
        val bracketedErased100Kfldrl = def2d("KFLDRL (Erased)", "0xFF erased", "%", 0x1D7BA) to
            Map3d(duty, rpm, arrayOf(arrayOf(100.0, 100.0), arrayOf(100.0, 100.0)))
        val zeroVsErased100Snap = domain.model.simulator.plant.EcuCalibrationSnapshot.fromMapList(
            mapList = listOf(exactZeroKfldrl, bracketedErased100Kfldrl),
            platform = EcuPlatform.ME7,
            label = "kfldrl-0pct-profile-kept-over-erased-100"
        )
        assertEquals(0.0, assertNotNull(zeroVsErased100Snap.kfldrl).zAxis[1][1], 1e-6)
        val springFixed50 = def2d("Boost Linearization (KFLDRL)", "Custom spring-only", "%", 0x2C206) to exactFixed50Kfldrl.second
        val bracketedFixed25 = def2d("KFLDRL (Alt)", "Fixed 25%", "%", 0x1D7B9) to
            Map3d(duty, rpm, arrayOf(arrayOf(25.0, 25.0), arrayOf(25.0, 25.0)))
        val customFixed50PreservedSnap = domain.model.simulator.plant.EcuCalibrationSnapshot.fromMapList(
            mapList = listOf(springFixed50, bracketedFixed25),
            platform = EcuPlatform.ME7,
            label = "kfldrl-fixed-50-profile-kept-over-fixed-25",
            profile = springProfile
        )
        assertEquals(50.0, assertNotNull(customFixed50PreservedSnap.kfldrl).zAxis[1][1], 1e-6)
        val customFixed50YieldsCalibratedSnap = domain.model.simulator.plant.EcuCalibrationSnapshot.fromMapList(
            mapList = listOf(springFixed50, kfldrlPrimary),
            platform = EcuPlatform.ME7,
            label = "kfldrl-fixed-50-custom-profile-yields-to-calibrated",
            profile = springProfile
        )
        assertEquals(95.0, assertNotNull(customFixed50YieldsCalibratedSnap.kfldrl).zAxis[1][1], 1e-6)
        // Rejected profile match ("KFLDRL" 327%/100%) must NOT short-circuit valid flat 50% "KFLDRL (Main)"!
        val rejectedProfVsFlatCanonSnap = domain.model.simulator.plant.EcuCalibrationSnapshot.fromMapList(
            mapList = listOf(exactTitleShadowLdrl, bracketedFixed50Kfldrl),
            platform = EcuPlatform.ME7,
            label = "kfldrl-rejected-prof-vs-flat-main"
        )
        assertEquals(50.0, assertNotNull(rejectedProfVsFlatCanonSnap.kfldrl).zAxis[1][1], 1e-6)
        // Exact "KFLDRL" beats non-exact "KFLDRL (Main)" in locked fixed-duty resolution
        assertEquals(
            0x1D7B2,
            assertNotNull(me7Catalog.resolveCanonicalMap("KFLDRL", listOf(bracketedFixed50Kfldrl, exactFixed50Kfldrl))).first.zAxis.address
        )
        assertNull(me7Catalog.resolveCanonicalMap("KFLDRL", listOf(otherFlat50)))
        // Custom non-canonical profile ("BOOST_WGDC_LIN") at flat 50% resolves via profile; sole erased >=99.5% custom profile returns null!
        val looseFlat50Ldrl = def2d("BOOST_WGDC_LIN", "Custom fixed 50%", "%", 0x2E002) to exactFixed50Kfldrl.second
        val looseFlat50Snap = domain.model.simulator.plant.EcuCalibrationSnapshot.fromMapList(
            mapList = listOf(looseFlat50Ldrl),
            platform = EcuPlatform.ME7,
            label = "kfldrl-custom-profile-flat-50",
            profile = looseProfile
        )
        assertEquals(50.0, assertNotNull(looseFlat50Snap.kfldrl).zAxis[1][1], 1e-6)
        for (erasedCustom in listOf(exactErased995Kfldrl.second, exactErased8BitFfKfldrl.second, exactErased100Kfldrl.second)) {
            val looseErasedLdrl = def2d("BOOST_WGDC_LIN", "Erased custom", "%", 0x2E004) to erasedCustom
            assertNull(
                domain.model.simulator.plant.EcuCalibrationSnapshot.fromMapList(
                    mapList = listOf(looseErasedLdrl),
                    platform = EcuPlatform.ME7,
                    label = "kfldrl-custom-profile-erased-null",
                    profile = looseProfile
                ).kfldrl
            )
        }

        // Description-only KFZW beats KFZW - ADV in both canonical & snapshot lookup; valid non-prefix KFZW / KFZW1 / KFZW_0_A /
        // desc-contains KFZW / flat custom profile is never shadowed by out-of-range, erased constant (-0.75° / 0.0°), or - ADV KFZW,
        // AND secondary KFZW2 / KFZWMN / KFZWMNST / KFZWWLNM / KFZWOP / KFZW_UM / prefixed DKFZW / KFZW10 / KFZW_01 are never selected!
        val kfzwDescOnly = def2d("Ignition angle map", "KFZW", "gradKW", 0x13240) to kfzwPrimary.second
        assertEquals(0x13240, assertNotNull(me7Catalog.resolveCanonicalMap("KFZW", listOf(kfzwAdvUnpatched, kfzwDescOnly))).first.zAxis.address)
        val kfzwContainsValid = def2d("Main KFZW Timing", "Timing", "gradKW", 0x13250) to kfzwPrimary.second
        val kfzw1Primary = def2d("KFZW1", "Bank 1 timing", "gradKW", 0x13252) to kfzwPrimary.second
        val kfzw0APrimary = def2d("KFZW_0_A", "Bank 0 timing", "gradKW", 0x13254) to kfzwPrimary.second
        val kfzwDescContainsValid = def2d("Ignition Angle Table", "KFZW - Primary ignition map", "gradKW", 0x13256) to kfzwPrimary.second
        val kfzwOpDecoy = def2d("KFZWOP", "Optimum ignition", "gradKW", 0x13260) to
            Map3d(rpm, load, arrayOf(arrayOf(10.0, 30.0), arrayOf(15.0, 40.0)))
        val kfzwMnDecoy = def2d("[KFZWMN]", "Min ignition", "gradKW", 0x13261) to
            Map3d(rpm, load, arrayOf(arrayOf(-14.25, 10.0), arrayOf(5.0, 22.5)))
        val kfzwWlDecoy = def2d("KFZWWLNM", "Warmup ignition", "gradKW", 0x13262) to
            Map3d(rpm, load, arrayOf(arrayOf(-7.5, 2.5), arrayOf(0.0, 7.5)))
        val kfzwPrefixedDecoy = def2d("DKFZW", "Prefixed decoy", "gradKW", 0x13263) to
            Map3d(rpm, load, arrayOf(arrayOf(1.0, 5.0), arrayOf(2.0, 8.0)))
        val kfzw10Decoy = def2d("KFZW10", "Bank 10 decoy", "gradKW", 0x13264) to
            Map3d(rpm, load, arrayOf(arrayOf(1.0, 5.0), arrayOf(2.0, 9.0)))
        val kfzw01Decoy = def2d("KFZW_01", "Sub 01 decoy", "gradKW", 0x13265) to
            Map3d(rpm, load, arrayOf(arrayOf(1.0, 5.0), arrayOf(2.0, 10.0)))
        val kfzwZeroFlatShadow = def2d("KFZW (Switch 2)", "Zeroed flash", "gradKW", 0xE8002) to
            Map3d(rpm, load, arrayOf(arrayOf(0.0, 0.0), arrayOf(0.0, 0.0)))
        val kfzw2WithDesc = def2d("KFZW2", "Secondary KFZW (cam active)", "gradKW", 0x13266) to
            Map3d(rpm, load, arrayOf(arrayOf(11.0, 21.0), arrayOf(13.0, 23.0)))
        val kfdzwDeltaWithDesc = def2d("KFDZWKG", "Correction delta to KFZW", "gradKW", 0x13267) to
            Map3d(rpm, load, arrayOf(arrayOf(-2.0, 2.0), arrayOf(-1.0, 3.0)))
        val kfzwSecondaryDecoys = listOf(
            customLdrl, kfzwAxisView, kfzwOpDecoy, kfzwUm, kfzw2, kfzw2WithDesc, kfdzwDeltaWithDesc,
            kfzwMnDecoy, kfzwWlDecoy, kfzwPrefixedDecoy, kfzw10Decoy, kfzw01Decoy
        )
        for (shadow in listOf(
            kfzwAdvUnpatched,
            kfzwAdvValid,
            kfzwPatchUnpatched,
            kfzwHighOnlyInvalid,
            kfzwLowOnlyInvalid,
            kfzwErasedShadow,
            exactFlatKfzw,
            kfzwZeroFlatShadow,
        )) {
            for (useDefaultProfile in listOf(false, true)) {
                val snapFallbackKfzw = if (useDefaultProfile) {
                    domain.model.simulator.plant.EcuCalibrationSnapshot.fromMapList(
                        mapList = listOf(shadow) + kfzwSecondaryDecoys + kfzwContainsValid,
                        platform = EcuPlatform.ME7,
                        label = "kfzw-no-invalid-shadow-default"
                    )
                } else {
                    domain.model.simulator.plant.EcuCalibrationSnapshot.fromMapList(
                        mapList = listOf(shadow) + kfzwSecondaryDecoys + kfzwContainsValid,
                        platform = EcuPlatform.ME7,
                        label = "kfzw-no-invalid-shadow-null",
                        profile = null
                    )
                }
                assertEquals(46.5, assertNotNull(snapFallbackKfzw.kfzw).zAxis[1][1], 1e-6)
            }
        }
        // Canonical KFZW agrees with snapshot: skips secondary/delta maps (even with KFZW in title or description)
        // and prefers canonical [KFZW] / KFZW(16-bit) / exact-desc "KFZW" ahead of earlier non-prefix "Main KFZW Timing"!
        assertEquals(0x1322E, assertNotNull(me7Catalog.resolveCanonicalMap("KFZW", listOf(kfzwContainsValid, kfzwPrimary))).first.zAxis.address)
        assertEquals(0x11C74, assertNotNull(me7Catalog.resolveCanonicalMap("KFZW", listOf(kfzwContainsValid, kfzw16NoSpace))).first.zAxis.address)
        assertEquals(0x13240, assertNotNull(me7Catalog.resolveCanonicalMap("KFZW", listOf(kfzwContainsValid, kfzwDescOnly))).first.zAxis.address)
        for (altPrimary in listOf(kfzw1Primary, kfzw0APrimary, kfzwDescContainsValid, kfzwContainsValid)) {
            assertEquals(
                altPrimary.first.zAxis.address,
                assertNotNull(me7Catalog.resolveCanonicalMap("KFZW", listOf(kfzwAdvUnpatched) + kfzwSecondaryDecoys + altPrimary)).first.zAxis.address
            )
            val altSnap = domain.model.simulator.plant.EcuCalibrationSnapshot.fromMapList(
                mapList = kfzwSecondaryDecoys + altPrimary,
                platform = EcuPlatform.ME7,
                label = "kfzw-alt-primary",
                profile = null
            )
            assertEquals(46.5, assertNotNull(altSnap.kfzw).zAxis[1][1], 1e-6)
        }
        // Every secondary/delta alternation (KFZW2, KFZWOP, KFZWMN, KFZWWL, KFZWMS, KFZW_UM, KFDZW, plus underscore
        // variants KFZW_OP / KFZW_MN / KFZW_WL / KFZW_MS / KFZW_10 / KFZW_00) is excluded even when BOTH title AND
        // description mention standalone "KFZW"!
        val kfzwSecondaryMentioningKfzw = listOf(
            kfzw2WithDesc,
            kfdzwDeltaWithDesc,
            def2d("KFZWOP (Optimal KFZW)", "Optimal KFZW map", "gradKW", 0x13268) to kfzwOpDecoy.second,
            def2d("KFDZW - Delta to KFZW", "Delta to KFZW", "gradKW", 0x13269) to kfdzwDeltaWithDesc.second,
            def2d("KFZW2 (Cam 2 KFZW)", "Cam 2 KFZW", "gradKW", 0x1326A) to kfzw2WithDesc.second,
            def2d("KFZWMN (Min KFZW)", "Min KFZW", "gradKW", 0x1326B) to kfzwMnDecoy.second,
            def2d("KFZWMS (Min spark KFZW)", "Min spark KFZW", "gradKW", 0x1326C) to kfzwMnDecoy.second,
            def2d("KFZWWLNM", "Warmup KFZW", "gradKW", 0x1326D) to kfzwWlDecoy.second,
            def2d("KFZW_OP", "Optimal timing", "gradKW", 0x1326E) to kfzwOpDecoy.second,
            def2d("KFZW_MN", "Min timing", "gradKW", 0x13290) to kfzwMnDecoy.second,
            def2d("KFZW_WL", "Warmup timing", "gradKW", 0x13291) to kfzwWlDecoy.second,
            def2d("KFZW_MS", "Min spark timing", "gradKW", 0x13292) to kfzwMnDecoy.second,
            def2d("KFZW_10", "Bank 10 timing", "gradKW", 0x13293) to kfzw2.second,
            def2d("KFZW_UM", "Monitor KFZW", "gradKW", 0x1326F) to kfzwUm.second,
            def2d("KFZW_UC", "Level-2 command test optimal timing", "gradKW", 0x132A0) to
                Map3d(rpm, load, arrayOf(arrayOf(9.0, 35.0), arrayOf(20.0, 49.5))),
        )
        assertNull(me7Catalog.resolveCanonicalMap("KFZW", kfzwSecondaryMentioningKfzw))
        assertNull(
            domain.model.simulator.plant.EcuCalibrationSnapshot.fromMapList(
                mapList = kfzwSecondaryMentioningKfzw,
                platform = EcuPlatform.ME7,
                label = "kfzw-all-secondary-mention-null",
                profile = null
            ).kfzw
        )
        // KFZW1, [KFZW], and "KFZW (16-bit load)" must beat KFZW_UC / KFZW_OP / KFZW_MN / KFZW_WL / KFZW_MS / KFZW_10 even when decoys appear FIRST
        assertEquals(
            0x13252,
            assertNotNull(me7Catalog.resolveCanonicalMap("KFZW", kfzwSecondaryMentioningKfzw + kfzw1Primary)).first.zAxis.address
        )
        assertEquals(
            0x1322E,
            assertNotNull(me7Catalog.resolveCanonicalMap("KFZW", kfzwSecondaryMentioningKfzw + kfzwPrimary)).first.zAxis.address
        )
        assertEquals(
            0x11C72,
            assertNotNull(me7Catalog.resolveCanonicalMap("KFZW", kfzwSecondaryMentioningKfzw + kfzw16)).first.zAxis.address
        )
        // Underscore secondary variants (KFZW_1_A, KFZW_2_A, KFZW_UM_A), prefixed ALT_KFZW, non-primary tokens
        // (KFZWTEST, KFZW12, KFZW160), cross-reference mentions (ZWGRU), and secondary descriptions are rejected;
        // primary naming styles (KFZW_16bit, KFZW_16, KFZW_98RON, KFZW_93, KFZW_100, KFZW_A, KFZW_N, KFZW16, KFZW16bit,
        // KFZW1_A, "KFZW (primary; see KFZW2)", "KFZW - Spark Adv", "KFZW Ignition Adv", "KFZW Timing ADV") and
        // description-prefix maps ("MAIN Ignition Timing" / "KFZW - Ignition angle map", "KFZW (primary; see KFZW2)",
        // "[KFZW] - Base ignition") resolve cleanly!
        val kfzw1ADesc = def2d("KFZW_1_A", "KFZW cam variant 1", "gradKW", 0x13270) to
            Map3d(rpm, load, arrayOf(arrayOf(10.0, 20.0), arrayOf(12.0, 24.0)))
        val kfzw2ADesc = def2d("KFZW_2_A", "KFZW cam variant 2", "gradKW", 0x13276) to
            Map3d(rpm, load, arrayOf(arrayOf(10.0, 20.0), arrayOf(12.0, 24.0)))
        val kfzwUmADesc = def2d("KFZW_UM_A", "KFZW monitor variant", "gradKW", 0x13277) to
            Map3d(rpm, load, arrayOf(arrayOf(10.0, 20.0), arrayOf(12.0, 24.0)))
        val kfzwAltPrefixDecoy = def2d("ALT_KFZW", "Underscore prefixed decoy", "gradKW", 0x13295) to
            Map3d(rpm, load, arrayOf(arrayOf(10.0, 20.0), arrayOf(12.0, 24.0)))
        val kfzwTestDecoy = def2d("KFZWTEST", "Non-primary KFZW suffix", "gradKW", 0x13278) to
            Map3d(rpm, load, arrayOf(arrayOf(10.0, 20.0), arrayOf(12.0, 24.0)))
        val kfzw12Decoy = def2d("KFZW12", "Non-primary numeric suffix", "gradKW", 0x13279) to
            Map3d(rpm, load, arrayOf(arrayOf(10.0, 20.0), arrayOf(12.0, 24.0)))
        val kfzw1ADecoy = def2d("KFZW1A", "Non-primary letter after 1", "gradKW", 0x132A1) to
            Map3d(rpm, load, arrayOf(arrayOf(10.0, 20.0), arrayOf(12.0, 24.0)))
        val kfzw2ANoSepDecoy = def2d("KFZW_2A", "Secondary cam 2A", "gradKW", 0x132A2) to
            Map3d(rpm, load, arrayOf(arrayOf(10.0, 20.0), arrayOf(12.0, 24.0)))
        val kfzw10ANoSepDecoy = def2d("KFZW_10A", "Secondary bank 10A", "gradKW", 0x132A3) to
            Map3d(rpm, load, arrayOf(arrayOf(10.0, 20.0), arrayOf(12.0, 24.0)))
        val kfzwNanDecoy = def2d("KFZW", "Erased float NaN", "gradKW", 0x132A4) to
            Map3d(rpm, load, arrayOf(arrayOf(Double.NaN, Double.NaN), arrayOf(Double.NaN, Double.NaN)))
        val kfzw160Decoy = def2d("KFZW160", "Non-primary 3-digit suffix", "gradKW", 0x1327A) to
            Map3d(rpm, load, arrayOf(arrayOf(10.0, 20.0), arrayOf(12.0, 24.0)))
        val kfzwMixedSecondaryDecoy = def2d("My KFZW2 map", "KFZW - secondary cam 2", "gradKW", 0x1327B) to
            Map3d(rpm, load, arrayOf(arrayOf(10.0, 20.0), arrayOf(12.0, 24.0)))
        val kfzwAxisDescDecoy = def2d("Axis: Timing", "KFZW - breakpoint axis", "gradKW", 0x1327C) to
            Map3d(rpm, load, arrayOf(arrayOf(10.0, 20.0), arrayOf(12.0, 24.0)))
        val kfzw1ADescPrefixDecoy = def2d("Cam 2 timing", "KFZW_1_A - secondary cam 2", "gradKW", 0x13296) to
            Map3d(rpm, load, arrayOf(arrayOf(10.0, 20.0), arrayOf(12.0, 24.0)))
        val warmupDescDecoy = def2d("Warmup ignition delta", "KFZWWL - Delta timing added to KFZW", "gradKW", 0x13271) to
            Map3d(rpm, load, arrayOf(arrayOf(-5.0, 5.0), arrayOf(0.0, 8.0)))
        val zwgruDescMention = def2d("ZWGRU", "Base angle derived from KFZW", "gradKW", 0x13272) to
            Map3d(rpm, load, arrayOf(arrayOf(5.0, 15.0), arrayOf(8.0, 22.0)))
        val baseTimingDescMention = def2d("MAIN Ignition Timing", "KFZW - Ignition angle map", "gradKW", 0x13275) to
            Map3d(rpm, load, arrayOf(arrayOf(5.0, 15.0), arrayOf(8.0, 22.0)))
        val kfzwRejects = listOf(kfzw1ADesc, kfzw2ADesc, kfzwUmADesc, kfzwAltPrefixDecoy, kfzwTestDecoy, kfzw12Decoy, kfzw1ADecoy, kfzw2ANoSepDecoy, kfzw10ANoSepDecoy, kfzwNanDecoy, kfzw160Decoy, kfzwMixedSecondaryDecoy, kfzwAxisDescDecoy, kfzw1ADescPrefixDecoy, warmupDescDecoy, zwgruDescMention)
        assertNull(me7Catalog.resolveCanonicalMap("KFZW", kfzwRejects))
        assertNull(
            domain.model.simulator.plant.EcuCalibrationSnapshot.fromMapList(
                mapList = kfzwRejects,
                platform = EcuPlatform.ME7,
                label = "kfzw-all-rejects-null",
                profile = null
            ).kfzw
        )
        assertEquals(0x13275, assertNotNull(me7Catalog.resolveCanonicalMap("KFZW", listOf(baseTimingDescMention))).first.zAxis.address)
        assertEquals(22.0, assertNotNull(domain.model.simulator.plant.EcuCalibrationSnapshot.fromMapList(listOf(baseTimingDescMention), EcuPlatform.ME7, "kfzw-allcaps-desc", profile = null).kfzw).zAxis[1][1], 1e-6)
        assertEquals(0x13252, assertNotNull(me7Catalog.resolveCanonicalMap("KFZW", listOf(kfzw1Primary, kfzw1ADesc, kfzw2ADesc))).first.zAxis.address)
        assertEquals(0x13254, assertNotNull(me7Catalog.resolveCanonicalMap("KFZW", listOf(kfzw1ADesc, kfzw2ADesc, kfzw0APrimary))).first.zAxis.address)
        assertEquals(0x13252, assertNotNull(me7Catalog.resolveCanonicalMap("KFZW", listOf(baseTimingDescMention, zwgruDescMention, warmupDescDecoy, kfzw1Primary))).first.zAxis.address)
        assertEquals(
            46.5,
            assertNotNull(
                domain.model.simulator.plant.EcuCalibrationSnapshot.fromMapList(
                    mapList = listOf(baseTimingDescMention, zwgruDescMention, kfzw1ADesc, kfzw2ADesc, warmupDescDecoy, kfzw1Primary),
                    platform = EcuPlatform.ME7,
                    label = "kfzw1-beats-base-timing-zwgru-and-kfzw1a",
                    profile = null
                ).kfzw
            ).zAxis[1][1],
            1e-6
        )
        // Real-world primary KFZW naming styles (including 16-bit/octane suffixes, "Spark Adv", & inline cross-reference) MUST resolve!
        val primaryKfzwVariants = listOf(
            "KFZW_16bit" to 0x13281,
            "KFZW_00" to 0x13294,
            "KFZW_16" to 0x13282,
            "KFZW_98RON" to 0x13283,
            "KFZW_93" to 0x13284,
            "KFZW_100" to 0x13297,
            "KFZW_A" to 0x13285,
            "KFZW_N" to 0x13286,
            "KFZW16" to 0x13287,
            "KFZW16bit" to 0x13298,
            "KFZW1_A" to 0x13288,
            "KFZW (primary; see KFZW2)" to 0x13289,
            "KFZW - Spark Adv" to 0x13299,
            "KFZW Ignition Adv" to 0x1329A,
            "KFZW Timing ADV" to 0x1329B,
            "Replaces XKFZW2 -> KFZW" to 0x1329C,
            "Replaces ALT_KFZW2 -> KFZW" to 0x1329D,
        )
        for ((title, addr) in primaryKfzwVariants) {
            val variant = def2d(title, "Ignition timing map", "gradKW", addr) to kfzwPrimary.second
            assertEquals(
                addr,
                assertNotNull(me7Catalog.resolveCanonicalMap("KFZW", listOf(kfzwOpDecoy, kfzw2, variant)), "Primary KFZW '$title' must resolve").first.zAxis.address
            )
            assertEquals(
                46.5,
                assertNotNull(
                    domain.model.simulator.plant.EcuCalibrationSnapshot.fromMapList(
                        mapList = listOf(kfzwOpDecoy, kfzw2, variant),
                        platform = EcuPlatform.ME7,
                        label = "kfzw-primary-variant-$title"
                    ).kfzw,
                    "Snapshot KFZW '$title' must resolve"
                ).zAxis[1][1],
                1e-6
            )
        }
        // Primary KFZW whose description cross-references KFZW2 ("KFZW (primary; see KFZW2)"), bracketed "[KFZW] - Base ignition",
        // or title KFZW with cross-ref description MUST resolve!
        val kfzwCrossRefDesc = def2d("KFZW", "Base ignition map (see KFZW2 for cam 2)", "gradKW", 0x13273) to kfzwPrimary.second
        assertEquals(0x13273, assertNotNull(me7Catalog.resolveCanonicalMap("KFZW", listOf(kfzwCrossRefDesc))).first.zAxis.address)
        val kfzwDescCrossRef = def2d("Ignition timing map", "KFZW (primary; see KFZW2)", "gradKW", 0x1328A) to kfzwPrimary.second
        assertEquals(0x1328A, assertNotNull(me7Catalog.resolveCanonicalMap("KFZW", listOf(kfzwDescCrossRef))).first.zAxis.address)
        assertEquals(46.5, assertNotNull(domain.model.simulator.plant.EcuCalibrationSnapshot.fromMapList(listOf(kfzwDescCrossRef), EcuPlatform.ME7, "kfzw-desc-crossref", profile = null).kfzw).zAxis[1][1], 1e-6)
        val kfzwBracketedDesc = def2d("Ignition timing map", "[KFZW] - Base ignition", "gradKW", 0x1329E) to kfzwPrimary.second
        assertEquals(0x1329E, assertNotNull(me7Catalog.resolveCanonicalMap("KFZW", listOf(kfzwBracketedDesc))).first.zAxis.address)
        // Exact inclusive bounds [-35.0, 70.0] and padded description prefix ("  KFZW - ...") resolve cleanly
        val kfzwExactBounds = def2d("KFZW", "Exact -35..70 bounds", "gradKW", 0x132A5) to
            Map3d(rpm, load, arrayOf(arrayOf(-35.0, 25.0), arrayOf(10.0, 70.0)))
        val kfzwPaddedDesc = def2d("Ignition timing map", "  KFZW - Padded desc", "gradKW", 0x132A6) to kfzwPrimary.second
        assertEquals(0x132A5, assertNotNull(me7Catalog.resolveCanonicalMap("KFZW", listOf(kfzwExactBounds))).first.zAxis.address)
        assertEquals(0x132A6, assertNotNull(me7Catalog.resolveCanonicalMap("KFZW", listOf(kfzwPaddedDesc))).first.zAxis.address)
        // Constant locked-timing KFZW:
        // 1) MBox 16-bit load profile MUST stay on 16-bit axis (250.0%), NOT fall back to earlier 8-bit KFZW (191.25%)!
        // 2) Volvo primary [KFZW] locked to +10.0° MUST beat [KFZW - Chassis 3] ("Advanced mode" calibrated)!
        // 3) Constant 15° MBox "KFZW" & non-MBox "[KFZW]" (profile=null) resolve over KFZW2/KFZWMN/KFZWWLNM!
        val kfzw8BitFlat10 = def2d("KFZW", "Ignition angle map", "grad KW", 0x11C72) to
            Map3d(arrayOf(10.0, 191.25), rpm, arrayOf(arrayOf(10.0, 10.0), arrayOf(10.0, 10.0)))
        val kfzw16BitMboxFlat10 = def2d("KFZW", "Ignition angle map, 16 bit load", "grad KW", 0x11C72) to
            Map3d(arrayOf(10.0, 250.0), rpm, arrayOf(arrayOf(10.0, 10.0), arrayOf(10.0, 10.0)))
        val mbox16FlatSnap = domain.model.simulator.plant.EcuCalibrationSnapshot.fromMapList(
            mapList = listOf(kfzw8BitFlat10, kfzw16BitMboxFlat10, kfzw1x2Profile, kfzwAdvValid) + kfzwSecondaryDecoys,
            platform = EcuPlatform.ME7,
            label = "mbox-16bit-locked-kfzw"
        )
        assertEquals(250.0, assertNotNull(mbox16FlatSnap.kfzw).xAxis.last(), 1e-6, "Locked constant MBox KFZW must preserve 16-bit load axis (250.0), not fall back to 8-bit (191.25)")
        val volvoChassis3Kfzw = def2d("[KFZW - Chassis 3] - Target ignition angle - Chassis 3", "Advanced mode", "gradKW", 0x133AE) to kfzwPrimary.second
        val volvoLockedPrimaryKfzw = def2d("[KFZW] - Target ignition angle - Chassis 1,2", "-", "gradKW", 0x1322E) to
            Map3d(rpm, load, arrayOf(arrayOf(10.0, 10.0), arrayOf(10.0, 10.0)))
        assertEquals(
            0x1322E,
            assertNotNull(me7Catalog.resolveCanonicalMap("KFZW", listOf(volvoLockedPrimaryKfzw, volvoChassis3Kfzw))).first.zAxis.address,
            "Locked primary [KFZW] (0x1322E) must beat alternate [KFZW - Chassis 3] (0x133AE)"
        )
        assertEquals(
            10.0,
            assertNotNull(
                domain.model.simulator.plant.EcuCalibrationSnapshot.fromMapList(
                    mapList = listOf(volvoLockedPrimaryKfzw, volvoChassis3Kfzw),
                    platform = EcuPlatform.ME7,
                    label = "volvo-locked-kfzw-beats-chassis3",
                    profile = null
                ).kfzw
            ).zAxis[1][1],
            1e-6
        )
        val flatMboxKfzw = def2d("KFZW", "Locked dyno timing", "gradKW", 0x11C72) to
            Map3d(rpm, load, arrayOf(arrayOf(15.0, 15.0), arrayOf(15.0, 15.0)))
        // Direct primary locked KFZW (15.0°) beats calibrated description-only "Base Timing Angle" even with profile = null!
        assertEquals(
            0x11C72,
            assertNotNull(me7Catalog.resolveCanonicalMap("KFZW", listOf(baseTimingDescMention, flatMboxKfzw))).first.zAxis.address
        )
        assertEquals(
            15.0,
            assertNotNull(
                domain.model.simulator.plant.EcuCalibrationSnapshot.fromMapList(
                    mapList = listOf(baseTimingDescMention, flatMboxKfzw),
                    platform = EcuPlatform.ME7,
                    label = "kfzw-flat-beats-desc-mention-null-profile",
                    profile = null
                ).kfzw
            ).zAxis[1][1],
            1e-6
        )
        val bracketedFlat15Kfzw = def2d("[KFZW]", "Locked dyno timing", "gradKW", 0x11C78) to
            Map3d(rpm, load, arrayOf(arrayOf(15.0, 15.0), arrayOf(15.0, 15.0)))
        val flatWithSecondariesSnap = domain.model.simulator.plant.EcuCalibrationSnapshot.fromMapList(
            mapList = listOf(flatMboxKfzw, kfzw1x2Profile, kfzwAdvValid, kfzwPatchUnpatched, exactFlatKfzw) + kfzwSecondaryDecoys,
            platform = EcuPlatform.ME7,
            label = "kfzw-flat-beats-secondaries"
        )
        assertEquals(15.0, assertNotNull(flatWithSecondariesSnap.kfzw).zAxis[1][1], 1e-6)
        // Locked flat profile KFZW yields when a calibrated primary [KFZW] exists in mapList (both canonical & snapshot)
        assertEquals(
            0x1322E,
            assertNotNull(me7Catalog.resolveCanonicalMap("KFZW", listOf(flatMboxKfzw, kfzwPrimary))).first.zAxis.address
        )
        val flatVsCalibratedSnap = domain.model.simulator.plant.EcuCalibrationSnapshot.fromMapList(
            mapList = listOf(flatMboxKfzw, kfzwPrimary),
            platform = EcuPlatform.ME7,
            label = "kfzw-flat-yields-to-calibrated-primary"
        )
        assertEquals(46.5, assertNotNull(flatVsCalibratedSnap.kfzw).zAxis[1][1], 1e-6)
        val bracketedFlatNullProfSnap = domain.model.simulator.plant.EcuCalibrationSnapshot.fromMapList(
            mapList = listOf(bracketedFlat15Kfzw) + kfzwSecondaryDecoys,
            platform = EcuPlatform.ME7,
            label = "kfzw-bracketed-flat-null-profile",
            profile = null
        )
        assertEquals(15.0, assertNotNull(bracketedFlatNullProfSnap.kfzw).zAxis[1][1], 1e-6)
        assertEquals(
            0x11C72,
            assertNotNull(me7Catalog.resolveCanonicalMap("KFZW", listOf(bracketedFlat15Kfzw, flatMboxKfzw))).first.zAxis.address
        )
        // Overrun/out-of-range KFZW alongside KFZW2/KFZWMN must NEVER silently cross-resolve to KFZW2!
        assertNull(
            domain.model.simulator.plant.EcuCalibrationSnapshot.fromMapList(
                mapList = listOf(kfzwLowOnlyInvalid) + kfzwSecondaryDecoys,
                platform = EcuPlatform.ME7,
                label = "kfzw-overrun-never-falls-into-kfzw2"
            ).kfzw
        )
        val kfzwAxisShadow = def2d("KFZW Axis", "Breakpoint axis", "gradKW", 0x13274) to kfzwPrimary.second
        val kfzw2ExactDescShadow = def2d("KFZW2", "KFZW", "gradKW", 0x1328B) to kfzwPrimary.second
        val kfzwOpMentionShadow = def2d("KFZWOP (Optimal KFZW)", "Optimal KFZW", "gradKW", 0x1328C) to kfzwPrimary.second
        val kfzw2MentionShadow = def2d("KFZW2 (Cam 2 KFZW)", "Cam 2 KFZW", "gradKW", 0x1328D) to kfzwPrimary.second
        val kfzwUcShadow = def2d("KFZW_UC", "Level-2 command test optimal timing", "gradKW", 0x132A0) to
            Map3d(rpm, load, arrayOf(arrayOf(9.0, 35.0), arrayOf(20.0, 49.5)))
        for (shadow in listOf(kfzwAdvUnpatched, kfzwAdvValid, volvoChassis3Kfzw, kfzw1x2Profile, kfzwPatchUnpatched, kfzwHighOnlyInvalid, kfzwErasedShadow, zwgruDescMention, baseTimingDescMention, kfzw1ADesc, kfzw2ADesc, kfzwAxisShadow, kfzw2ExactDescShadow, kfzwOpMentionShadow, kfzw2MentionShadow, kfzwUcShadow)) {
            val flatProfileWithShadowSnap = domain.model.simulator.plant.EcuCalibrationSnapshot.fromMapList(
                mapList = listOf(looseFlatKfzw, shadow),
                platform = EcuPlatform.ME7,
                label = "kfzw-flat-profile-beats-unpatched",
                profile = looseProfile
            )
            assertEquals(15.0, assertNotNull(flatProfileWithShadowSnap.kfzw).zAxis[1][1], 1e-6)
        }
        // Locked custom-profile KFZW still yields to a calibrated exact-description "KFZW" table
        val flatProfileYieldsExactDescSnap = domain.model.simulator.plant.EcuCalibrationSnapshot.fromMapList(
            mapList = listOf(looseFlatKfzw, kfzwDescOnly),
            platform = EcuPlatform.ME7,
            label = "kfzw-flat-profile-yields-to-exact-desc",
            profile = looseProfile
        )
        assertEquals(46.5, assertNotNull(flatProfileYieldsExactDescSnap.kfzw).zAxis[1][1], 1e-6)
        // Invalid or erased/zeroed KFZW (1D, - ADV, out-of-range, 0xFF=-0.75°, 0x00=0.0°) with no valid KFZW returns null in BOTH canonical & snapshot!
        assertNull(
            domain.model.simulator.plant.EcuCalibrationSnapshot.fromMapList(
                mapList = listOf(kfzw1x2Profile),
                platform = EcuPlatform.ME7,
                label = "sole-1d-kfzw-null"
            ).kfzw
        )
        val kfzwAdvFlat15 = def2d("KFZW - Sport - ADV", "KFZW", "gradKW", 0xE8302) to
            Map3d(rpm, load, arrayOf(arrayOf(15.0, 15.0), arrayOf(15.0, 15.0)))
        assertNull(
            domain.model.simulator.plant.EcuCalibrationSnapshot.fromMapList(
                mapList = listOf(kfzwAdvFlat15),
                platform = EcuPlatform.ME7,
                label = "sole-adv-kfzw-null",
                profile = advProfile
            ).kfzw
        )
        assertNull(
            domain.model.simulator.plant.EcuCalibrationSnapshot.fromMapList(
                mapList = listOf(exactTitleShadowKfzw),
                platform = EcuPlatform.ME7,
                label = "sole-unpatched-kfzw-null"
            ).kfzw
        )
        for (erasedKfzw in listOf(exactFlatKfzw, kfzwZeroFlatShadow, kfzwErasedShadow)) {
            for (useDefaultProfile in listOf(false, true)) {
                val erasedSnap = if (useDefaultProfile) {
                    domain.model.simulator.plant.EcuCalibrationSnapshot.fromMapList(
                        mapList = listOf(erasedKfzw),
                        platform = EcuPlatform.ME7,
                        label = "sole-erased-kfzw-default"
                    )
                } else {
                    domain.model.simulator.plant.EcuCalibrationSnapshot.fromMapList(
                        mapList = listOf(erasedKfzw),
                        platform = EcuPlatform.ME7,
                        label = "sole-erased-kfzw-null",
                        profile = null
                    )
                }
                assertNull(erasedSnap.kfzw, "Sole erased/zeroed KFZW (${erasedKfzw.first.tableDescription}) must return null in snapshot")
            }
        }
        val looseErasedKfzw = def2d("TIMING_CUSTOM", "Erased custom", "deg", 0x2E102) to exactFlatKfzw.second
        assertNull(
            domain.model.simulator.plant.EcuCalibrationSnapshot.fromMapList(
                mapList = listOf(looseErasedKfzw),
                platform = EcuPlatform.ME7,
                label = "sole-erased-custom-profile-kfzw-null",
                profile = looseProfile
            ).kfzw
        )
        assertNull(me7Catalog.resolveCanonicalMap("KFZW", listOf(kfzwAdvFlat15)))
        assertNull(me7Catalog.resolveCanonicalMap("KFZW", listOf(kfzw1x2)))
        assertNull(me7Catalog.resolveCanonicalMap("KFZW", listOf(exactTitleShadowKfzw)))
        assertNull(me7Catalog.resolveCanonicalMap("KFZW", listOf(kfzwHighOnlyInvalid)))
        assertNull(me7Catalog.resolveCanonicalMap("KFZW", listOf(kfzwErasedShadow)))
    }

    @Test
    fun `Me7MapCatalog resolveKrkte filters flow aliases without relying on ms unit and honors preferExplicitPairs`() {
        val me7Catalog = EcuModules.forPlatform(EcuPlatform.ME7).mapCatalog
        fun scalarDef(title: String, unit: String, addr: Int, eq: String = "0.000111 * X"): TableDefinition =
            TableDefinition(title, title, null, null, AxisDefinition("z", 0x02, addr, 1, 16, 1, 1, unit, eq, "X", emptyList()))

        val scalar1 = { v: Double -> Map3d(emptyArray(), emptyArray(), arrayOf(arrayOf(v))) }
        val krkte2d = TableDefinition(
            "KRKTE", "2D decoy",
            AxisDefinition("x", 0x02, 0x10, 2, 16, 1, 2, "", "X", "X", emptyList()),
            AxisDefinition("y", 0x02, 0x20, 2, 16, 2, 1, "", "X", "X", emptyList()),
            AxisDefinition("z", 0x02, 0x30, 4, 16, 2, 2, "ms/%", "X", "X", emptyList())
        ) to Map3d(arrayOf(1.0, 2.0), arrayOf(1.0, 2.0), arrayOf(arrayOf(0.08, 0.08), arrayOf(0.08, 0.08)))
        val krkte1x2 = TableDefinition(
            "KRKTE", "1x2 decoy",
            AxisDefinition("x", 0x02, 0x14, 2, 16, 1, 2, "", "X", "X", emptyList()),
            null,
            AxisDefinition("z", 0x02, 0x34, 2, 16, 1, 2, "ms/%", "X", "X", emptyList())
        ) to Map3d(arrayOf(1.0, 2.0), emptyArray(), arrayOf(arrayOf(0.08, 0.09)))
        val krkte2x1 = TableDefinition(
            "KRKTE", "2x1 decoy",
            null,
            AxisDefinition("y", 0x02, 0x24, 2, 16, 2, 1, "", "X", "X", emptyList()),
            AxisDefinition("z", 0x02, 0x36, 2, 16, 2, 1, "ms/%", "X", "X", emptyList())
        ) to Map3d(emptyArray(), arrayOf(1.0, 2.0), arrayOf(arrayOf(0.08), arrayOf(0.09)))
        val krkteCc = scalarDef("KRKTE", "cc/min", 0x1C2BC, "307432 * X") to scalar1(550.0)
        val krkteCcInRange = scalarDef("KRKTE", "CC/MIN", 0x1C2B9, "1 * X") to scalar1(0.5)
        val krkteLb = scalarDef("KRKTE", "LB/HR", 0x1C2BA, "50 * X") to scalar1(0.5)
        val krkteGmin = scalarDef("KRKTE", "G/MIN", 0x1C2BB, "50 * X") to scalar1(0.5)
        val krkteTiny = scalarDef("KRKTE", "-", 0x1C2B8) to scalar1(0.0005)
        val krkteNan = scalarDef("KRKTE", "-", 0x1C2BD) to scalar1(Double.NaN)
        val krkteHuge = scalarDef("KRKTE", "-", 0x1C2BE) to scalar1(12.5)
        val krkteAdv = scalarDef("KRKTE - ADV", "ms/%", 0xE8900) to scalar1(0.0650)
        val krkteBracketed = scalarDef("[KRKTE]", "ms/%", 0x1C2B0) to scalar1(0.0780)
        val krkteUnitlessValid = scalarDef("KRKTE", "-", 0x1C2BF) to scalar1(0.0755)
        val krkteMsValid = scalarDef("KRKTE", "ms/%", 0x1C2C0) to scalar1(0.0835)

        // Even WITHOUT an "ms" unit string, nonFlowAlias must filter 2D/1x2/2x1/cc/lb/g-min/tiny/NaN/out-of-range and pick 0x1C2BF
        val resolvedUnitless = assertNotNull(
            me7Catalog.resolveCanonicalMap(
                "KRKTE",
                listOf(krkte2d, krkte1x2, krkte2x1, krkteCc, krkteCcInRange, krkteLb, krkteGmin, krkteTiny, krkteNan, krkteHuge, krkteUnitlessValid)
            )
        )
        assertEquals(0x1C2BF, resolvedUnitless.first.zAxis.address)

        // nonAdv tested against non-exact [KRKTE] (so exact-title tie-breaker cannot mask nonAdv!)
        assertEquals(
            0x1C2B0,
            assertNotNull(me7Catalog.resolveCanonicalMap("KRKTE", listOf(krkteAdv, krkteBracketed))).first.zAxis.address,
            "[KRKTE] must beat 'KRKTE - ADV' without exact-title tie-breaking"
        )
        // Exact-title tie-breaker tested independently: valid exact "KRKTE" beats earlier non-exact "[KRKTE]"
        assertEquals(
            0x1C2C0,
            assertNotNull(me7Catalog.resolveCanonicalMap("KRKTE", listOf(krkteBracketed, krkteMsValid))).first.zAxis.address,
            "Exact 'KRKTE' must beat earlier bracketed '[KRKTE]'"
        )
        // Sole - ADV KRKTE and empty list return null (never leak - ADV or cc/min aliases from canonical lookup)
        assertNull(me7Catalog.resolveCanonicalMap("KRKTE", listOf(krkteAdv)))
        assertNull(me7Catalog.resolveCanonicalMap("KRKTE", emptyList()))

        // EcuCalibrationSnapshot (with default MBox profile AND profile=null) must skip cc/min alias AND out-of-range unitless KRKTE independently
        val snapDefaultKrkte = domain.model.simulator.plant.EcuCalibrationSnapshot.fromMapList(
            mapList = listOf(krkteCcInRange, krkteAdv, krkteUnitlessValid),
            platform = EcuPlatform.ME7,
            label = "me7-krkte-cc-unit-rejected"
        )
        assertEquals(0.0755, assertNotNull(snapDefaultKrkte.krkte), 1e-6)
        val snapRangeKrkte = domain.model.simulator.plant.EcuCalibrationSnapshot.fromMapList(
            mapList = listOf(krkteHuge, krkteUnitlessValid),
            platform = EcuPlatform.ME7,
            label = "me7-krkte-range-rejected"
        )
        assertEquals(0.0755, assertNotNull(snapRangeKrkte.krkte), 1e-6)
        val snapNoProfileKrkte = domain.model.simulator.plant.EcuCalibrationSnapshot.fromMapList(
            mapList = listOf(krkteCc, krkteAdv, krkteUnitlessValid),
            platform = EcuPlatform.ME7,
            label = "me7-krkte-no-profile",
            profile = null
        )
        assertEquals(0.0755, assertNotNull(snapNoProfileKrkte.krkte), 1e-6)

        // Profile matching 2D KRKTE (non-scalar, [0][0]=0.08) or KRKTE - ADV (0.0650) is rejected in favor of scalar primary (0.0755)
        val snap2dKrkte = domain.model.simulator.plant.EcuCalibrationSnapshot.fromMapList(
            mapList = listOf(krkte2d, krkteUnitlessValid),
            platform = EcuPlatform.ME7,
            label = "me7-krkte-2d-profile-rejected"
        )
        assertEquals(0.0755, assertNotNull(snap2dKrkte.krkte), 1e-6)
        val krkteAdvProfile = data.profile.ConfigurationProfile(
            name = "KRKTE ADV profile",
            mapDefinitions = mapOf("KRKTE" to data.profile.MapDefinitionRef("KRKTE - ADV", "KRKTE - ADV", "ms/%"))
        )
        val snapAdvKrkte = domain.model.simulator.plant.EcuCalibrationSnapshot.fromMapList(
            mapList = listOf(krkteAdv, krkteUnitlessValid),
            platform = EcuPlatform.ME7,
            label = "me7-krkte-adv-profile-rejected",
            profile = krkteAdvProfile
        )
        assertEquals(0.0755, assertNotNull(snapAdvKrkte.krkte), 1e-6)

        // When both unitless and ms/% valid scalars exist, ms/% wins
        val resolvedMs = assertNotNull(
            me7Catalog.resolveCanonicalMap("KRKTE", listOf(krkteCc, krkteUnitlessValid, krkteMsValid))
        )
        assertEquals(0x1C2C0, resolvedMs.first.zAxis.address)

        // KRKTE(ms/%), KRKATE, and description-only KRKTE beat cc/min flow aliases in both canonical & snapshot resolution
        val krkteCcParen = scalarDef("KRKTE (cc/min)", "cc/min", 0x1C2B1, "307432 * X") to scalar1(440.0)
        val krkteParenMs = scalarDef("KRKTE(ms/%)", "ms/%", 0x1C2C1) to scalar1(0.0835)
        val krkateValid = scalarDef("KRKATE", "ms/%", 0x1C2C2) to scalar1(0.0835)
        val krkteDescOnly = TableDefinition("Injector constant", "KRKTE", null, null, AxisDefinition("z", 0x02, 0x1C2C3, 1, 16, 1, 1, "ms/%", "0.000111 * X", "X", emptyList())) to scalar1(0.0835)
        val krkateDescOnly = TableDefinition("Injector constant", "KRKATE", null, null, AxisDefinition("z", 0x02, 0x1C2D6, 1, 16, 1, 1, "ms/%", "0.000111 * X", "X", emptyList())) to scalar1(0.0835)
        for (validKrkte in listOf(krkteParenMs, krkateValid, krkteDescOnly, krkateDescOnly)) {
            assertEquals(
                validKrkte.first.zAxis.address,
                assertNotNull(me7Catalog.resolveCanonicalMap("KRKTE", listOf(krkteCcParen, validKrkte))).first.zAxis.address
            )
            val snapValidKrkte = domain.model.simulator.plant.EcuCalibrationSnapshot.fromMapList(
                mapList = listOf(krkteCcParen, validKrkte),
                platform = EcuPlatform.ME7,
                label = "me7-krkte-alt-naming"
            )
            assertEquals(0.0835, assertNotNull(snapValidKrkte.krkte), 1e-6)
        }
        // Exact "KRKATE" beats earlier non-exact "[KRKTE]", and canonical resolveCanonicalMap("KRKATE") rejects cc/min aliases!
        assertEquals(
            0x1C2C2,
            assertNotNull(me7Catalog.resolveCanonicalMap("KRKTE", listOf(krkteBracketed, krkateValid))).first.zAxis.address
        )
        assertEquals(
            0x1C2C2,
            assertNotNull(me7Catalog.resolveCanonicalMap("KRKATE", listOf(krkteCc, krkateValid))).first.zAxis.address
        )
        // Custom profile keyed by "KRKATE" resolves in snapshot (and skips invalid cc/min profile KRKATE)
        val krkateCustomScalar = scalarDef("Custom Inj Const", "ms/%", 0x1C2CB) to scalar1(0.071)
        val krkateProfile = data.profile.ConfigurationProfile(
            name = "Custom-KRKATE",
            mapDefinitions = mapOf("KRKATE" to data.profile.MapDefinitionRef("Custom Inj Const", "Custom Inj Const", "ms/%"))
        )
        assertEquals(
            0.071,
            assertNotNull(
                domain.model.simulator.plant.EcuCalibrationSnapshot.fromMapList(
                    mapList = listOf(krkteCc, krkateCustomScalar),
                    platform = EcuPlatform.ME7,
                    label = "me7-krkate-profile-resolved",
                    profile = krkateProfile
                ).krkte
            ),
            1e-6
        )
        val krkateBadProfile = data.profile.ConfigurationProfile(
            name = "Bad-KRKATE",
            mapDefinitions = mapOf(
                "KRKTE" to data.profile.MapDefinitionRef("KRKTE (cc/min)", "KRKTE (cc/min)", "cc/min"),
                "KRKATE" to data.profile.MapDefinitionRef("Custom Inj Const", "Custom Inj Const", "ms/%")
            )
        )
        assertEquals(
            0.071,
            assertNotNull(
                domain.model.simulator.plant.EcuCalibrationSnapshot.fromMapList(
                    mapList = listOf(krkteCcParen, krkateCustomScalar),
                    platform = EcuPlatform.ME7,
                    label = "me7-bad-krkte-profile-falls-through-to-krkate-profile",
                    profile = krkateBadProfile
                ).krkte
            ),
            1e-6
        )
        val krkateInvalidProfile = data.profile.ConfigurationProfile(
            name = "Invalid-KRKATE",
            mapDefinitions = mapOf("KRKATE" to data.profile.MapDefinitionRef("KRKTE (cc/min)", "KRKTE (cc/min)", "cc/min"))
        )
        assertEquals(
            0.0835,
            assertNotNull(
                domain.model.simulator.plant.EcuCalibrationSnapshot.fromMapList(
                    mapList = listOf(krkteCcParen, krkateValid),
                    platform = EcuPlatform.ME7,
                    label = "me7-invalid-krkate-profile-rejected",
                    profile = krkateInvalidProfile
                ).krkte
            ),
            1e-6
        )
        // Snapshot never lets an invalid exact "KRKTE" (cc/min) OR "KRKTE (cc/min)" OR - ADV fallback resurrect via
        // byProfile/fallback and shadow valid non-prefix KRKTE/KRKATE/desc scalars (preferring ms/% over unitless,
        // skipping codewords, axis pointers, 2D tables, substring false positives like FKRKTEMB/KRKTE2, and foreign
        // Bosch symbols like TEMIN); returns null when no valid KRKTE scalar exists!
        val krkteCwMs = scalarDef("CW_KRKTE", "ms/%", 0x1C2C5) to scalar1(0.05)
        val krkteAxisMs = TableDefinition("Axis: KRKTE", "x axis", null, null, AxisDefinition("z", 0x02, 0x1C2C7, 1, 16, 1, 1, "ms/%", "0.000111 * X", "X", emptyList())) to scalar1(0.06)
        val krkte2dMs = TableDefinition(
            "My KRKTE 2D", "2D",
            AxisDefinition("x", 0x02, 0x16, 2, 16, 1, 2, "", "X", "X", emptyList()),
            AxisDefinition("y", 0x02, 0x26, 2, 16, 2, 1, "", "X", "X", emptyList()),
            AxisDefinition("z", 0x02, 0x38, 4, 16, 2, 2, "ms/%", "X", "X", emptyList())
        ) to Map3d(arrayOf(1.0, 2.0), arrayOf(1.0, 2.0), arrayOf(arrayOf(0.06, 0.06), arrayOf(0.06, 0.06)))
        val krkteFallbackUnitless = TableDefinition("Alt KRKTE scalar", "unitless", null, null, AxisDefinition("z", 0x02, 0x1C2C8, 1, 16, 1, 1, "-", "0.000111 * X", "X", emptyList())) to scalar1(0.091)
        val krkteCcOnlyWithFallback = TableDefinition("Primary Fueling KRKTE", "ms", null, null, AxisDefinition("z", 0x02, 0x1C2C4, 1, 16, 1, 1, "ms/%", "0.000111 * X", "X", emptyList())) to scalar1(0.0835)
        val krkateContainsMs = TableDefinition("Primary Fueling KRKATE", "ms", null, null, AxisDefinition("z", 0x02, 0x1C2C9, 1, 16, 1, 1, "ms/%", "0.000111 * X", "X", emptyList())) to scalar1(0.0835)
        val krkteDescContainsMs = TableDefinition("FUEL Injector Constant", "KRKTE - Conversion of relative fuel mass", null, null, AxisDefinition("z", 0x02, 0x1C2C6, 1, 16, 1, 1, "ms/%", "0.000111 * X", "X", emptyList())) to scalar1(0.0835)
        val krkteBracketDescMs = TableDefinition("INJECTOR Scaling", "[KRKTE] ms/%", null, null, AxisDefinition("z", 0x02, 0x1C2D1, 1, 16, 1, 1, "ms/%", "0.000111 * X", "X", emptyList())) to scalar1(0.0835)
        val krktePaddedDescMs = TableDefinition("Injector Scaling Padded", "  KRKTE - Padded desc", null, null, AxisDefinition("z", 0x02, 0x1C2D7, 1, 16, 1, 1, "ms/%", "0.000111 * X", "X", emptyList())) to scalar1(0.0835)
        val krkateDescContainsMs = TableDefinition("Injector Scaling", "KRKATE ms/%", null, null, AxisDefinition("z", 0x02, 0x1C2CC, 1, 16, 1, 1, "ms/%", "0.000111 * X", "X", emptyList())) to scalar1(0.083)
        val fkrktembDecoy = TableDefinition("FKRKTEMB", "Enrichment factor", null, null, AxisDefinition("z", 0x02, 0x1C2CD, 1, 16, 1, 1, "-", "X", "X", emptyList())) to scalar1(1.0)
        val fkrktembDescKrkteDecoy = TableDefinition("FKRKTEMB", "KRKTE - enrichment factor", null, null, AxisDefinition("z", 0x02, 0x1C2D8, 1, 16, 1, 1, "ms/%", "X", "X", emptyList())) to scalar1(1.0)
        val fkrktePrefixDecoy = TableDefinition("FKRKTE", "Prefix-only factor", null, null, AxisDefinition("z", 0x02, 0x1C2D0, 1, 16, 1, 1, "-", "X", "X", emptyList())) to scalar1(1.0)
        val altUnderscoreKrkteDecoy = TableDefinition("Fuel ALT_KRKTE", "Underscore-prefix factor", null, null, AxisDefinition("z", 0x02, 0x1C2D2, 1, 16, 1, 1, "ms/%", "X", "X", emptyList())) to scalar1(0.50)
        val suffixUnderscoreKrkteDecoy = TableDefinition("Fuel KRKTE_ALT", "Underscore-suffix factor", null, null, AxisDefinition("z", 0x02, 0x1C2D3, 1, 16, 1, 1, "ms/%", "X", "X", emptyList())) to scalar1(0.50)
        val bareKrkteAltDecoy = TableDefinition("KRKTE_ALT", "Alternate KRKTE variant", null, null, AxisDefinition("z", 0x02, 0x1C2D9, 1, 16, 1, 1, "ms/%", "X", "X", emptyList())) to scalar1(0.50)
        val bareKrkateAltDecoy = TableDefinition("KRKATE_ALT", "Alternate KRKATE variant", null, null, AxisDefinition("z", 0x02, 0x1C2DA, 1, 16, 1, 1, "ms/%", "X", "X", emptyList())) to scalar1(0.50)
        val krkte2Decoy = TableDefinition("KRKTE2", "Secondary bank", null, null, AxisDefinition("z", 0x02, 0x1C2CE, 1, 16, 1, 1, "ms", "X", "X", emptyList())) to scalar1(0.50)
        val krkte2ExactDescDecoy = TableDefinition("KRKTE2", "KRKTE", null, null, AxisDefinition("z", 0x02, 0x1C2DB, 1, 16, 1, 1, "ms/%", "X", "X", emptyList())) to scalar1(0.50)
        val krkate2ExactDescDecoy = TableDefinition("KRKATE2", "KRKATE", null, null, AxisDefinition("z", 0x02, 0x1C2DC, 1, 16, 1, 1, "ms/%", "X", "X", emptyList())) to scalar1(0.50)
        val krkteOver2Decoy = scalarDef("KRKTE", "ms/%", 0x1C2DD) to scalar1(2.5)
        val krkateCcDecoy = scalarDef("KRKATE", "cc/min", 0x1C2DE, "307432 * X") to scalar1(550.0)
        val krkateAdvDecoy = scalarDef("KRKATE - ADV", "ms/%", 0x1C2DF) to scalar1(0.0650)
        val krkatePfiCcDecoy = scalarDef("KRKATEPFI", "cc/min", 0x1C2E0, "307432 * X") to scalar1(550.0)
        val krkte2DescDecoy = TableDefinition("Alt fuel", "KRKTE2 ms/%", null, null, AxisDefinition("z", 0x02, 0x1C2D4, 1, 16, 1, 1, "ms/%", "X", "X", emptyList())) to scalar1(0.50)
        val krkteAltDescDecoy = TableDefinition("Alt fuel 2", "KRKTE_ALT ms/%", null, null, AxisDefinition("z", 0x02, 0x1C2D5, 1, 16, 1, 1, "ms/%", "X", "X", emptyList())) to scalar1(0.50)
        val teminDescMention = TableDefinition("TEMIN", "Minimum injection time after KRKTE", null, null, AxisDefinition("z", 0x02, 0x1C2CA, 1, 16, 1, 1, "ms", "X", "X", emptyList())) to scalar1(0.50)
        val minInjDescMention = TableDefinition("Fuel Scaling Factor", "KRKTE - alternate scaling", null, null, AxisDefinition("z", 0x02, 0x1C2CF, 1, 16, 1, 1, "ms", "X", "X", emptyList())) to scalar1(0.50)
        val krkteAxisPrefixDecoy = TableDefinition("KRKTE Axis", "x axis", null, null, AxisDefinition("z", 0x02, 0x1C2E3, 1, 16, 1, 1, "ms/%", "X", "X", emptyList())) to scalar1(0.06)
        val krkteRejects = listOf(krkteAxisPrefixDecoy, fkrktembDecoy, fkrktembDescKrkteDecoy, fkrktePrefixDecoy, altUnderscoreKrkteDecoy, suffixUnderscoreKrkteDecoy, bareKrkteAltDecoy, bareKrkateAltDecoy, krkte2Decoy, krkte2ExactDescDecoy, krkate2ExactDescDecoy, krkteOver2Decoy, krkateCcDecoy, krkateAdvDecoy, krkatePfiCcDecoy, krkte2DescDecoy, krkteAltDescDecoy, teminDescMention)
        assertNull(me7Catalog.resolveCanonicalMap("KRKTE", krkteRejects))
        assertNull(me7Catalog.resolveCanonicalMap("KRKATE", krkteRejects))
        val rejectedKrkteSnap = domain.model.simulator.plant.EcuCalibrationSnapshot.fromMapList(
            mapList = krkteRejects,
            platform = EcuPlatform.ME7,
            label = "me7-krkte-false-positive-decoys-null",
            profile = null
        )
        assertNull(rejectedKrkteSnap.krkte)
        assertNull(rejectedKrkteSnap.krktePfi, "krkteAuthoritative=true must prevent rejected KRKATEPFI leaking into krktePfi")
        assertNull(rejectedKrkteSnap.krkteGdi, "krkteAuthoritative=true must prevent rejected KRKATE leaking into krkteGdi")
        assertNull(rejectedKrkteSnap.effectiveKrkte, "Rejected KRKATE/KRKATEPFI must never leak into effectiveKrkte")
        // Valid KRKTE alongside rejected KRKATE cc/min alias must keep krkteGdi/krktePfi null on port-injected ME7
        val me7WithRejectedKrkateSnap = domain.model.simulator.plant.EcuCalibrationSnapshot.fromMapList(
            mapList = listOf(krkateCcDecoy, krkatePfiCcDecoy, bareKrkteAltDecoy, krkteCcOnlyWithFallback),
            platform = EcuPlatform.ME7,
            label = "me7-valid-krkte-no-gdi-leak",
            profile = null
        )
        assertEquals(0.0835, assertNotNull(me7WithRejectedKrkateSnap.krkte), 1e-6)
        assertNull(me7WithRejectedKrkateSnap.krkteGdi)
        assertNull(me7WithRejectedKrkateSnap.krktePfi)
        // Non-authoritative MED17 still populates krktePfi and krkteGdi via fallback scalar resolution
        val med17PfiScalar = scalarDef("KRKTE_PFI", "ms/%", 0x1C2E1) to scalar1(0.045)
        val med17GdiScalar = scalarDef("KRKTE_GDI", "ms/%", 0x1C2E2) to scalar1(0.032)
        val med17DualSnap = domain.model.simulator.plant.EcuCalibrationSnapshot.fromMapList(
            mapList = listOf(med17PfiScalar, med17GdiScalar),
            platform = EcuPlatform.MED17,
            label = "med17-non-authoritative-krkte-pfi-gdi",
            profile = null
        )
        assertEquals(0.045, assertNotNull(med17DualSnap.krktePfi), 1e-6)
        assertEquals(0.032, assertNotNull(med17DualSnap.krkteGdi), 1e-6)
        assertEquals(0x1C2D1, assertNotNull(me7Catalog.resolveCanonicalMap("KRKTE", listOf(krkteBracketDescMs))).first.zAxis.address)
        assertEquals(0x1C2D7, assertNotNull(me7Catalog.resolveCanonicalMap("KRKTE", listOf(krktePaddedDescMs))).first.zAxis.address)
        assertEquals(0x1C2CC, assertNotNull(me7Catalog.resolveCanonicalMap("KRKTE", listOf(fkrktembDecoy, bareKrkteAltDecoy, teminDescMention, krkateDescContainsMs))).first.zAxis.address)
        assertEquals(
            0.083,
            assertNotNull(
                domain.model.simulator.plant.EcuCalibrationSnapshot.fromMapList(
                    mapList = listOf(fkrktembDecoy, teminDescMention, krkateDescContainsMs),
                    platform = EcuPlatform.ME7,
                    label = "me7-krkate-desc-fallback",
                    profile = null
                ).krkte
            ),
            1e-6
        )
        for (badKrkte in listOf(krkteCc, krkteCcInRange, krkteCcParen, krkteAdv)) {
            for (useDefaultProfile in listOf(false, true)) {
                val snapFallbackKrkte = if (useDefaultProfile) {
                    domain.model.simulator.plant.EcuCalibrationSnapshot.fromMapList(
                        mapList = listOf(badKrkte, fkrktembDecoy, teminDescMention, minInjDescMention, krkteCwMs, krkteAxisMs, krkte2dMs, krkteFallbackUnitless, krkteCcOnlyWithFallback),
                        platform = EcuPlatform.ME7,
                        label = "me7-krkte-no-invalid-shadow-default"
                    )
                } else {
                    domain.model.simulator.plant.EcuCalibrationSnapshot.fromMapList(
                        mapList = listOf(badKrkte, fkrktembDecoy, teminDescMention, minInjDescMention, krkteCwMs, krkteAxisMs, krkte2dMs, krkteFallbackUnitless, krkteCcOnlyWithFallback),
                        platform = EcuPlatform.ME7,
                        label = "me7-krkte-no-invalid-shadow-null",
                        profile = null
                    )
                }
                assertEquals(0.0835, assertNotNull(snapFallbackKrkte.krkte), 1e-6)
            }
        }
        val snapKrkateContains = domain.model.simulator.plant.EcuCalibrationSnapshot.fromMapList(
            mapList = listOf(krkteCc, fkrktembDecoy, teminDescMention, minInjDescMention, krkteCwMs, krkteAxisMs, krkte2dMs, krkateContainsMs),
            platform = EcuPlatform.ME7,
            label = "me7-krkate-contains-preferred"
        )
        assertEquals(0.0835, assertNotNull(snapKrkateContains.krkte), 1e-6)
        val snapDescContainsKrkte = domain.model.simulator.plant.EcuCalibrationSnapshot.fromMapList(
            mapList = listOf(krkteCc, krkteCwMs, krkteAxisMs, krkte2dMs, krkteDescContainsMs),
            platform = EcuPlatform.ME7,
            label = "me7-krkte-desc-contains-preferred"
        )
        assertEquals(0.0835, assertNotNull(snapDescContainsKrkte.krkte), 1e-6)
        // Unitless non-prefix fallback still resolves when no ms/% scalar exists
        val snapUnitlessContainsKrkte = domain.model.simulator.plant.EcuCalibrationSnapshot.fromMapList(
            mapList = listOf(krkteCc, krkteFallbackUnitless),
            platform = EcuPlatform.ME7,
            label = "me7-krkte-unitless-contains"
        )
        assertEquals(0.091, assertNotNull(snapUnitlessContainsKrkte.krkte), 1e-6)
        // Sole cc/min flow alias or - ADV returns null in snapshot (never resurrects 550 cc/min as ms/%)
        for (soleBad in listOf(krkteCc, krkteCcInRange, krkteAdv)) {
            assertNull(
                domain.model.simulator.plant.EcuCalibrationSnapshot.fromMapList(
                    mapList = listOf(soleBad),
                    platform = EcuPlatform.ME7,
                    label = "sole-invalid-krkte-default"
                ).krkte
            )
            assertNull(
                domain.model.simulator.plant.EcuCalibrationSnapshot.fromMapList(
                    mapList = listOf(soleBad),
                    platform = EcuPlatform.ME7,
                    label = "sole-invalid-krkte-null",
                    profile = null
                ).krkte
            )
        }

        // Canonical KRKTE agrees with snapshot: skips cc/min flow alias in favor of valid non-prefix ms/% KRKTE,
        // prefers primary "KRKTE(ms/%)" and exact-description "KRKTE" ahead of earlier non-prefix fallback,
        // and returns null (never leaks cc/min alias) when only flow-rate aliases exist!
        assertEquals(
            0x1C2C4,
            assertNotNull(me7Catalog.resolveCanonicalMap("KRKTE", listOf(krkteCc, krkteCwMs, krkteAxisMs, krkte2dMs, krkteFallbackUnitless, krkteCcOnlyWithFallback))).first.zAxis.address
        )
        assertEquals(
            0x1C2C1,
            assertNotNull(me7Catalog.resolveCanonicalMap("KRKTE", listOf(krkteCcOnlyWithFallback, krkteParenMs))).first.zAxis.address,
            "Canonical 'KRKTE(ms/%)' must beat earlier non-prefix 'Primary Fueling KRKTE'"
        )
        assertEquals(
            0x1C2C3,
            assertNotNull(me7Catalog.resolveCanonicalMap("KRKTE", listOf(krkteCcOnlyWithFallback, krkteDescOnly))).first.zAxis.address,
            "Canonical exact-description 'KRKTE' must beat earlier non-prefix 'Primary Fueling KRKTE'"
        )
        assertNull(me7Catalog.resolveCanonicalMap("KRKTE", listOf(krkteCc)))

        // preferExplicitPairs=true must preserve caller-supplied pairs even when mapList/selectedMaps hold competing defs
        fun def2d(title: String, desc: String, addr: Int, xEq: String, zEq: String): TableDefinition = TableDefinition(
            title, desc,
            AxisDefinition("x", 0x02, addr - 0x20, 2, 16, 1, 2, "hPa", xEq, "X", emptyList()),
            AxisDefinition("y", 0x02, addr - 0x10, 2, 16, 2, 1, "1/min", "0.25 * X", "X", emptyList()),
            AxisDefinition("z", 0x02, addr, 4, 16, 2, 2, "%", zEq, "X", emptyList())
        )
        val imx5120 = def2d("KFLDIMX (5120)", "5120", 0x2000, "0.078125 * X", "0.005 * X") to
            Map3d(arrayOf(500.0, 1000.0), arrayOf(2000.0, 4000.0), arrayOf(arrayOf(60.0, 70.0), arrayOf(65.0, 75.0)))
        val imxExplicit = def2d("KFLDIMX", "Stock", 0x2100, "0.039063 * X", "0.005 * X") to
            Map3d(arrayOf(250.0, 500.0), arrayOf(2000.0, 4000.0), arrayOf(arrayOf(40.0, 50.0), arrayOf(45.0, 55.0)))
        // Distinct physical KFURL values: slot=0.22 native (halved to 0.11) vs explicit=0.13 2x-slope (kept at 0.13)
        val kfurlSlot = scalarDef("KFURL (Slot)", "%/hPa", 0x3000, "0.00000457763671875 * X") to scalar1(0.22)
        val kfurlExplicit = scalarDef("KFURL (Explicit)", "%/hPa", 0x3100, "0.000003 * X") to scalar1(0.13)
        val q0Slot = def2d("KFLDRQ0 (Slot)", "Slot", 0x4000, "10.0 * X", "0.05 * X") to
            Map3d(arrayOf(100.0, 200.0), arrayOf(2000.0, 4000.0), arrayOf(arrayOf(10.0, 10.0), arrayOf(10.0, 10.0)))
        val q0Explicit = def2d("KFLDRQ0 (Explicit)", "Exp", 0x4100, "10.0 * X", "0.05 * X") to
            Map3d(arrayOf(100.0, 200.0), arrayOf(2000.0, 4000.0), arrayOf(arrayOf(4.0, 4.0), arrayOf(4.0, 4.0)))
        val q1Slot = def2d("KFLDRQ1 (Slot)", "Slot", 0x4200, "10.0 * X", "0.05 * X") to q0Slot.second
        val q1Explicit = def2d("KFLDRQ1 (Explicit)", "Exp", 0x4300, "10.0 * X", "0.05 * X") to q0Explicit.second
        val q2Map5120 = def2d("KFLDRQ2 (5120)", "5120", 0x4400, "20.0 * X", "0.025 * X") to q0Slot.second
        val q2Explicit = def2d("KFLDRQ2 (Explicit)", "Exp", 0x4500, "10.0 * X", "0.05 * X") to q0Explicit.second

        val competingList = listOf(imx5120, imxExplicit, kfurlSlot, kfurlExplicit, q0Slot, q0Explicit, q1Slot, q1Explicit, q2Map5120, q2Explicit)
        val competingSlots = mapOf(
            domain.port.CalibrationMapSlot.KFLDIMX.storageKey to data.project.MapAssignment(imx5120.first.tableName, imx5120.first.tableDescription, "%"),
            domain.port.CalibrationMapSlot.KFURL.storageKey to data.project.MapAssignment(kfurlSlot.first.tableName, kfurlSlot.first.tableDescription, "%/hPa"),
            domain.port.CalibrationMapSlot.KFLDRQ0.storageKey to data.project.MapAssignment(q0Slot.first.tableName, q0Slot.first.tableDescription, "%"),
            domain.port.CalibrationMapSlot.KFLDRQ1.storageKey to data.project.MapAssignment(q1Slot.first.tableName, q1Slot.first.tableDescription, "%"),
            domain.port.CalibrationMapSlot.KFLDRQ2.storageKey to data.project.MapAssignment(q2Map5120.first.tableName, q2Map5120.first.tableDescription, "%"),
        )

        val explicitNorm = me7Catalog.normalizeOptimizerMaps(
            mapList = competingList,
            kfldimxPair = imxExplicit,
            kfurlPair = kfurlExplicit,
            kfldrq0Pair = q0Explicit,
            kfldrq1Pair = q1Explicit,
            kfldrq2Pair = q2Explicit,
            hack5120 = true,
            selectedMaps = competingSlots,
            preferExplicitPairs = true,
        )
        assertEquals(0x2100, assertNotNull(explicitNorm.kfldimxPair).first.zAxis.address)
        assertEquals(0.13, assertNotNull(explicitNorm.kfurlForAnalysis).zAxis[0][0], 1e-6)
        assertEquals(1.0, explicitNorm.kfurlZScale, 1e-6)
        assertEquals(0.13, explicitNorm.normalizeKfurlScalar(0.13, 0.13), 1e-6)
        // With 2x-slope KFURL present (kfurlZScale == 1.0, resolvedKfurlPair != null):
        // - stale/manual ECU scalar > 0.17 not matching rawAuto halves (0.19 -> 0.095)
        // - scalar matching an un-halved 2x-slope map's rawAuto stays consistent (0.19 -> 0.19)
        assertEquals(0.095, explicitNorm.normalizeKfurlScalar(0.19, null), 1e-6)
        assertEquals(0.19, explicitNorm.normalizeKfurlScalar(0.19, 0.19), 1e-6)
        assertEquals(0x4100, assertNotNull(explicitNorm.kfldrq0.pair).first.zAxis.address)
        assertEquals(0x4300, assertNotNull(explicitNorm.kfldrq1.pair).first.zAxis.address)
        assertEquals(0x4500, assertNotNull(explicitNorm.kfldrq2.pair).first.zAxis.address)

        val autoNorm = me7Catalog.normalizeOptimizerMaps(
            mapList = competingList,
            kfldimxPair = imxExplicit,
            kfurlPair = kfurlExplicit,
            kfldrq0Pair = q0Explicit,
            kfldrq1Pair = q1Explicit,
            kfldrq2Pair = q2Explicit,
            hack5120 = true,
            selectedMaps = competingSlots,
            preferExplicitPairs = false,
        )
        assertEquals(0x2000, assertNotNull(autoNorm.kfldimxPair).first.zAxis.address)
        assertEquals(0.11, assertNotNull(autoNorm.kfurlForAnalysis).zAxis[0][0], 1e-6) // 0.22 native halved to 0.11
        assertEquals(0.5, autoNorm.kfurlZScale, 1e-6)
        assertEquals(0.11, autoNorm.normalizeKfurlScalar(0.22, 0.22), 1e-6)
        assertEquals(0.0825, autoNorm.normalizeKfurlScalar(0.1650, 0.16504), 1e-6) // 4-decimal UI rounding within 1e-4 matches rawAuto
        assertEquals(0.105, autoNorm.normalizeKfurlScalar(0.21, null), 1e-6) // scalar > 0.17 without rawAuto still halved
        assertEquals(0.105, autoNorm.normalizeKfurlScalar(0.21, 0.22), 1e-6) // scalar > 0.17 differing from rawAuto still halved
        assertEquals(0.105, autoNorm.normalizeKfurlScalar(0.105, 0.22), 1e-6) // manual physical override preserved
        assertEquals(0.15, autoNorm.normalizeKfurlScalar(0.15, 0.10), 1e-6) // manual physical override > rawAuto (<= 0.17) preserved
        assertEquals(0x4000, assertNotNull(autoNorm.kfldrq0.pair).first.zAxis.address)
        assertEquals(0x4200, assertNotNull(autoNorm.kfldrq1.pair).first.zAxis.address)
        assertEquals(0x4400, assertNotNull(autoNorm.kfldrq2.pair).first.zAxis.address)

        // 5120 mode with NO KFURL map (e.g. XDF omits KFURL or duplicate-KFURL unassigned): scalar > 0.17 MUST halve
        // (even if caller passes a rawAuto matching 0.20); non-5120 mode with NO KFURL map MUST NOT halve scalar > 0.17!
        val noKfurl5120 = me7Catalog.normalizeOptimizerMaps(
            mapList = emptyList(),
            kfldimxPair = null,
            kfurlPair = null,
            hack5120 = true,
            autoDetect5120FromBin = false,
            preferExplicitPairs = true,
        )
        assertEquals(0.10, noKfurl5120.normalizeKfurlScalar(0.20, null), 1e-6)
        assertEquals(0.10, noKfurl5120.normalizeKfurlScalar(0.20, 0.20), 1e-6)
        assertEquals(0.106, noKfurl5120.normalizeKfurlScalar(0.106, null), 1e-6)

        // 5120 mode WITH a 5120-scaled KFURL XDF (0.000003*X, kfurlZScale=1.0, rawAuto=0.1389):
        // - stale/ECU scalar 0.2000 (> 0.17, != rawAuto) MUST halve to 0.1000
        // - physical scalar 0.106 (<= 0.17) and 0.1389 stay unhalved
        // - scalar matching an un-halved map (rawAuto=0.20, scalar=0.20) stays consistent with kfurlForAnalysis (0.20)
        val kfurl5120ScaledPair = def2d("KFURL", "5120 scaled", 0x3200, "X", "0.000003 * X") to
            Map3d(arrayOf(1000.0, 2000.0), arrayOf(0.0, 10.0), arrayOf(arrayOf(0.1389, 0.1389), arrayOf(0.1389, 0.1389)))
        val scaledKfurl5120 = me7Catalog.normalizeOptimizerMaps(
            mapList = listOf(kfurl5120ScaledPair),
            kfldimxPair = null,
            kfurlPair = kfurl5120ScaledPair,
            hack5120 = true,
            autoDetect5120FromBin = false,
            preferExplicitPairs = true,
        )
        assertEquals(1.0, scaledKfurl5120.kfurlZScale, 1e-6)
        assertEquals(0.10, scaledKfurl5120.normalizeKfurlScalar(0.20, 0.1389), 1e-6)
        assertEquals(0.095, scaledKfurl5120.normalizeKfurlScalar(0.19, 0.22), 1e-6) // scalar < rawAuto pins kotlin.math.abs
        assertEquals(0.106, scaledKfurl5120.normalizeKfurlScalar(0.106, 0.1389), 1e-6)
        assertEquals(0.1389, scaledKfurl5120.normalizeKfurlScalar(0.1389, 0.1389), 1e-6)
        assertEquals(0.20, scaledKfurl5120.normalizeKfurlScalar(0.20, 0.20), 1e-6)
        assertEquals(0.2000, scaledKfurl5120.normalizeKfurlScalar(0.2000, 0.20004), 1e-6) // 4-decimal UI rounding within 1e-4

        val noKfurlStock = me7Catalog.normalizeOptimizerMaps(
            mapList = emptyList(),
            kfldimxPair = null,
            kfurlPair = null,
            hack5120 = false,
            autoDetect5120FromBin = false,
            preferExplicitPairs = true,
        )
        assertEquals(0.20, noKfurlStock.normalizeKfurlScalar(0.20, null), 1e-6)

        // Default non-ME7 EcuMapCatalog.normalizeOptimizerMaps (e.g. MED17): identity KFURL scalar, transposed=false,
        // and denormalizeDelta preserves non-square 3x4 shapes without transposing deltaPercent/sampleCounts;
        // also verify transposed=true denormalizeDelta maps every (r, c) -> (c, r) cell in deltaPercent and sampleCounts!
        val med17Catalog = EcuModules.forPlatform(EcuPlatform.MED17).mapCatalog
        val nonSquare3x4 = Map3d(
            arrayOf(100.0, 200.0, 300.0, 400.0),
            arrayOf(2000.0, 4000.0, 6000.0),
            arrayOf(
                arrayOf(1.0, 2.0, 3.0, 4.0),
                arrayOf(5.0, 6.0, 7.0, 8.0),
                arrayOf(9.0, 10.0, 11.0, 12.0),
            )
        )
        val q2Pair3x4 = def2d("KFLDRQ2", "PID D", 0x5000, "X", "X") to nonSquare3x4
        val med17Norm = med17Catalog.normalizeOptimizerMaps(
            mapList = listOf(q2Pair3x4),
            kfldimxPair = null,
            kfurlPair = null,
            kfldrq2Pair = q2Pair3x4,
            hack5120 = true,
            autoDetect5120FromBin = false,
            preferExplicitPairs = true,
        )
        assertEquals(1.0, med17Norm.kfurlZScale, 1e-6)
        assertEquals(0.20, med17Norm.normalizeKfurlScalar(0.20, 0.20), 1e-6)
        assertFalse(med17Norm.kfldrq2.transposed, "Default non-ME7 NormalizedPidMap must keep transposed=false")
        val med17Delta = domain.model.optimizer.MapDelta(
            mapName = "KFLDRQ2",
            current = nonSquare3x4,
            suggested = nonSquare3x4,
            delta = nonSquare3x4,
            deltaPercent = nonSquare3x4,
            sampleCounts = Array(3) { r -> IntArray(4) { c -> r * 10 + c + 1 } },
            cellsWithData = 12,
            totalCells = 12,
            avgSamplesPerModifiedCell = 10.0,
        )
        val med17DenormDelta = med17Norm.kfldrq2.denormalizeDelta(med17Delta)
        assertEquals(3, med17DenormDelta.deltaPercent.zAxis.size)
        assertEquals(4, med17DenormDelta.deltaPercent.zAxis[0].size)
        assertEquals(3, med17DenormDelta.sampleCounts.size)
        assertEquals(4, med17DenormDelta.sampleCounts[0].size)
        for (r in 0 until 3) {
            for (c in 0 until 4) {
                assertEquals(nonSquare3x4.zAxis[r][c], med17DenormDelta.deltaPercent.zAxis[r][c], 1e-6)
                assertEquals(r * 10 + c + 1, med17DenormDelta.sampleCounts[r][c])
            }
        }
        val nonSquare4x3 = Map3d(
            arrayOf(2000.0, 4000.0, 6000.0),
            arrayOf(100.0, 200.0, 300.0, 400.0),
            Array(4) { r -> Array(3) { c -> (r * 10 + c + 1).toDouble() } }
        )
        val transposedPid = ecu.api.EcuMapCatalog.NormalizedPidMap(
            pair = q2Pair3x4,
            forAnalysis = nonSquare4x3,
            zScale = 1.0,
            writeDenormalize = { m ->
                Map3d(
                    m.yAxis.copyOf(),
                    m.xAxis.copyOf(),
                    Array(m.zAxis[0].size) { c -> Array(m.zAxis.size) { r -> m.zAxis[r][c] } }
                )
            },
            transposed = true
        )
        val delta4x3 = domain.model.optimizer.MapDelta(
            mapName = "KFLDRQ2",
            current = nonSquare4x3,
            suggested = nonSquare4x3,
            delta = nonSquare4x3,
            deltaPercent = nonSquare4x3,
            sampleCounts = Array(4) { r -> IntArray(3) { c -> r * 10 + c + 1 } },
            cellsWithData = 12,
            totalCells = 12,
            avgSamplesPerModifiedCell = 10.0,
        )
        val transposedDenorm = transposedPid.denormalizeDelta(delta4x3)
        assertEquals(3, transposedDenorm.deltaPercent.zAxis.size)
        assertEquals(4, transposedDenorm.deltaPercent.zAxis[0].size)
        assertEquals(3, transposedDenorm.sampleCounts.size)
        assertEquals(4, transposedDenorm.sampleCounts[0].size)
        for (r in 0 until 4) {
            for (c in 0 until 3) {
                assertEquals((r * 10 + c + 1).toDouble(), transposedDenorm.deltaPercent.zAxis[c][r], 1e-6)
                assertEquals(r * 10 + c + 1, transposedDenorm.sampleCounts[c][r])
            }
        }
    }

    @Test
    fun `Med9MapCatalog resolves LAMFA_0_A over KFSZKLAMFA, AFR aliases, codewords, axes, and LAMFA_1_A`() {
        val med9Catalog = EcuModules.forPlatform(EcuPlatform.MED9).mapCatalog
        fun def2d(title: String, desc: String, unit: String, addr: Int): TableDefinition = TableDefinition(
            title, desc,
            AxisDefinition("x", 0x02, addr - 0x20, 2, 16, 1, 2, "%", "X", "X", emptyList()),
            AxisDefinition("y", 0x02, addr - 0x10, 2, 16, 2, 1, "1/min", "X", "X", emptyList()),
            AxisDefinition("z", 0x02, addr, 4, 16, 2, 2, unit, "X", "X", emptyList())
        )
        val x = arrayOf(50.0, 100.0)
        val y = arrayOf(2000.0, 5000.0)
        val lamMap = Map3d(x, y, arrayOf(arrayOf(1.0, 0.85), arrayOf(0.95, 0.80)))
        val afrMap = Map3d(x, y, arrayOf(arrayOf(14.7, 12.5), arrayOf(14.0, 11.8)))
        val filterTimeConstMap = Map3d(x, y, arrayOf(arrayOf(0.0, 0.12), arrayOf(0.05, 0.2083)))

        val kfszklamfa = def2d("KFSZKLAMFA_0_A", "Filter time constant", "s", 0x1D6E0C) to filterTimeConstMap
        val cwLamfa = def2d("CWLAMFA", "Codeword LAMFA", "-", 0x1D6E00) to lamMap
        val axisLamfa = def2d("Axis: LAMFA", "x axis", "%", 0x1D6E04) to lamMap
        val lamfa1d = TableDefinition("LAMFA", "1D", null, null, AxisDefinition("z", 0x02, 0x1D6E08, 1, 16, 1, 1, "-", "X", "X", emptyList())) to
            Map3d(emptyArray(), emptyArray(), arrayOf(arrayOf(0.85)))
        val lamfaAfrNamed = def2d("LAMFA (AFR)", "Driver wish AFR", "AFR", 0x1D6F00) to afrMap
        val lamfaAfrNumeric = def2d("Lambda Drivers Wish LAMFA_0_A", "Driver wish", "-", 0x1D6F20) to afrMap
        val lamfa1 = def2d("Lambda Drivers Wish LAMFA_1_A", "Bank 1", "-", 0x1D6F40) to lamMap
        val lamfa0 = def2d("Lambda Drivers Wish LAMFA_0_A", "Bank 0", "-", 0x1D6FD6) to lamMap

        val maps = listOf(kfszklamfa, cwLamfa, axisLamfa, lamfa1d, lamfaAfrNamed, lamfaAfrNumeric, lamfa1, lamfa0)

        // Direct canonical lookup must skip KFSZKLAMFA_0_A, codeword, axis, 1D, AFR views, and LAMFA_1_A -> LAMFA_0_A
        val canonical = assertNotNull(med9Catalog.resolveCanonicalMap("LAMFA", maps))
        assertEquals(0x1D6FD6, canonical.first.zAxis.address)

        // Snapshot lookup must also resolve LAMFA_0_A (0.80..1.0), NOT KFSZKLAMFA_0_A (0.0..0.2083) or AFR (11.8..14.7)
        val snap = domain.model.simulator.plant.EcuCalibrationSnapshot.fromMapList(maps, EcuPlatform.MED9, "med9-synth", profile = null)
        assertEquals(0.80, assertNotNull(snap.lamfa).zAxis[1][1], 1e-6)

        // Description-only match (title omits symbol, description has token "LAMFA")
        val descOnly = def2d("Driver Wish Target", "LAMFA - lambda target", "-", 0x1D6FE0) to lamMap
        assertEquals(0x1D6FE0, assertNotNull(med9Catalog.resolveCanonicalMap("LAMFA", listOf(kfszklamfa, descOnly))).first.zAxis.address)

        // Independent guards (no mutual masking between regex lookbehind/trailing boundary, maxZ<0.50, isCw, isAxis, and AFR name/unit):
        val kfszkLambdaScale = def2d("KFSZKLAMFA_0_A", "Prefixed symbol with lambda-like Z", "-", 0x1D6E10) to lamMap
        assertNull(med9Catalog.resolveCanonicalMap("LAMFA", listOf(kfszkLambdaScale)), "Negative lookbehind must reject KFSZKLAMFA_0_A even at lambda scale")

        val lamfawDecoy = def2d("LAMFAW", "Driver wish filter", "-", 0x1D6E11) to lamMap
        val lamfakrDecoy = def2d("LAMFAKR", "Knock lambda filter", "-", 0x1D6E12) to lamMap
        assertNull(med9Catalog.resolveCanonicalMap("LAMFA", listOf(lamfawDecoy)), "Trailing boundary must reject LAMFAW")
        assertNull(med9Catalog.resolveCanonicalMap("LAMFA", listOf(lamfakrDecoy)), "Trailing boundary must reject LAMFAKR")

        val lamfa01 = def2d("LAMFA_01", "Multi-digit suffix", "-", 0x1D6F30) to lamMap
        assertEquals(
            0x1D6FD6,
            assertNotNull(med9Catalog.resolveCanonicalMap("LAMFA", listOf(lamfa01, lamfa0))).first.zAxis.address,
            "LAMFA_PRIMARY_TOKEN_REGEX must not match multi-digit LAMFA_01 ahead of LAMFA_0_A"
        )

        // Exact "LAMFA" must win over earlier non-exact tables containing token "LAMFA" (e.g. "Secondary Target (LAMFA)")
        val nonExactLamfa = def2d("Secondary Target (LAMFA)", "Secondary", "-", 0x1D6E00) to
            Map3d(x, y, arrayOf(arrayOf(0.95, 0.90), arrayOf(0.92, 0.90)))
        val exactLamfa = def2d("LAMFA", "Primary", "-", 0x1D6F80) to
            Map3d(x, y, arrayOf(arrayOf(1.0, 0.82), arrayOf(0.90, 0.78)))
        assertEquals(
            0x1D6F80,
            assertNotNull(med9Catalog.resolveCanonicalMap("LAMFA", listOf(nonExactLamfa, exactLamfa))).first.zAxis.address,
            "Exact 'LAMFA' must beat earlier non-exact 'Secondary Target (LAMFA)'"
        )
        val exactLamfaSnap = domain.model.simulator.plant.EcuCalibrationSnapshot.fromMapList(
            listOf(nonExactLamfa, exactLamfa), EcuPlatform.MED9, "med9-exact-lamfa", profile = null
        )
        assertEquals(0.78, assertNotNull(exactLamfaSnap.lamfa).zAxis[1][1], 1e-6)
        // Standalone token "LAMFA" in a descriptive title (e.g. "Secondary Target (LAMFA)") and bare "LAMFA_0" beat secondary bank "LAMFA_1_A"
        assertEquals(
            0x1D6E00,
            assertNotNull(med9Catalog.resolveCanonicalMap("LAMFA", listOf(lamfa1, nonExactLamfa))).first.zAxis.address,
            "Standalone LAMFA token title must beat secondary bank LAMFA_1_A"
        )
        val bareLamfa0 = def2d("LAMFA_0", "Bank 0", "-", 0x1D6F70) to lamMap
        assertEquals(
            0x1D6F70,
            assertNotNull(med9Catalog.resolveCanonicalMap("LAMFA", listOf(lamfa1, bareLamfa0))).first.zAxis.address,
            "Bare LAMFA_0 must match LAMFA_PRIMARY_TOKEN_REGEX ahead of LAMFA_1_A"
        )
        // Underscore-prefixed CORR_LAMFA must not match LAMFA_TOKEN_REGEX; prefixed *LAMFA_0* inside a LAMFA_1_A title
        // must not match LAMFA_PRIMARY_TOKEN_REGEX (pinning both letter and underscore lookbehind); and name-matched
        // LAMFA_1_A beats valid description-only candidates (even exact "LAMFA" / "LAMFA_0_A" descriptions)!
        val corrUnderscoreLamfa = def2d("CORR_LAMFA", "Correction factor", "-", 0x1D6E01) to lamMap
        assertNull(med9Catalog.resolveCanonicalMap("LAMFA", listOf(corrUnderscoreLamfa)))
        val lamfa1MentionKfszk0 = def2d("LAMFA_1_A (vs KFSZKLAMFA_0_A)", "Bank 1", "-", 0x1D6E02) to
            Map3d(x, y, arrayOf(arrayOf(1.02, 1.00), arrayOf(0.98, 1.02)))
        val lamfa1MentionAlt0 = def2d("LAMFA_1_A (vs ALT_LAMFA_0)", "Bank 1", "-", 0x1D6E03) to
            Map3d(x, y, arrayOf(arrayOf(1.02, 1.00), arrayOf(0.98, 1.02)))
        assertEquals(
            0x1D6FD6,
            assertNotNull(med9Catalog.resolveCanonicalMap("LAMFA", listOf(lamfa1MentionKfszk0, lamfa0))).first.zAxis.address,
            "LAMFA_PRIMARY_TOKEN_REGEX lookbehind must reject KFSZKLAMFA_0_A inside LAMFA_1_A title"
        )
        assertEquals(
            0x1D6FD6,
            assertNotNull(med9Catalog.resolveCanonicalMap("LAMFA", listOf(lamfa1MentionAlt0, lamfa0))).first.zAxis.address,
            "LAMFA_PRIMARY_TOKEN_REGEX underscore lookbehind must reject ALT_LAMFA_0 inside LAMFA_1_A title"
        )
        val descValidLamfaExact = def2d("DRIVER REQUESTED LAMBDA", "LAMFA", "-", 0x1D6F18) to
            Map3d(x, y, arrayOf(arrayOf(0.99, 0.88), arrayOf(0.96, 0.84)))
        val descValidLamfa0 = def2d("DRIVER REQUESTED LAMBDA 0", "LAMFA_0_A", "-", 0x1D6F16) to lamMap
        val descValidBracketLamfa = def2d("LAMBDA Driver Wish", "[LAMFA] - Lambda Fahrerwunsch", "-", 0x1D6F19) to lamMap
        assertEquals(0x1D6F16, assertNotNull(med9Catalog.resolveCanonicalMap("LAMFA", listOf(descValidLamfa0))).first.zAxis.address)
        assertEquals(0x1D6F19, assertNotNull(med9Catalog.resolveCanonicalMap("LAMFA", listOf(descValidBracketLamfa))).first.zAxis.address)
        assertEquals(
            0x1D6F40,
            assertNotNull(med9Catalog.resolveCanonicalMap("LAMFA", listOf(descValidLamfaExact, descValidLamfa0, descOnly, lamfa1))).first.zAxis.address,
            "Name-matched LAMFA_1_A must beat description-only candidates (Tier 3 > Tiers 4-6)"
        )
        val nameOverDescSnap = domain.model.simulator.plant.EcuCalibrationSnapshot.fromMapList(
            listOf(descValidLamfaExact, descValidLamfa0, descOnly, lamfa1), EcuPlatform.MED9, "med9-name-over-desc", profile = null
        )
        assertEquals(0.80, assertNotNull(nameOverDescSnap.lamfa).zAxis[1][1], 1e-6)

        val lamfaLowScale = def2d("LAMFA_0_A", "Sub-0.50 filter table", "-", 0x1D6E14) to filterTimeConstMap
        assertEquals(
            0x1D6F40,
            assertNotNull(med9Catalog.resolveCanonicalMap("LAMFA", listOf(lamfaLowScale, lamfa1))).first.zAxis.address,
            "maxZ < 0.50 filter must reject sub-0.50 LAMFA_0_A in favor of real lambda LAMFA_1_A"
        )
        // Exact boundary checks at maxZ == 5.0 and maxZ == 0.50 (accepted) vs maxZ == 6.0 and all-NaN (deprioritized)
        val lamfaBoundary50 = def2d("LAMFA", "Boundary 5.0", "-", 0x1D6F20) to
            Map3d(x, y, arrayOf(arrayOf(1.0, 5.0), arrayOf(1.0, 4.5)))
        val lamfaBoundary050 = def2d("LAMFA", "Boundary 0.50", "-", 0x1D6F22) to
            Map3d(x, y, arrayOf(arrayOf(0.45, 0.50), arrayOf(0.48, 0.50)))
        val lamfaOver5Scale = def2d("LAMFA", "Over-5 scale", "-", 0x1D6F26) to
            Map3d(x, y, arrayOf(arrayOf(1.0, 6.0), arrayOf(1.0, 5.5)))
        val lamfaAllNan = def2d("LAMFA", "Erased float NaN", "-", 0x1D6F27) to
            Map3d(x, y, arrayOf(arrayOf(Double.NaN, Double.NaN), arrayOf(Double.NaN, Double.NaN)))
        assertEquals(0x1D6F20, assertNotNull(med9Catalog.resolveCanonicalMap("LAMFA", listOf(lamfaBoundary50, lamfa1))).first.zAxis.address)
        assertEquals(0x1D6F22, assertNotNull(med9Catalog.resolveCanonicalMap("LAMFA", listOf(lamfaBoundary050, lamfa1))).first.zAxis.address)
        assertEquals(0x1D6F40, assertNotNull(med9Catalog.resolveCanonicalMap("LAMFA", listOf(lamfaOver5Scale, lamfa1))).first.zAxis.address)
        assertEquals(0x1D6F40, assertNotNull(med9Catalog.resolveCanonicalMap("LAMFA", listOf(lamfaAllNan, lamfa1))).first.zAxis.address)

        val cwToken = def2d("CW_LAMFA", "LAMFA enable codeword", "-", 0x1D6E18) to lamMap
        val cwSpacedToken = def2d("CW LAMFA", "Driver wish switch", "-", 0x1D6E19) to lamMap
        val cwDesc = def2d("Codeword LAMFA", "LAMFA switch", "-", 0x1D6E1C) to lamMap
        val cwSpaced = def2d("Code word LAMFA", "LAMFA switch", "-", 0x1D6E1E) to lamMap
        assertNull(med9Catalog.resolveCanonicalMap("LAMFA", listOf(cwToken)), "isCw must reject CW_* tables even when description has LAMFA")
        assertNull(med9Catalog.resolveCanonicalMap("LAMFA", listOf(cwSpacedToken)), "isCw startsWith('cw') must reject 'CW LAMFA' tables")
        assertNull(med9Catalog.resolveCanonicalMap("LAMFA", listOf(cwDesc)), "isCw must reject 'Codeword LAMFA' tables")
        assertNull(med9Catalog.resolveCanonicalMap("LAMFA", listOf(cwSpaced)), "isCw must reject 'Code word LAMFA' tables")

        // Each isAxis disjunct tested independently (no overlap between "x axis", "y axis", "axis:", " axis") + 2x1 1D decoy
        val xAxisOnly = def2d("LAMFA_X", "x axis", "%", 0x1D6E1F) to lamMap
        val yAxisLamfa = def2d("LAMFA_Y", "y axis", "%", 0x1D6E20) to lamMap
        val prefixAxisOnly = def2d("Axis: LAMFA", "Breakpoints", "%", 0x1D6E22) to lamMap
        val suffixAxisLamfa = def2d("LAMFA Axis", "Breakpoints", "%", 0x1D6E24) to lamMap
        val lamfa2x1 = TableDefinition("LAMFA", "2x1", null, null, AxisDefinition("z", 0x02, 0x1D6E26, 2, 16, 2, 1, "-", "X", "X", emptyList())) to
            Map3d(emptyArray(), arrayOf(2000.0, 5000.0), arrayOf(arrayOf(1.0), arrayOf(0.85)))
        val lamfa1x2 = TableDefinition("LAMFA", "1x2", null, null, AxisDefinition("z", 0x02, 0x1D6E28, 2, 16, 1, 2, "-", "X", "X", emptyList())) to
            Map3d(arrayOf(2000.0, 5000.0), emptyArray(), arrayOf(arrayOf(1.0, 0.85)))
        assertNull(med9Catalog.resolveCanonicalMap("LAMFA", listOf(xAxisOnly)))
        assertNull(med9Catalog.resolveCanonicalMap("LAMFA", listOf(yAxisLamfa)))
        assertNull(med9Catalog.resolveCanonicalMap("LAMFA", listOf(prefixAxisOnly)))
        assertNull(med9Catalog.resolveCanonicalMap("LAMFA", listOf(suffixAxisLamfa)))
        assertNull(med9Catalog.resolveCanonicalMap("LAMFA", listOf(lamfa2x1)))
        assertNull(med9Catalog.resolveCanonicalMap("LAMFA", listOf(lamfa1x2)))

        // Independent AFR name and unit guards with lambda-range Z (so maxZ > 5.0 cannot mask them)
        val lamfaAfrNameOnly = def2d("LAMFA AFR", "Driver wish", "-", 0x1D6F04) to lamMap
        val lamfaAfrUnitOnly = def2d("LAMFA", "Driver wish", "AFR", 0x1D6F08) to lamMap
        assertEquals(0x1D6F40, assertNotNull(med9Catalog.resolveCanonicalMap("LAMFA", listOf(lamfaAfrNameOnly, lamfa1))).first.zAxis.address)
        assertEquals(0x1D6F40, assertNotNull(med9Catalog.resolveCanonicalMap("LAMFA", listOf(lamfaAfrUnitOnly, lamfa1))).first.zAxis.address)

        // Cross-reference mentions (KFLBTS overriding LAMFA) and non-primary LAMFA-family names with "LAMFA ..."
        // descriptions (KFSZKLAMFA_0_A / LAMFAW / LAMFAKR) MUST return null in BOTH canonical & snapshot (lamfaAuthoritative=true);
        // description-coded MED9 XDFs rank exact "LAMFA" > primary "LAMFA_0_A" > secondary "LAMFA_1_A"!
        val kflbtsMentionLamfa = def2d("KFLBTS", "EGT protection overriding LAMFA", "-", 0x1D6F10) to
            Map3d(x, y, arrayOf(arrayOf(0.95, 0.72), arrayOf(0.92, 0.70)))
        val kflbts0MentionLamfa = def2d("KFLBTS_0_A", "Component protection overriding LAMFA", "-", 0x1D6F12) to
            Map3d(x, y, arrayOf(arrayOf(0.95, 0.72), arrayOf(0.92, 0.70)))
        val kfszkDescStartsLamfa = def2d("KFSZKLAMFA_0_A", "LAMFA filter time constant", "-", 0x1D6F13) to
            Map3d(x, y, arrayOf(arrayOf(0.95, 0.72), arrayOf(0.92, 0.70)))
        val lamfawDescStartsLamfa = def2d("LAMFAW", "LAMFA[0] filter map", "-", 0x1D6F15) to
            Map3d(x, y, arrayOf(arrayOf(0.95, 0.72), arrayOf(0.92, 0.70)))
        val lamfawNonLamfaTitleDesc = def2d("Driver Wish Filter", "LAMFAW - filter map", "-", 0x1D6F24) to
            Map3d(x, y, arrayOf(arrayOf(0.95, 0.72), arrayOf(0.92, 0.70)))
        val lamfaRejects = listOf(kflbtsMentionLamfa, kflbts0MentionLamfa, kfszkDescStartsLamfa, lamfawDescStartsLamfa, lamfawNonLamfaTitleDesc)
        assertNull(med9Catalog.resolveCanonicalMap("LAMFA", lamfaRejects))
        assertNull(
            domain.model.simulator.plant.EcuCalibrationSnapshot.fromMapList(
                lamfaRejects, EcuPlatform.MED9, "med9-rejected-never-resurrects-in-snapshot", profile = null
            ).lamfa
        )
        // Padded description prefix ("  LAMFA_0_A") resolves in MED9, AND non-authoritative platform (Motronic) still uses fallbackLamfa
        val descPaddedLamfa0 = def2d("Driver Wish Padded", "  LAMFA_0_A", "-", 0x1D6F25) to lamMap
        assertEquals(0x1D6F25, assertNotNull(med9Catalog.resolveCanonicalMap("LAMFA", listOf(descPaddedLamfa0))).first.zAxis.address)
        val motronicFallbackLamfa = def2d("Driver Wish", "LAMFA - target", "-", 0x1D6F28) to lamMap
        assertEquals(
            0.80,
            assertNotNull(
                domain.model.simulator.plant.EcuCalibrationSnapshot.fromMapList(
                    listOf(motronicFallbackLamfa), EcuPlatform.MOTRONIC, "motronic-fallback-lamfa", profile = null
                ).lamfa
            ).zAxis[1][1],
            1e-6
        )
        val descLamfa1 = def2d("Driver Requested Lambda 1", "LAMFA_1_A", "-", 0x1D6F14) to
            Map3d(x, y, arrayOf(arrayOf(0.98, 0.89), arrayOf(0.94, 0.87)))
        assertEquals(
            0x1D6F16,
            assertNotNull(med9Catalog.resolveCanonicalMap("LAMFA", listOf(kflbtsMentionLamfa, descLamfa1, descValidLamfa0))).first.zAxis.address
        )
        assertEquals(
            0.80,
            assertNotNull(
                domain.model.simulator.plant.EcuCalibrationSnapshot.fromMapList(
                    listOf(kflbtsMentionLamfa, descLamfa1, descValidLamfa0), EcuPlatform.MED9, "med9-desc-lamfa0-beats-lamfa1", profile = null
                ).lamfa
            ).zAxis[1][1],
            1e-6
        )
        assertEquals(
            0x1D6F18,
            assertNotNull(med9Catalog.resolveCanonicalMap("LAMFA", listOf(kflbtsMentionLamfa, descLamfa1, descValidLamfa0, descValidLamfaExact))).first.zAxis.address
        )
        assertEquals(
            0x1D6F14,
            assertNotNull(med9Catalog.resolveCanonicalMap("LAMFA", listOf(descLamfa1))).first.zAxis.address
        )

        // Real MED9 DAMOS filter map KFZKLAMFAW with "- LAMFA ..." gloss must not beat LAMFA_0_A (or match alone);
        // erased 0.0 / 255.0 LAMFA shadows must not override valid LAMFA (AFR) in the all-AFR fallback!
        val kfzkLamfawGloss = def2d("KFZKLAMFAW - LAMFA enrichment filter time constant", "", "s", 0x1D6F31) to
            Map3d(x, y, arrayOf(arrayOf(0.5, 1.5), arrayOf(0.8, 2.0)))
        assertNull(med9Catalog.resolveCanonicalMap("LAMFA", listOf(kfzkLamfawGloss)))
        assertEquals(
            0x1D6FD6,
            assertNotNull(med9Catalog.resolveCanonicalMap("LAMFA", listOf(kfzkLamfawGloss, lamfa0))).first.zAxis.address
        )
        val lamfaErasedZero = def2d("LAMFA", "Unpatched slot", "-", 0x1D6F32) to
            Map3d(x, y, arrayOf(arrayOf(0.0, 0.0), arrayOf(0.0, 0.0)))
        val lamfaErased255 = def2d("LAMFA", "Erased 0xFF", "-", 0x1D6F33) to
            Map3d(x, y, arrayOf(arrayOf(255.0, 255.0), arrayOf(255.0, 255.0)))
        val lamfaErasedBoschFf = def2d("LAMFA", "Bosch 0xFF (UBYTE*2/256)", "-", 0x1D6F34) to
            Map3d(x, y, arrayOf(arrayOf(1.9921875, 1.9921875), arrayOf(1.9921875, 1.9921875)))
        assertNull(med9Catalog.resolveCanonicalMap("LAMFA", listOf(lamfaErasedZero, lamfaErased255, lamfaErasedBoschFf)))
        assertEquals(
            0x1D6FD6,
            assertNotNull(med9Catalog.resolveCanonicalMap("LAMFA", listOf(lamfaErasedBoschFf, lamfa0))).first.zAxis.address
        )
        assertEquals(
            0x1D6F00,
            assertNotNull(med9Catalog.resolveCanonicalMap("LAMFA", listOf(lamfaErasedZero, lamfaErased255, lamfaErasedBoschFf, lamfaAfrNamed))).first.zAxis.address
        )

        // All-AFR fallback still returns first valid AFR candidate, and empty list / non-LAMFA name returns null
        assertEquals(0x1D6F00, assertNotNull(med9Catalog.resolveCanonicalMap("LAMFA", listOf(lamfaAfrNamed))).first.zAxis.address)
        assertNull(med9Catalog.resolveCanonicalMap("LAMFA", emptyList()))
        assertNull(med9Catalog.resolveCanonicalMap("UNRELATED", maps))
    }

    @Test
    fun `refactored shared shell and domain files contain zero hardcoded EcuPlatform branches`() {
        val guardedFiles = listOf(
            "domain/model/simulator/PidSimulator.kt",
            "domain/model/optimizer/PidGainOptimizer.kt",
            "ui/screens/kfmiop/KfmiopAxisConvention.kt",
            "ui/navigation/CalibrationSteps.kt",
            "ui/navigation/CalibrationContent.kt",
            "ui/navigation/ProjectRail.kt",
            "ui/navigation/ToolsTab.kt",
            "data/logs/LogPolicy.kt",
            "ui/screens/logs/ToolLogs.kt",
            "ui/screens/fueling/FuelingScreen.kt",
            "ui/screens/krkte/KrkteScreen.kt",
            "ui/screens/kfmiop/KfmiopScreen.kt",
            "ui/screens/kfmirl/KfmirlView.kt",
            "ui/screens/kfmirl/KfmirlState.kt",
            "ui/screens/kfzw/TimingScreen.kt",
            "ui/screens/plsol/PlsolScreen.kt",
            "ui/screens/ldrpid/LdrpidScreen.kt",
            "ui/screens/kfzw/KfzwScreen.kt",
            "ui/screens/kfzw/KfzwConfigPanels.kt",
            "ui/screens/kfzw/KfzwComparisonAndWrite.kt",
            "ui/screens/kfzwop/KfzwopScreen.kt",
            "ui/screens/torquetiming/TorqueTimingViewModel.kt",
            "ui/screens/torquetiming/TorqueTimingScreen.kt",
            "ui/screens/torquetiming/TorqueTimingMapViews.kt",
            "ui/screens/torquetiming/TorqueTimingKnockView.kt",
            "ui/screens/torquetiming/TorqueTimingMonitorView.kt",
            "ui/screens/closedloop/ClosedLoopScreen.kt",
            "ui/screens/openloop/OpenLoopScreen.kt",
            "ui/screens/kfvpdksd/KfvpdksdScreen.kt",
            "ui/components/DraftBanner.kt",
            "ui/screens/draft/FinishDraftDialog.kt",
            "domain/model/simulator/plant/ClosedLoopEngineSimulator.kt",
            "domain/model/simulator/plant/EnginePlantModel.kt",
            "domain/model/optimizer/SignalChain.kt",
            "ui/screens/signalchain/SignalChainScreen.kt",
            "ui/screens/signalchain/SignalChainBand.kt",
            "ui/screens/signalchain/SignalChainViewModel.kt",
            "ui/screens/signalchain/StepWrite.kt",
            "ui/screens/simulator/SimulatorPull.kt",
            "ui/screens/simulator/SimulatorViewModel.kt",
            "ui/screens/ldrpid/LdrpidViewModel.kt",
            "ui/screens/kfmiop/KfmiopViewModel.kt",
            "ui/screens/vemodel/VeModelViewModel.kt",
            "domain/model/ldrpid/BoostControlProposal.kt",
            "domain/model/optimizer/FileTargets.kt",
            "domain/model/simulator/plant/DraftPrediction.kt",
            "ui/screens/simulator/SimulatorScreen.kt",
            "ui/screens/configuration/ConfigurationScreen.kt",
            "ui/screens/logger/LoggerScreen.kt",
            "ui/screens/logger/LoggerConnectionTab.kt",
            "ui/screens/logger/LoggerVariablesTab.kt",
            "ui/screens/logger/LoggerLiveChartTabs.kt",
            "data/logger/LoggerModel.kt",
            "domain/model/simulator/plant/EcuCalibrationSnapshot.kt",
            "domain/model/simulator/plant/EnginePlantCalibrator.kt",
            "domain/model/logplotter/LogPlotterModel.kt",
            "agent/MxTAgentCalibrators.kt"
        )
        val branchPattern = Regex(
            """(==|!=|in\s+setOf\([^)]*)\s*EcuPlatform\.(ME7|MED17|MED9|MOTRONIC)|EcuPlatform\.(ME7|MED17|MED9|MOTRONIC)\s*->"""
        )
        val roots = listOf(File("src/main/kotlin"), File("core/src/main/kotlin"))
        val violations = mutableListOf<String>()
        for (rel in guardedFiles) {
            val file = roots.map { File(it, rel) }.firstOrNull { it.isFile }
            assertNotNull(file, "Guarded file missing across root/:core: $rel")
            val match = branchPattern.find(file.readText())
            if (match != null) {
                violations += "$rel matched '${match.value}'"
            }
        }
        assertTrue(
            violations.isEmpty(),
            "Hardcoded EcuPlatform branches crept back into refactored files (route via EcuModules instead):\n" +
                violations.joinToString("\n")
        )
    }

    @Test
    fun `oscillationRun descriptor contract matches grounded Funktionsrahmen and A2L specs`() {
        val me7 = assertNotNull(EcuModules.forPlatform(EcuPlatform.ME7).workflow.oscillationRun)
        assertEquals("LDRQ0S", me7.steadyP)
        assertEquals("LDRQ1ST", me7.steadyI)
        assertEquals(listOf("UMDYLDR"), me7.limiters)
        assertEquals(0.05, me7.sampleTimeSec)
        assertNull(me7.gainFactors)

        val med17 = assertNotNull(EcuModules.forPlatform(EcuPlatform.MED17).workflow.oscillationRun)
        assertEquals("LDRQ0ST", med17.steadyP)
        assertEquals("LDRQ1ST", med17.steadyI)
        assertEquals(listOf("KLUMDYLDRL", "KLUMDYLDRR"), med17.limiters)
        assertEquals(0.05, med17.sampleTimeSec)
        assertNotNull(med17.gainFactors)

        val med9 = assertNotNull(EcuModules.forPlatform(EcuPlatform.MED9).workflow.oscillationRun)
        assertEquals("LDRQ0S", med9.steadyP)
        assertEquals("LDRQ1ST", med9.steadyI)
        assertEquals(listOf("UMDYLDR"), med9.limiters)
        assertEquals(0.05, med9.sampleTimeSec)
        assertNull(med9.gainFactors)

        assertNull(EcuModules.forPlatform(EcuPlatform.MOTRONIC).workflow.oscillationRun)
    }
}

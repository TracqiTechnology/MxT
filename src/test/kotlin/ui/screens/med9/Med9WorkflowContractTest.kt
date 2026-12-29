package ui.screens.med9

import data.model.EcuPlatform
import ecu.api.EcuWorkflowDescriptor.CalibrationGroup
import ecu.api.EcuWorkflowDescriptor.CalibrationGroupId
import ecu.api.EcuWorkflowDescriptor.CalibrationStepId
import ecu.registry.EcuModules
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Workflow-level tests for MED9 platform: calibration groups and steps, label overrides,
 * and map dimension contracts.
 */
class Med9WorkflowContractTest : Med9ScreenTestBase() {

    // ── Group and step visibility ───────────────────────────────────────

    @Test
    fun `MED9 platform lists expected calibration groups and steps`() {
        val groups = EcuModules.forPlatform(EcuPlatform.MED9).workflow.calibrationGroups
        assertEquals(
            listOf(
                CalibrationGroup(CalibrationGroupId.FUELING, listOf(CalibrationStepId.INJECTORS)),
                CalibrationGroup(CalibrationGroupId.AIR_MODEL, listOf(CalibrationStepId.VE_MODEL, CalibrationStepId.ALPHA_N)),
                CalibrationGroup(CalibrationGroupId.TORQUE_TIMING, listOf(CalibrationStepId.TORQUE_TIMING)),
                CalibrationGroup(CalibrationGroupId.BOOST, listOf(CalibrationStepId.SIGNAL_CHAIN, CalibrationStepId.BOOST_REQUEST, CalibrationStepId.THROTTLE_HANDOFF, CalibrationStepId.BOOST_CONTROL)),
            ),
            groups,
        )
    }

    @Test
    fun `MED9 platform hides MED17-only steps`() {
        val steps = EcuModules.forPlatform(EcuPlatform.MED9).workflow.calibrationGroups.flatMap { it.steps }
        assertFalse(CalibrationStepId.PFI_SHARE in steps, "PFI_SHARE should not be listed on MED9")
        assertFalse(CalibrationStepId.FUEL_TRIM in steps, "FUEL_TRIM should not be listed on MED9")
        assertFalse(CalibrationStepId.MAF in steps, "MED9 has no MLHFM, so no MAF step")
    }

    // ── Label overrides ─────────────────────────────────────────────────

    @Test
    fun `KFVPDKSD nomenclature shows KFVPDKLD label for MED9`() {
        val label = EcuModules.forPlatform(EcuPlatform.MED9).workflow.nomenclature.kfvpdksdLabel
        assertEquals("KFVPDKLD", label, "KFVPDKSD should display as KFVPDKLD on MED9")
    }

    @Test
    fun `the torque pill shows KFMIOP and KFMIRL for MED9 (same as ME7)`() {
        val nom = EcuModules.forPlatform(EcuPlatform.MED9).workflow.nomenclature
        assertEquals("KFMIOP", nom.kfmiopLabel, "KFMIOP should keep its name on MED9")
        assertEquals("KFMIRL", nom.kfmirlLabel, "KFMIRL should keep its name on MED9")
    }

    @Test
    fun `the torque pill shows KFLMIOP and KFLMIRL for MED17`() {
        val nom = EcuModules.forPlatform(EcuPlatform.MED17).workflow.nomenclature
        assertEquals("KFLMIOP", nom.kfmiopLabel, "KFMIOP should display as KFLMIOP on MED17")
        assertEquals("KFLMIRL", nom.kfmirlLabel, "KFMIRL should display as KFLMIRL on MED17")
    }

    // ── Profile engine parameters ───────────────────────────────────────

    @Test
    fun `MED9 profile has correct engine parameters`() {
        assertEquals("MED9", profile.ecuPlatform, "Profile platform should be MED9")
        val fueling = profile.primaryFueling
        if (fueling != null) {
            assertEquals(4, fueling.numCylinders, "MED9 EA113 has 4 cylinders")
            // The field is the engine's total: the KRKATE screen divides it by numCylinders.
            assertEquals(1.984, fueling.displacement, 1e-9, "MED9 2.0 TFSI total displacement")
            assertTrue(
                fueling.displacement / fueling.numCylinders in 0.49..0.50,
                "Per-cylinder displacement should be ~0.496L, got ${fueling.displacement / fueling.numCylinders}"
            )
        }
    }

    // ── Map dimension contracts ─────────────────────────────────────────

    @Test
    fun `KFMIOP values are in valid torque range`() {
        val kfmiop = findMap(KFMIOP_TITLE) ?: findMapContaining("KFMIOP") ?: return
        val (_, map) = kfmiop
        for (row in map.zAxis) {
            for (z in row) {
                assertTrue(
                    z in -50.0..500.0,
                    "KFMIOP value $z outside valid range [-50, 500]%"
                )
            }
        }
    }

    @Test
    fun `KFMIRL values are in valid load range`() {
        val kfmirl = findMap(KFMIRL_TITLE) ?: findMapContaining("KFMIRL") ?: return
        val (_, map) = kfmirl
        for (row in map.zAxis) {
            for (z in row) {
                assertTrue(
                    z in 0.0..500.0,
                    "KFMIRL value $z outside valid range [0, 500]%"
                )
            }
        }
    }

    @Test
    fun `ignition timing maps have physically reasonable values`() {
        val ignitionMaps = allMaps.filter {
            it.first.tableName.contains("Ignition Timing", ignoreCase = true)
        }
        assertTrue(ignitionMaps.isNotEmpty(), "Should have ignition timing maps in XDF")
        for ((def, map) in ignitionMaps) {
            for (row in map.zAxis) {
                for (z in row) {
                    assertTrue(
                        z in -30.0..70.0,
                        "Ignition value $z in '${def.tableName}' outside range [-30, 70] grad KW"
                    )
                }
            }
        }
    }

    @Test
    fun `MED9 has 6 ignition timing maps`() {
        val ignitionMaps = allMaps.filter {
            it.first.tableName.contains("Ignition Timing", ignoreCase = true)
        }
        assertEquals(6, ignitionMaps.size,
            "MED9 should have 6 ignition timing maps (3 KFZW + 3 variants), got ${ignitionMaps.size}")
    }

    @Test
    fun `KFLDHBN values are valid pressure ratios`() {
        val kfldhbn = findMap(KFLDHBN_TITLE) ?: findMapContaining("KFLDHBN") ?: return
        val (_, map) = kfldhbn
        for (row in map.zAxis) {
            for (z in row) {
                assertTrue(
                    z in 0.5..5.0,
                    "KFLDHBN pressure ratio $z outside valid range [0.5, 5.0]"
                )
            }
        }
    }

    @Test
    fun `MED9 XDF has lambda maps`() {
        val lambdaMaps = allMaps.filter {
            it.first.tableName.contains("Lambda", ignoreCase = true)
        }
        assertTrue(
            lambdaMaps.size >= 3,
            "Expected at least 3 lambda maps (LAMFA variants), got ${lambdaMaps.size}"
        )
    }

    @Test
    fun `MED9 XDF has HPFP-related tables`() {
        val hpfpMaps = allMaps.filter {
            it.first.tableName.contains("HPFP", ignoreCase = true) ||
                it.first.tableName.contains("Rail Pressure", ignoreCase = true)
        }
        assertTrue(
            hpfpMaps.isNotEmpty(),
            "MED9 XDF should contain HPFP-related tables"
        )
    }

    @Test
    fun `no map has NaN or Infinite values`() {
        for ((def, map) in allMaps) {
            for (row in map.zAxis) {
                for (z in row) {
                    assertFalse(
                        z.isNaN() || z.isInfinite(),
                        "Map '${def.tableName}' contains NaN or Infinite value"
                    )
                }
            }
        }
    }
}

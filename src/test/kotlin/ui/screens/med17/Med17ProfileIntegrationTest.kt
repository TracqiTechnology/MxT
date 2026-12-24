package ui.screens.med17

import domain.port.CalibrationMapSlot
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Integration test: apply the MED17 profile and verify ALL screen-used
 * calibration map slots resolve non-null. This is the catch-all test that would
 * have detected the KRKTE bug immediately.
 *
 * No Compose UI rendering needed — pure data-layer verification.
 */
class Med17ProfileIntegrationTest : Med17ScreenTestBase() {

    @Test
    fun `all screen-used preferences resolve after profile apply`() {
        // Every calibration map slot that any screen reads should resolve to a real map.
        // If any of these fail, the corresponding screen will show "Not configured".
        val screenSlots = mapOf(
            "KRKTE PFI (KrkteScreen on MED17)" to CalibrationMapSlot.KRKTE_PFI,
            "KRKTE GDI (KrkteScreen on MED17)" to CalibrationMapSlot.KRKTE_GDI,
            "KFMIOP (KfmiopScreen)" to CalibrationMapSlot.KFMIOP,
            "KFMIRL (torque page)" to CalibrationMapSlot.KFMIRL,
            "KFZWOP (KfzwopScreen)" to CalibrationMapSlot.KFZWOP,
            "KFZW (KfzwScreen)" to CalibrationMapSlot.KFZW,
            "KFLDRL (LdrpidScreen)" to CalibrationMapSlot.KFLDRL,
            "KFLDIMX (LdrpidScreen)" to CalibrationMapSlot.KFLDIMX,
            "RKW (FuelTrimScreen)" to CalibrationMapSlot.RKW,
        )

        val failures = mutableListOf<String>()
        for ((name, slot) in screenSlots) {
            val selected = selectedMap(slot)
            if (selected == null) {
                failures.add(name)
            }
        }

        assertTrue(
            failures.isEmpty(),
            "Profile should resolve ALL screen-used preferences but ${failures.size} failed: $failures"
        )
    }

    @Test
    fun `KRKTE PFI preference maps to correct table`() {
        val selected = selectedMap(CalibrationMapSlot.KRKTE_PFI)
        assertNotNull(selected, "KRKTE PFI should resolve")
        assertTrue(
            selected.first.tableName.contains("inj time", ignoreCase = true),
            "KRKTE PFI should map to an injection time table, got: ${selected.first.tableName}"
        )
    }

    @Test
    fun `KFMIOP preference maps to correct table`() {
        val selected = selectedMap(CalibrationMapSlot.KFMIOP)
        assertNotNull(selected, "KFMIOP should resolve")
        assertTrue(
            selected.first.tableName == KFMIOP_TITLE,
            "KFMIOP should map to '$KFMIOP_TITLE', got: ${selected.first.tableName}"
        )
        // Bug 1 regression: must be a real 2D table, not a scalar
        assertFalse(
            selected.second.xAxis.isEmpty() && selected.second.yAxis.isEmpty(),
            "KFMIOP must NOT be scalar — wrong map selected if scalar"
        )
        assertTrue(
            selected.second.xAxis.size >= 14,
            "KFMIOP should have 14+ load columns, got ${selected.second.xAxis.size}"
        )
        assertTrue(
            selected.second.yAxis.size >= 14,
            "KFMIOP should have 14+ RPM rows, got ${selected.second.yAxis.size}"
        )
    }

    @Test
    fun `KFMIRL preference maps to correct table`() {
        val selected = selectedMap(CalibrationMapSlot.KFMIRL)
        assertNotNull(selected, "KFMIRL should resolve")
        assertTrue(
            selected.first.tableName.contains("Tgt filling", ignoreCase = true),
            "KFMIRL should map to Tgt filling table, got: ${selected.first.tableName}"
        )
    }

    @Test
    fun `KFZWOP preference maps to correct table`() {
        val selected = selectedMap(CalibrationMapSlot.KFZWOP)
        assertNotNull(selected, "KFZWOP should resolve")
        assertTrue(
            selected.first.tableName.contains("Opt model ref ignition", ignoreCase = true),
            "KFZWOP should map to optimal ignition table, got: ${selected.first.tableName}"
        )
    }

    @Test
    fun `KFZW preference maps to correct table`() {
        val selected = selectedMap(CalibrationMapSlot.KFZW)
        assertNotNull(selected, "KFZW should resolve")
        assertTrue(
            selected.first.tableName.contains("Ignition GDI", ignoreCase = true),
            "KFZW should map to DS1 ignition switch map, got: ${selected.first.tableName}"
        )
    }

    @Test
    fun `KFLDRL preference maps to correct table`() {
        val selected = selectedMap(CalibrationMapSlot.KFLDRL)
        assertNotNull(selected, "KFLDRL should resolve")
        assertTrue(
            selected.first.tableName.contains("linearize boost", ignoreCase = true),
            "KFLDRL should map to linearize boost table, got: ${selected.first.tableName}"
        )
    }

    @Test
    fun `KFLDIMX preference maps to correct table`() {
        val selected = selectedMap(CalibrationMapSlot.KFLDIMX)
        assertNotNull(selected, "KFLDIMX should resolve")
        assertTrue(
            selected.first.tableName.contains("LDR I controller", ignoreCase = true),
            "KFLDIMX should map to LDR I controller table, got: ${selected.first.tableName}"
        )
    }

    @Test
    fun `all 2D maps meet minimum dimension contract`() {
        val maps2d = mapOf(
            "KFMIOP" to CalibrationMapSlot.KFMIOP,
            "KFMIRL" to CalibrationMapSlot.KFMIRL,
            "KFZWOP" to CalibrationMapSlot.KFZWOP,
            "KFZW" to CalibrationMapSlot.KFZW,
            "KFLDRL" to CalibrationMapSlot.KFLDRL,
            "KFLDIMX" to CalibrationMapSlot.KFLDIMX,
            "RKW" to CalibrationMapSlot.RKW,
        )

        for ((name, slot) in maps2d) {
            val selected = selectedMap(slot)
            assertNotNull(selected, "$name should resolve")
            val map = selected.second
            assertTrue(map.xAxis.size > 1, "$name should be 2D (xAxis.size=${map.xAxis.size})")
            assertTrue(map.yAxis.size > 1, "$name should be 2D (yAxis.size=${map.yAxis.size})")
        }
    }

    @Test
    fun `all resolved maps have non-empty data`() {
        val screenSlots = mapOf(
            "KRKTE PFI" to CalibrationMapSlot.KRKTE_PFI,
            "KFMIOP" to CalibrationMapSlot.KFMIOP,
            "KFMIRL" to CalibrationMapSlot.KFMIRL,
            "KFZWOP" to CalibrationMapSlot.KFZWOP,
            "KFZW" to CalibrationMapSlot.KFZW,
            "KFLDRL" to CalibrationMapSlot.KFLDRL,
            "KFLDIMX" to CalibrationMapSlot.KFLDIMX,
            "RKW" to CalibrationMapSlot.RKW,
        )

        for ((name, slot) in screenSlots) {
            val selected = selectedMap(slot)
            assertNotNull(selected, "$name should resolve")
            val map = selected.second
            assertTrue(
                map.zAxis.isNotEmpty() && map.zAxis.any { row -> row.isNotEmpty() },
                "$name resolved but z-axis is empty"
            )
        }
    }
}

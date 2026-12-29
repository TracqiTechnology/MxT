package ui.screens.torquetiming

import data.model.EcuPlatform
import data.writer.BinWriter
import di.MxTKoin
import domain.math.map.Map3d
import data.project.CarContext
import domain.port.CalibrationMapSlot
import org.junit.jupiter.api.Test
import org.koin.core.parameter.parametersOf
import support.TestCarFixture
import ui.screens.kfzw.KfzwViewModel
import ui.screens.kfzwop.KfzwopViewModel
import java.io.File
import kotlin.math.abs
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * #442: all four timing grids (KFZWOP, KFZWOP2, KFZW, KFZW2) show the step-quantized value the BIN
 * will hold, and typing into one cell leaves untouched cells on their calculated values without
 * turning display truncation into fake edits.
 */
class TimingStoredStepGridTest {

    private val bin551m = File("example/me7/bin/8D0907551M-0002.bin")
    private val xdf551m = File("example/me7/xdf/8D0907551M-20190711.xdf")

    @Test
    fun `KFZWOP and KFZWOP2 show stored-step values and typing one cell keeps untouched cells calculated`() {
        TestCarFixture.unconfined().use { me7 ->
            me7.openCar(family = EcuPlatform.ME7, bin = bin551m, xdf = xdf551m)
            val kfzwopDef = me7.defs.first { it.tableName == "KFZWOP" }
            val kfmiopDef = me7.defs.first { it.tableName == "KFMIOP" }
            me7.selectMap(CalibrationMapSlot.KFZWOP, kfzwopDef)
            me7.selectMap(CalibrationMapSlot.KFMIOP, kfmiopDef)

            val ctx = CarContext.forPlatform(EcuPlatform.ME7)
            val (scope, _) = MxTKoin.openCarScope(me7.koin, ctx, "stored-kfzwop")
            val vm = scope.get<KfzwopViewModel> { parametersOf(ctx) }
            try {
                val orig = assertNotNull(vm.uiState.value.originalKfzwop)
                val movedX = orig.xAxis.copyOf().also { it[2] = it[2] + 6.0 }
                vm.updateXAxis(arrayOf(movedX))

                val st = vm.uiState.value
                val calc = assertNotNull(st.calculated)
                val out = assertNotNull(st.outputKfzwop)
                val sw = assertNotNull(st.switched)
                val swCalc = assertNotNull(sw.calculated)
                val swOut = assertNotNull(sw.output)

                // Find at least one fractional calculated cell on both KFZWOP and KFZWOP2 to ensure this test bites.
                var fractionalPrimary = 0
                for (r in calc.zAxis.indices) {
                    for (c in calc.zAxis[r].indices) {
                        val expected = BinWriter.storedValue(kfzwopDef.zAxis, calc.zAxis[r][c])
                        if (abs(calc.zAxis[r][c] - expected) > 1e-4) fractionalPrimary++
                        assertEquals(expected, out.zAxis[r][c], 1e-6, "KFZWOP[$r][$c] must show stored value")
                    }
                }
                assertTrue(fractionalPrimary > 0, "rescaled KFZWOP must have fractional unrounded cells")

                var fractionalSwitched = 0
                for (r in swCalc.zAxis.indices) {
                    for (c in swCalc.zAxis[r].indices) {
                        val expected = BinWriter.storedValue(sw.definition.zAxis, swCalc.zAxis[r][c])
                        if (abs(swCalc.zAxis[r][c] - expected) > 1e-4) fractionalSwitched++
                        assertEquals(expected, swOut.zAxis[r][c], 1e-6, "KFZWOP2[$r][$c] must show stored value")
                    }
                }
                assertTrue(fractionalSwitched > 0, "rescaled KFZWOP2 must have fractional unrounded cells")

                // Typing one cell in KFZWOP must record ONLY that 1 edit (untouched fractional cells stay calculated).
                val typedPrimary = Map3d(out).also { it.zAxis[5][2] = out.zAxis[5][2] - 1.5 }
                vm.updateCalculated(typedPrimary)
                val editsPrimary = assertNotNull(vm.uiState.value.edits)
                assertEquals(1, editsPrimary.count, "only the 1 typed KFZWOP cell should be marked edited")
                assertTrue(editsPrimary.isTyped(5, 2))
                assertFalse(editsPrimary.isTyped(8, 2))

                // Moving the load axis again after typing 1 cell keeps untouched cells purely on the new calculation.
                val movedAgainX = orig.xAxis.copyOf().also { it[2] = it[2] + 3.0 }
                vm.updateXAxis(arrayOf(movedAgainX))
                val afterMoveCalc = assertNotNull(vm.uiState.value.calculated)
                val afterMoveOut = assertNotNull(vm.uiState.value.outputKfzwop)
                assertEquals(
                    BinWriter.storedValue(kfzwopDef.zAxis, afterMoveCalc.zAxis[8][2]),
                    afterMoveOut.zAxis[8][2],
                    1e-6,
                    "untouched cell [8][2] must follow new calculation without carrying prior truncation delta",
                )
                vm.updateXAxis(arrayOf(movedX))

                // Typing one cell in KFZWOP2 must likewise record ONLY that 1 edit.
                vm.showSwitched(true)
                val swBeforeType = assertNotNull(vm.uiState.value.switched?.output)
                val typedSwitched = Map3d(swBeforeType).also { it.zAxis[5][2] = swBeforeType.zAxis[5][2] - 1.5 }
                vm.updateCalculated(typedSwitched)
                val editsSwitched = assertNotNull(vm.uiState.value.switched?.edits)
                assertEquals(1, editsSwitched.count, "only the 1 typed KFZWOP2 cell should be marked edited")
                assertTrue(editsSwitched.isTyped(5, 2))
                assertFalse(editsSwitched.isTyped(8, 2))
            } finally {
                vm.close()
                scope.close()
            }
        }
    }

    @Test
    fun `KFZW and KFZW2 show stored-step values and typing one cell keeps untouched cells calculated`() {
        TestCarFixture.unconfined().use { me7 ->
            me7.openCar(family = EcuPlatform.ME7, bin = bin551m, xdf = xdf551m)
            val kfzwDef = me7.defs.first { it.tableName == "KFZW" }
            val kfmiopDef = me7.defs.first { it.tableName == "KFMIOP" }
            me7.selectMap(CalibrationMapSlot.KFZW, kfzwDef)
            me7.selectMap(CalibrationMapSlot.KFMIOP, kfmiopDef)

            val ctx = CarContext.forPlatform(EcuPlatform.ME7)
            val (scope, _) = MxTKoin.openCarScope(me7.koin, ctx, "stored-kfzw")
            val vm = scope.get<KfzwViewModel> { parametersOf(ctx) }
            try {
                val orig = assertNotNull(vm.uiState.value.originalKfzw)
                val movedX = orig.xAxis.copyOf().also { it[2] = it[2] + 6.0 }
                vm.updateSingleXAxis(arrayOf(movedX))

                val st = vm.uiState.value
                val calc = assertNotNull(st.calculated)
                val out = assertNotNull(st.outputKfzw)
                val sw = assertNotNull(st.switched)
                val swCalc = assertNotNull(sw.calculated)
                val swOut = assertNotNull(sw.output)

                var fractionalPrimary = 0
                for (r in calc.zAxis.indices) {
                    for (c in calc.zAxis[r].indices) {
                        val expected = BinWriter.storedValue(kfzwDef.zAxis, calc.zAxis[r][c])
                        if (abs(calc.zAxis[r][c] - expected) > 1e-4) fractionalPrimary++
                        assertEquals(expected, out.zAxis[r][c], 1e-6, "KFZW[$r][$c] must show stored value")
                    }
                }
                assertTrue(fractionalPrimary > 0, "rescaled KFZW must have fractional unrounded cells")

                var fractionalSwitched = 0
                for (r in swCalc.zAxis.indices) {
                    for (c in swCalc.zAxis[r].indices) {
                        val expected = BinWriter.storedValue(sw.definition.zAxis, swCalc.zAxis[r][c])
                        if (abs(swCalc.zAxis[r][c] - expected) > 1e-4) fractionalSwitched++
                        assertEquals(expected, swOut.zAxis[r][c], 1e-6, "KFZW2[$r][$c] must show stored value")
                    }
                }
                assertTrue(fractionalSwitched > 0, "rescaled KFZW2 must have fractional unrounded cells")

                // Typing one cell in KFZW must record ONLY that 1 edit.
                val typedPrimary = Map3d(out).also { it.zAxis[5][2] = out.zAxis[5][2] - 1.5 }
                vm.updateSingleCalculated(typedPrimary)
                val editsPrimary = assertNotNull(vm.uiState.value.edits)
                assertEquals(1, editsPrimary.count, "only the 1 typed KFZW cell should be marked edited")
                assertTrue(editsPrimary.isTyped(5, 2))
                assertFalse(editsPrimary.isTyped(8, 2))

                // Typing one cell in KFZW2 must likewise record ONLY that 1 edit.
                vm.showSwitched(true)
                val swBeforeType = assertNotNull(vm.uiState.value.switched?.output)
                val typedSwitched = Map3d(swBeforeType).also { it.zAxis[5][2] = swBeforeType.zAxis[5][2] - 1.5 }
                vm.updateSingleCalculated(typedSwitched)
                val editsSwitched = assertNotNull(vm.uiState.value.switched?.edits)
                assertEquals(1, editsSwitched.count, "only the 1 typed KFZW2 cell should be marked edited")
                assertTrue(editsSwitched.isTyped(5, 2))
                assertFalse(editsSwitched.isTyped(8, 2))
            } finally {
                vm.close()
                scope.close()
            }
        }
    }
}

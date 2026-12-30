package ui.screens

import data.model.EcuPlatform
import data.profile.ConfigurationProfile
import data.project.CarContext
import di.MxTKoin
import domain.port.CalibrationMapSlot
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.koin.core.parameter.parametersOf
import support.TestCarFixture
import ui.screens.kfvpdksd.KfvpdksdViewModel
import ui.screens.plsol.PbrintsSource
import ui.screens.plsol.PlsolViewModel
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * #419: hand-typed Boost Request `pbrints_w` (including `0`) and Throttle Handoff manual `PSPVDKUG`
 * must persist per car in `car.json` and come back across an app restart.
 */
class TypedSettingsRestartPersistenceTest {

    private val bin551m = File("example/me7/bin/8D0907551M-0002.bin")
    private val xdf551m = File("example/me7/xdf/8D0907551M-20190711.xdf")

    @Test
    fun `typed zero pbrints_w stays TYPED across app restart until a log supplies pbrints_w`(@TempDir tempDir: File) {
        val storeRoot = File(tempDir, "store")
        val logWithoutPbrints = writeMed17Log(File(tempDir, "no_pbrints.csv"), withPbrints = false)
        val logWithPbrints = writeMed17Log(File(tempDir, "with_pbrints.csv"), withPbrints = true)

        val carId: String
        val customerId: String
        TestCarFixture.unconfined(root = storeRoot, deleteRootOnClose = false).use { first ->
            val opened = first.openCar(family = EcuPlatform.MED17, bin = null, carName = "RS3 Restart")
            carId = opened.car.id
            customerId = opened.customer.id
            val ctx = CarContext.forPlatform(EcuPlatform.MED17)
            val (scope, _) = MxTKoin.openCarScope(first.koin, ctx, "plsol-first")
            val vm = scope.get<PlsolViewModel> { parametersOf(ctx) }
            try {
                assertEquals(PbrintsSource.MISSING, vm.uiState.value.pbrintsSource)
                assertTrue(vm.uiState.value.pbrintsNoteText.orEmpty().contains("reads low"))

                vm.updatePbrints("0")
                assertEquals(PbrintsSource.TYPED, vm.uiState.value.pbrintsSource)
                assertEquals("pbrints_w entered by hand: using 0.0 hPa", vm.uiState.value.pbrintsNoteText)
            } finally {
                vm.close()
                scope.close()
            }
        }

        // App restarts on the same store root: typed 0 must still be TYPED with no "reads low" warning.
        TestCarFixture.unconfined(root = storeRoot, deleteRootOnClose = false).use { restarted ->
            restarted.controller.openCustomer(customerId)
            restarted.controller.openCar(carId)
            val ctx = CarContext.forPlatform(EcuPlatform.MED17)
            val (scope, _) = MxTKoin.openCarScope(restarted.koin, ctx, "plsol-restarted")
            val vm = scope.get<PlsolViewModel> { parametersOf(ctx) }
            try {
                assertEquals("0.0", vm.uiState.value.pbrints)
                assertEquals(
                    PbrintsSource.TYPED,
                    vm.uiState.value.pbrintsSource,
                    "a typed 0 must stay TYPED across restart",
                )
                assertEquals("pbrints_w entered by hand: using 0.0 hPa", vm.uiState.value.pbrintsNoteText)
                assertFalse(vm.uiState.value.pbrintsNoteText.orEmpty().contains("reads low"))

                // Loading a log without pbrints_w must keep TYPED (not revert to MISSING / "reads low").
                vm.loadLogFiles(listOf(logWithoutPbrints), logWithoutPbrints.name)
                assertEquals(PbrintsSource.TYPED, vm.uiState.value.pbrintsSource)
                assertFalse(vm.uiState.value.pbrintsNoteText.orEmpty().contains("reads low"))

                // Loading a log with pbrints_w replaces the typed value with LOGGED.
                vm.loadLogFiles(listOf(logWithPbrints), logWithPbrints.name)
                assertEquals(PbrintsSource.LOGGED, vm.uiState.value.pbrintsSource)
                assertEquals("40.0", vm.uiState.value.pbrints)
            } finally {
                vm.close()
                scope.close()
            }
        }

        // Next restart after a logged value should restore SAVED, not TYPED.
        TestCarFixture.unconfined(root = storeRoot, deleteRootOnClose = false).use { afterLog ->
            afterLog.controller.openCustomer(customerId)
            afterLog.controller.openCar(carId)
            val ctx = CarContext.forPlatform(EcuPlatform.MED17)
            val (scope, _) = MxTKoin.openCarScope(afterLog.koin, ctx, "plsol-after-log")
            val vm = scope.get<PlsolViewModel> { parametersOf(ctx) }
            try {
                assertEquals("40.0", vm.uiState.value.pbrints)
                assertEquals(PbrintsSource.SAVED, vm.uiState.value.pbrintsSource)
            } finally {
                vm.close()
                scope.close()
            }
        }
    }

    @Test
    fun `typed PSPVDKUG survives app restart and fills unreachable KFVPDKSD cells`(@TempDir tempDir: File) {
        val storeRoot = File(tempDir, "store")
        val xdfWithoutPspvdkug = stripPspvdkugFromXdf(xdf551m, File(tempDir, "no_pspvdkug.xdf"))
        val baseBoostLog = writeMe7BaseBoostLog(File(tempDir, "base_boost.csv"))

        val carId: String
        val customerId: String
        TestCarFixture.unconfined(root = storeRoot, deleteRootOnClose = false).use { first ->
            val opened = first.openCar(
                family = EcuPlatform.ME7,
                bin = bin551m,
                xdf = xdfWithoutPspvdkug,
                carName = "S4 Restart",
            )
            carId = opened.car.id
            customerId = opened.customer.id
            val kfvpdksdDef = first.defs.first { it.tableName == "KFVPDKSD" }
            first.selectMap(CalibrationMapSlot.KFVPDKSD, kfvpdksdDef)

            val ctx = CarContext.forPlatform(EcuPlatform.ME7)
            val (scope, _) = MxTKoin.openCarScope(first.koin, ctx, "kfvpdksd-first")
            val vm = scope.get<KfvpdksdViewModel> { parametersOf(ctx) }
            try {
                assertTrue(vm.uiState.value.isPspvdkugMissingFromDefinition, "fixture XDF must omit PSPVDKUG")
                vm.updateManualPspvdkug("0.88")
                assertEquals("0.88", vm.uiState.value.manualPspvdkugText)
            } finally {
                vm.close()
                scope.close()
            }
        }

        // App restarts on the same store root: typed PSPVDKUG must come back and govern unreachable cells.
        TestCarFixture.unconfined(root = storeRoot, deleteRootOnClose = false).use { restarted ->
            restarted.controller.openCustomer(customerId)
            restarted.controller.openCar(carId)
            restarted.awaitTables()

            val ctx = CarContext.forPlatform(EcuPlatform.ME7)
            val (scope, _) = MxTKoin.openCarScope(restarted.koin, ctx, "kfvpdksd-restarted")
            val vm = scope.get<KfvpdksdViewModel> { parametersOf(ctx) }
            try {
                assertTrue(vm.uiState.value.isPspvdkugMissingFromDefinition)
                assertEquals(
                    "0.88",
                    vm.uiState.value.manualPspvdkugText,
                    "typed PSPVDKUG must survive app restart",
                )

                vm.loadLogFiles(listOf(baseBoostLog), baseBoostLog.name)
                assertTrue(
                    vm.uiState.value.hasResult,
                    "expected calculated KFVPDKSD result; problem=${vm.uiState.value.problem}",
                )
                val output = requireNotNull(vm.uiState.value.outputMap)
                val sampledRow = output.yAxis.indexOfFirst { it in 1900.0..2200.0 }
                assertTrue(sampledRow >= 0, "expected a sampled RPM row near 2000 rpm in ${output.yAxis.toList()}")
                // Below the base-boost ratio (first column), 551M KFVPDKSD stores throttled ratio in percent (~88% vs ~95% fallback).
                val throttledCell = output.zAxis[sampledRow].first()
                assertTrue(
                    throttledCell in 87.0..89.0,
                    "expected throttled cell filled near typed PSPVDKUG 0.88 (~88%, not ~95% fallback), got $throttledCell",
                )
                // The steady map takes the same value.
                val steadyCell = requireNotNull(vm.uiState.value.steadyMap).zAxis[sampledRow].first()
                assertTrue(steadyCell in 87.0..89.0, "KFVPDKSE follows the typed PSPVDKUG too, got $steadyCell")
            } finally {
                vm.close()
                scope.close()
            }
        }
    }

    @Test
    fun `a loaded profile's PSPVDKUG replaces the typed one on the open page`(@TempDir tempDir: File) {
        val xdfWithoutPspvdkug = stripPspvdkugFromXdf(xdf551m, File(tempDir, "no_pspvdkug.xdf"))
        TestCarFixture.unconfined(root = File(tempDir, "store")).use { fixture ->
            fixture.openCar(family = EcuPlatform.ME7, bin = bin551m, xdf = xdfWithoutPspvdkug, carName = "S4 Profile")
            fixture.selectMap(CalibrationMapSlot.KFVPDKSD, fixture.defs.first { it.tableName == "KFVPDKSD" })
            val ctx = CarContext.forPlatform(EcuPlatform.ME7)
            val (scope, _) = MxTKoin.openCarScope(fixture.koin, ctx, "kfvpdksd-profile")
            val vm = scope.get<KfvpdksdViewModel> { parametersOf(ctx) }
            try {
                vm.updateManualPspvdkug("0.88")
                val log = writeMe7BaseBoostLog(File(tempDir, "base_boost.csv"))
                vm.loadLogFiles(listOf(log), log.name)

                val file = File(tempDir, "Stage 1.mxtprofile.json")
                file.writeText("""{"name":"Stage 1","ecuPlatform":"ME7","kfvpdksd":{"manualPspvdkug":"0.92"}}""")
                val profile = fixture.workspace.loadProfileFromFile(file).getOrThrow()

                assertNull(fixture.workspace.applyProfileToCar(profile))
                assertEquals("0.92", vm.uiState.value.manualPspvdkugText)
                // Both maps are calculated again with the loaded value.
                val state = vm.uiState.value
                for (map in listOf(requireNotNull(state.outputMap), requireNotNull(state.steadyMap))) {
                    val cell = map.zAxis[map.yAxis.indexOfFirst { it in 1900.0..2200.0 }].first()
                    assertTrue(cell in 91.0..93.0, "expected the loaded 0.92, got $cell")
                }
            } finally {
                vm.close()
                scope.close()
            }
        }
    }

    @Test
    fun `a typed pbrints_w a loaded profile leaves alone reads as typed before and after a restart`(@TempDir tempDir: File) {
        val storeRoot = File(tempDir, "store")
        val carId: String
        val customerId: String
        TestCarFixture.unconfined(root = storeRoot, deleteRootOnClose = false).use { first ->
            val opened = first.openCar(family = EcuPlatform.MED17, bin = null, carName = "RS3 Profile")
            carId = opened.car.id
            customerId = opened.customer.id
            val ctx = CarContext.forPlatform(EcuPlatform.MED17)
            val (scope, _) = MxTKoin.openCarScope(first.koin, ctx, "plsol-profile")
            val vm = scope.get<PlsolViewModel> { parametersOf(ctx) }
            try {
                vm.updatePbrints("35")
                assertNull(
                    first.workspace.applyProfileToCar(
                        ConfigurationProfile(name = "Stage 1", ecuPlatform = EcuPlatform.MED17.name)
                    )
                )
                assertEquals("35.0", vm.uiState.value.pbrints)
                assertEquals(PbrintsSource.TYPED, vm.uiState.value.pbrintsSource)
            } finally {
                vm.close()
                scope.close()
            }
        }
        TestCarFixture.unconfined(root = storeRoot, deleteRootOnClose = false).use { restarted ->
            restarted.controller.openCustomer(customerId)
            restarted.controller.openCar(carId)
            val ctx = CarContext.forPlatform(EcuPlatform.MED17)
            val (scope, _) = MxTKoin.openCarScope(restarted.koin, ctx, "plsol-profile-restarted")
            val vm = scope.get<PlsolViewModel> { parametersOf(ctx) }
            try {
                assertEquals("35.0", vm.uiState.value.pbrints)
                assertEquals(PbrintsSource.TYPED, vm.uiState.value.pbrintsSource)
            } finally {
                vm.close()
                scope.close()
            }
        }
    }

    private fun writeMed17Log(file: File, withPbrints: Boolean): File {
        val pbHeader = if (withPbrints) ",Pbrints(pbrints_w) (hPa)" else ""
        fun row(t: Double, load: Double, psrg: Double, pu: Double, wdkba: Double, fup: Double, pbrints: Double, tans: Double) =
            "$t,$load,$psrg,$pu,$wdkba,$fup,$tans" + if (withPbrints) ",$pbrints" else ""
        file.writeText(
            listOf(
                "DS1 firmware:test,MED17",
                "Time(s),Load(rl_w) (%),Pressure(psrg_w) (hPa),Baro(pu_w) (hPa),Throttle(wdkba) (%)," +
                    "Ve(fupsrls_w) (-),Charge temp(tans) (C)$pbHeader",
                row(0.0, 40.0, 900.0, 1000.0, 20.0, 0.5, 999.0, 50.0),
                row(0.1, 150.0, 1500.0, 1000.0, 95.0, 0.1000, 30.0, 18.0),
                row(0.2, 160.0, 1580.0, 1010.0, 95.0, 0.1100, 50.0, 30.0),
            ).joinToString("\n"),
        )
        return file
    }

    private fun stripPspvdkugFromXdf(source: File, target: File): File {
        val xml = source.readText()
        val stripped = Regex("""<XDFCONSTANT\b[^>]*>.*?<title>PSPVDKUG</title>.*?</XDFCONSTANT>""", RegexOption.DOT_MATCHES_ALL)
            .replace(xml, "")
        target.writeText(stripped)
        return target
    }

    private fun writeMe7BaseBoostLog(file: File): File {
        val rows = mutableListOf(
            "ME7Logger test",
            "TIME,nmot,wdkba,pvdks_w,pus_w,ldtvm",
            "s,rpm,%,mbar,mbar,%",
        )
        var t = 0.0
        for (rpm in listOf(1500.0, 2000.0, 2500.0, 3000.0, 3500.0, 4000.0, 4500.0, 5000.0, 5500.0, 6000.0)) {
            val pvdks = 1150.0 + (rpm - 1500.0) * 0.08
            rows += "$t,$rpm,95.0,$pvdks,1000.0,0.0"
            t += 0.1
        }
        file.writeText(rows.joinToString("\n"))
        return file
    }
}

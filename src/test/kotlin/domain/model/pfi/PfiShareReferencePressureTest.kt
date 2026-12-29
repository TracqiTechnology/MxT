package domain.model.pfi

import data.model.EcuPlatform
import data.profile.ConfigurationProfile
import data.profile.DualInjectionConfig
import data.project.CarSetup
import data.project.ProjectStore
import domain.model.presets.InjectorPresets
import domain.port.DualInjectionSettings
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import support.TestCarFixture
import ui.screens.dualinjection.DualInjectionUiState
import java.io.File
import kotlin.math.sqrt
import kotlin.test.assertEquals

/**
 * #414: KRKATE is the injector constant at 100 bar GDI rail pressure (KLTIKRPR = 1.0 at 100 bar)
 * and KRKATEPFI / FRLFSDP is 1.0 at 3.0 bar PFI differential pressure.
 */
class PfiShareReferencePressureTest {

    @Test
    fun `default pressure context, settings, presets, and UI state use 100 bar GDI and 3 bar PFI reference`() {
        val ctx = InjectionPressureContext()
        assertEquals(100.0, ctx.referenceGdiRailBarAbsolute, 1e-9)
        assertEquals(3.0, ctx.referencePfiDifferentialBar, 1e-9)
        assertEquals(240.0, ctx.operatingGdiRailBarAbsolute, 1e-9)
        assertEquals(4.0, ctx.operatingPfiRailGaugeBar, 1e-9)

        // At 240 bar operating rail, KRKATE (calibrated at 100 bar) scales by sqrt(100 / 240) ≈ 0.6455.
        assertEquals(0.0322 * sqrt(100.0 / 240.0), ctx.effectiveDirectKrkte(0.0322), 1e-9)
        assertEquals(0.2384 * sqrt(3.0 / 4.0), ctx.effectivePortKrkte(0.2384), 1e-9)

        assertEquals(100.0, DualInjectionSettings().referenceDirectPressureBarAbsolute, 1e-9)
        assertEquals(3.0, DualInjectionSettings().referencePortDifferentialPressureBar, 1e-9)
        assertEquals(100.0, DualInjectionConfig().referenceDirectPressureBarAbsolute, 1e-9)
        assertEquals(3.0, DualInjectionConfig().referencePortDifferentialPressureBar, 1e-9)
        assertEquals("100.0", DualInjectionUiState().split.referenceGdiPressure)
        assertEquals("3.0", DualInjectionUiState().split.referencePfiPressure)

        assertEquals(100.0, InjectorPresets.DAZA_GDI.fuelPressureBar, 1e-9)
        assertEquals(100.0, InjectorPresets.DNWA_GDI.fuelPressureBar, 1e-9)
        assertEquals(3.0, InjectorPresets.DAZA_PFI.fuelPressureBar, 1e-9)
        assertEquals(3.0, InjectorPresets.DNWA_PFI.fuelPressureBar, 1e-9)
    }

    @Test
    fun `legacy car json with old 240 bar GDI and 4 bar PFI defaults migrates on reload while custom and explicit values stay`(@TempDir dir: File) {
        val storeRoot = File(dir, "store")
        val legacyCarId: String
        val customCarId: String
        val explicitCarId: String

        TestCarFixture(root = storeRoot, deleteRootOnClose = false).use { fx ->
            legacyCarId = fx.openCar(
                family = EcuPlatform.MED17,
                carName = "Legacy defaults RS3",
                setup = CarSetup(settings = ConfigurationProfile(ecuPlatform = EcuPlatform.MED17.name)),
            ).car.id
            customCarId = fx.openCar(
                family = EcuPlatform.MED17,
                carName = "Custom 220 bar RS3",
                setup = CarSetup(
                    settings = ConfigurationProfile(
                        ecuPlatform = EcuPlatform.MED17.name,
                        dualInjection = DualInjectionConfig(referenceDirectPressureBarAbsolute = 220.0),
                    )
                ),
            ).car.id
            explicitCarId = fx.openCar(
                family = EcuPlatform.MED17,
                carName = "Explicit 240 bar RS3",
                setup = CarSetup(settings = ConfigurationProfile(ecuPlatform = EcuPlatform.MED17.name)),
            ).car.id
            fx.settings.saveDualInjectionSettings(
                DualInjectionSettings(referenceDirectPressureBarAbsolute = 240.0)
            )
        }

        // Rewrite legacy and custom car.json files to simulate pre-#414 JSON without any migration marker.
        fun stripToLegacy(carId: String, gdiRef: Double, pfiRef: Double) {
            val file = File(storeRoot, "cars/$carId/car.json")
            val json = Json { prettyPrint = true }
            val root = json.parseToJsonElement(file.readText()).jsonObject
            val setup = root["setup"]!!.jsonObject
            val settings = setup["settings"]!!.jsonObject
            val dual = settings["dualInjection"]!!.jsonObject.toMutableMap().apply {
                remove("referenceDirectPressureMigrated")
                put("referenceDirectPressureBarAbsolute", JsonPrimitive(gdiRef))
                put("referencePortDifferentialPressureBar", JsonPrimitive(pfiRef))
            }
            val updated = root.toMutableMap().apply {
                put("setup", JsonObject(setup.toMutableMap().apply {
                    put("settings", JsonObject(settings.toMutableMap().apply {
                        put("dualInjection", JsonObject(dual))
                    }))
                }))
            }
            file.writeText(json.encodeToString(JsonObject.serializer(), JsonObject(updated)))
        }

        stripToLegacy(legacyCarId, gdiRef = 240.0, pfiRef = 4.0)
        stripToLegacy(customCarId, gdiRef = 220.0, pfiRef = 3.5)

        val reloaded = ProjectStore(storeRoot)
        val legacyDual = reloaded.cars.value.single { it.id == legacyCarId }.setup.settings!!.dualInjection
        val customDual = reloaded.cars.value.single { it.id == customCarId }.setup.settings!!.dualInjection
        val explicitDual = reloaded.cars.value.single { it.id == explicitCarId }.setup.settings!!.dualInjection

        assertEquals(100.0, legacyDual.referenceDirectPressureBarAbsolute, 1e-9, "legacy 240 bar GDI default must migrate to 100 bar")
        assertEquals(3.0, legacyDual.referencePortDifferentialPressureBar, 1e-9, "legacy 4 bar PFI default must migrate to 3 bar")
        assertEquals(220.0, customDual.referenceDirectPressureBarAbsolute, 1e-9, "custom GDI reference pressure must survive")
        assertEquals(3.5, customDual.referencePortDifferentialPressureBar, 1e-9, "custom PFI reference pressure must survive")
        assertEquals(240.0, explicitDual.referenceDirectPressureBarAbsolute, 1e-9, "post-migration explicit 240 bar must survive")
    }
}

package data.project

import data.model.EcuPlatform
import data.profile.ConfigurationProfile
import ecu.registry.EcuModules
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.doubleOrNull

/**
 * Shared constants for first-start project store migration (see [LegacyPreferencesMigration] and
 * [data.repository.AppProjectController.startup]), and the `car.json` migrations.
 */
object ProjectMigration {
    const val CUSTOMER_NAME = "You"

    /**
     * [car] as read from [raw]. A car saved before [CarHardware] takes its hardware from the numbers its
     * calculator pages hold.
     */
    fun withHardware(car: Car, raw: JsonObject): Car {
        val setup = raw["setup"] as? JsonObject
        if (setup?.containsKey("hardware") == true) return car
        val settings = car.setup.settings ?: return car
        val stored = setup?.get("settings") as? JsonObject
        val hardware = hardwareFrom(car.family) { section, key ->
            ((stored?.get(section) as? JsonObject)?.get(key) as? JsonPrimitive)?.doubleOrNull
        }
        return car.copy(setup = car.setup.copy(hardware = hardware, settings = settings.withHardware(hardware)))
    }

    /**
     * [car] as read from [raw]. A car saved before #414 stored the old 240 bar GDI (and/or 4 bar PFI)
     * default reference pressures; migrate those defaults to 100 bar / 3 bar while keeping custom values
     * and any post-migration explicit 240 bar setting intact.
     */
    fun withReferencePressures(car: Car, raw: JsonObject): Car {
        val settings = car.setup.settings ?: return car
        val dualJson = ((raw["setup"] as? JsonObject)?.get("settings") as? JsonObject)?.get(DUAL) as? JsonObject
            ?: return car
        if (dualJson.containsKey("referenceDirectPressureMigrated")) return car
        val di = settings.dualInjection
        val nextGdi = if (di.referenceDirectPressureBarAbsolute == LEGACY_GDI_REFERENCE_BAR) {
            DEFAULT_GDI_REFERENCE_BAR
        } else {
            di.referenceDirectPressureBarAbsolute
        }
        val nextPfi = if (di.referencePortDifferentialPressureBar == LEGACY_PFI_REFERENCE_BAR) {
            DEFAULT_PFI_REFERENCE_BAR
        } else {
            di.referencePortDifferentialPressureBar
        }
        return car.copy(
            setup = car.setup.copy(
                settings = settings.copy(
                    dualInjection = di.copy(
                        referenceDirectPressureBarAbsolute = nextGdi,
                        referencePortDifferentialPressureBar = nextPfi,
                        referenceDirectPressureMigrated = true,
                    )
                )
            )
        )
    }

    /** The hardware [settings] built in memory say is fitted (a first-start import of old preferences). */
    fun hardwareFrom(family: EcuPlatform, settings: ConfigurationProfile): CarHardware =
        hardwareFrom(family) { section, key ->
            when (section to key) {
                PRIMARY to SIZE -> settings.primaryFueling.fuelInjectorSize
                OPEN_LOOP to SIZE -> settings.openLoopFueling.fuelInjectorSize
                DUAL to PORT -> settings.dualInjection.portInjectorFlowRateCcMin
                DUAL to DIRECT -> settings.dualInjection.directInjectorFlowRateCcMin
                else -> null
            }
        }

    /**
     * Only a number that is not the profile's default says anything about the car: every save writes the defaults
     * out too, and MxT cannot tell an entered default from one it filled in.
     */
    private fun hardwareFrom(family: EcuPlatform, stored: (section: String, key: String) -> Double?): CarHardware {
        val defaults = ConfigurationProfile()
        fun entered(section: String, key: String, default: Double): Double? =
            stored(section, key)?.takeIf { it.isFinite() && it > 0.0 && it != default }

        val capabilities = EcuModules.forPlatform(family).workflow.capabilities
        if (capabilities.hasDualInjection) {
            return CarHardware(
                portCcMinAt3Bar = entered(DUAL, PORT, defaults.dualInjection.portInjectorFlowRateCcMin),
                directCcMinAt100Bar = entered(DUAL, DIRECT, defaults.dualInjection.directInjectorFlowRateCcMin),
            )
        }
        val primary = entered(PRIMARY, SIZE, defaults.primaryFueling.fuelInjectorSize)
        // Only a family with an MLHFM has an Open Loop page to hold a size of its own.
        val openLoop = if (capabilities.hasMlhfmTable) entered(OPEN_LOOP, SIZE, defaults.openLoopFueling.fuelInjectorSize) else null
        return if (primary != null && openLoop != null && primary != openLoop) {
            CarHardware(legacyInjectorConflict = LegacyInjectorConflict(primary, openLoop))
        } else {
            CarHardware(injectorCcMin = primary ?: openLoop)
        }
    }

    private const val PRIMARY = "primaryFueling"
    private const val OPEN_LOOP = "openLoopFueling"
    private const val DUAL = "dualInjection"
    private const val SIZE = "fuelInjectorSize"
    private const val PORT = "portInjectorFlowRateCcMin"
    private const val DIRECT = "directInjectorFlowRateCcMin"
    private const val LEGACY_GDI_REFERENCE_BAR = 240.0
    private const val DEFAULT_GDI_REFERENCE_BAR = 100.0
    private const val LEGACY_PFI_REFERENCE_BAR = 4.0
    private const val DEFAULT_PFI_REFERENCE_BAR = 3.0
}

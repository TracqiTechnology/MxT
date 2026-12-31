package domain.model.krkte

import data.model.EcuPlatform
import data.parser.xdf.TableDefinition
import domain.math.map.Map3d
import ecu.api.MapWriteTargetPolicy
import ecu.registry.EcuModules

object KrkteCalculator {
    private const val MILLIS_PER_MINUTE = 1.6667e-5

    data class Ds1KrkteSlots(
        val gasolineSlots: List<TableDefinition>,
        val ethanolSlots: List<TableDefinition>
    ) {
        val totalCount: Int get() = gasolineSlots.size + ethanolSlots.size
        val hasSlots: Boolean get() = totalCount > 0
    }

    fun calculateKrkte(
        airDensityGramsPerDecimetersCubed: Double,
        cylinderDisplacementDecimetersCubed: Double,
        fuelInjectorSizeCubicCentimeters: Double,
        gasolineGramsPerCubicCentimeter: Double,
        stoichiometricAirFuelRatio: Double
    ): Double {
        return (airDensityGramsPerDecimetersCubed * cylinderDisplacementDecimetersCubed) /
                (100 * MILLIS_PER_MINUTE * stoichiometricAirFuelRatio * fuelInjectorSizeCubicCentimeters * gasolineGramsPerCubicCentimeter)
    }

    /**
     * Enumerates DS1 map-switched flex-fuel KRKATE scalar slots (`Gasoline 0..N` and
     * `Ethanol 0..N`) from the loaded XDF definitions for either PFI (`KRKATEPFI`) or
     * GDI (`KRKATE` excluding `KRKATEPFI`).
     *
     * Delegates to [Ds1MapWriteTargetPolicy] as the single authoritative DS1 target policy.
     */
    fun enumerateDs1Slots(
        maps: List<Pair<TableDefinition, Map3d>>,
        isGdi: Boolean
    ): Ds1KrkteSlots {
        val family = if (isGdi) {
            MapWriteTargetPolicy.CalibrationMapFamily.KRKATE_GDI
        } else {
            MapWriteTargetPolicy.CalibrationMapFamily.KRKATE_PFI
        }
        val catalog = EcuModules.forPlatform(EcuPlatform.MED17).writeTargetPolicy.discoverTargets(family, maps)
        return Ds1KrkteSlots(
            gasolineSlots = catalog.gasolineSlots.map { it.definition },
            ethanolSlots = catalog.ethanolSlots.map { it.definition }
        )
    }
}

/** The value of an injector constant's map, or null where it holds none that can be used, or is a table. */
fun krkateValue(table: Pair<TableDefinition, Map3d>?): Double? =
    table?.second?.zAxis?.singleOrNull()?.singleOrNull()?.takeIf { it.isFinite() && it > 0.0 }

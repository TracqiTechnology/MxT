package domain.model.pfi

import data.parser.xdf.TableDefinition
import domain.math.map.Map3d
import domain.model.injector.InjectorScalingSolver
import domain.model.injector.InjectorSpec
import domain.model.krkte.KrkteCalculator

/** Fuel physical properties for one endpoint of a MED17 flex-fuel calibration (E0 or E100). */
data class Med17FuelSpec(
    val densityGramsPerCm3: Double,
    val stoichAfr: Double,
)

/**
 * Inputs for MED17 dual-fuel (`E0` + `E100`) injector constant calculation (`KRKATEPFI` / `KRKATE`).
 *
 * Rated flow is specified at [ratedPressureBar] and Bernoulli-normalized to the ECU's reference
 * rail/differential pressure [ecuReferencePressureBar] (where runtime pressure compensation
 * `FRLFSDP` / `KLTIKRPR` equals `1.0`).
 */
data class Med17InjectorInput(
    val airDensityGramsPerDm3: Double = DEFAULT_AIR_DENSITY_G_PER_DM3,
    val engineDisplacementLiters: Double = DEFAULT_EA855_DISPLACEMENT_L,
    val cylinderCount: Int = DEFAULT_EA855_CYLINDERS,
    val ratedFlowCcPerMin: Double,
    val ratedPressureBar: Double,
    val ecuReferencePressureBar: Double = ratedPressureBar,
    val e0Fuel: Med17FuelSpec = DEFAULT_E0_FUEL,
    val e100Fuel: Med17FuelSpec = DEFAULT_E100_FUEL,
) {
    companion object {
        const val DEFAULT_AIR_DENSITY_G_PER_DM3: Double = 1.2929
        const val DEFAULT_EA855_DISPLACEMENT_L: Double = 2.480
        const val DEFAULT_EA855_CYLINDERS: Int = 5
        val DEFAULT_E0_FUEL = Med17FuelSpec(densityGramsPerCm3 = 0.755, stoichAfr = 14.7)
        val DEFAULT_E100_FUEL = Med17FuelSpec(densityGramsPerCm3 = 0.789, stoichAfr = 9.0)
    }
}

/** Calculated MED17 dual-fuel (`E0` and `E100`) injector constants at ECU reference pressure. */
data class Med17InjectorResult(
    val cylinderDisplacementDm3: Double,
    val pressureScaleFactor: Double,
    val effectiveFlowAtRefCcPerMin: Double,
    val krkteE0MsPerPct: Double,
    val krkteE100MsPerPct: Double,
    val warnings: List<String>,
)

/**
 * Pure MED17 dual-fuel injector calculator composing [KrkteCalculator.calculateKrkte] (once per
 * fuel: E0 gasoline and E100 ethanol) with [InjectorScalingSolver.computeKrkteScaling] for
 * Bernoulli pressure normalization from datasheet rated pressure to ECU reference pressure.
 */
object Med17InjectorCalculator {
    const val DEFAULT_PFI_REFERENCE_PRESSURE_BAR: Double = 3.0
    /** The ECU's rail-pressure correction is neutral at 100 bar: KRKATE_GDI is the constant at 100 bar. */
    const val DEFAULT_GDI_REFERENCE_PRESSURE_BAR: Double = 100.0
    const val DAZA_TARGET_DI_ON_TIME_MS: Double = 6.0
    const val DNWA_TARGET_DI_ON_TIME_MS: Double = 5.0

    fun calculate(input: Med17InjectorInput): Med17InjectorResult {
        require(input.airDensityGramsPerDm3.isFinite() && input.airDensityGramsPerDm3 > 0.0) {
            "Air density must be a finite positive number"
        }
        require(input.engineDisplacementLiters.isFinite() && input.engineDisplacementLiters > 0.0) {
            "Engine displacement must be a finite positive number"
        }
        require(input.cylinderCount > 0) {
            "Number of cylinders must be positive"
        }
        require(input.ratedFlowCcPerMin.isFinite() && input.ratedFlowCcPerMin > 0.0) {
            "Injector flow rate must be a finite positive number"
        }
        require(input.ratedPressureBar.isFinite() && input.ratedPressureBar > 0.0) {
            "Rated fuel pressure must be a finite positive number"
        }
        require(input.ecuReferencePressureBar.isFinite() && input.ecuReferencePressureBar > 0.0) {
            "ECU reference pressure must be a finite positive number"
        }
        validateFuel("E0", input.e0Fuel)
        validateFuel("E100", input.e100Fuel)

        val cylinderDisplacementDm3 = input.engineDisplacementLiters / input.cylinderCount.toDouble()

        val baseE0 = KrkteCalculator.calculateKrkte(
            airDensityGramsPerDecimetersCubed = input.airDensityGramsPerDm3,
            cylinderDisplacementDecimetersCubed = cylinderDisplacementDm3,
            fuelInjectorSizeCubicCentimeters = input.ratedFlowCcPerMin,
            gasolineGramsPerCubicCentimeter = input.e0Fuel.densityGramsPerCm3,
            stoichiometricAirFuelRatio = input.e0Fuel.stoichAfr,
        )
        val baseE100 = KrkteCalculator.calculateKrkte(
            airDensityGramsPerDecimetersCubed = input.airDensityGramsPerDm3,
            cylinderDisplacementDecimetersCubed = cylinderDisplacementDm3,
            fuelInjectorSizeCubicCentimeters = input.ratedFlowCcPerMin,
            gasolineGramsPerCubicCentimeter = input.e100Fuel.densityGramsPerCm3,
            stoichiometricAirFuelRatio = input.e100Fuel.stoichAfr,
        )

        // Pass a non-zero nominal dead time so computeKrkteScaling returns pure Bernoulli
        // pressure scaling without emitting an unrelated zero-dead-time warning.
        val ratedSpec = InjectorSpec(
            flowRateCcPerMin = input.ratedFlowCcPerMin,
            fuelPressureBar = input.ratedPressureBar,
            operatingPressureBar = input.ratedPressureBar,
            deadTimeMs = 1.0,
        )
        val ecuRefSpec = InjectorSpec(
            flowRateCcPerMin = input.ratedFlowCcPerMin,
            fuelPressureBar = input.ratedPressureBar,
            operatingPressureBar = input.ecuReferencePressureBar,
            deadTimeMs = 1.0,
        )
        val scaling = InjectorScalingSolver.computeKrkteScaling(ratedSpec, ecuRefSpec)
        val pressureScaleFactor = scaling.scaleFactor
        val krkteE0 = baseE0 * pressureScaleFactor
        val krkteE100 = baseE100 * pressureScaleFactor
        val effectiveFlow = input.ratedFlowCcPerMin / pressureScaleFactor

        return Med17InjectorResult(
            cylinderDisplacementDm3 = cylinderDisplacementDm3,
            pressureScaleFactor = pressureScaleFactor,
            effectiveFlowAtRefCcPerMin = effectiveFlow,
            krkteE0MsPerPct = krkteE0,
            krkteE100MsPerPct = krkteE100,
            warnings = scaling.warnings,
        )
    }

    /**
     * Computes a Z-only `TVUB_PFI` dead-time curve resampled onto [targetMap]'s native voltage axis.
     * Uses [voltageTableMs] when non-empty; otherwise estimates the 1/V curve from [deadTimeAt14vMs].
     */
    fun computePortTvub(
        deadTimeAt14vMs: Double,
        voltageTableMs: Map<Double, Double>,
        targetMap: Map3d,
    ): Map3d {
        val spec = InjectorSpec(
            flowRateCcPerMin = 145.0,
            fuelPressureBar = DEFAULT_PFI_REFERENCE_PRESSURE_BAR,
            deadTimeMs = deadTimeAt14vMs,
            deadTimeVoltageTable = voltageTableMs,
        )
        val tvub = InjectorScalingSolver.computeTvub(spec)
        return InjectorScalingSolver.resampleTvubForMap(tvub, targetMap)
    }

    /**
     * Resolves the hardware-appropriate maximum full-load DI on-time target:
     * `5.0` ms on DNWA (OPF / 404H / 404L, ~1333 cc/min GDI) and `6.0` ms on DAZA (non-OPF / 404E, ~1077 cc/min GDI).
     */
    fun defaultTargetDiOnTimeMs(
        binFileName: String? = null,
        tables: List<Pair<TableDefinition, Map3d>> = emptyList(),
        directInjectorFlowCcMin: Double? = null,
        gdiKrkateMsPerPct: Double? = null,
    ): Double {
        // The definition says which engine it is. A project names its BIN R1.bin, and an upgraded injector changes
        // the flow and KRKATE, so those count only when the definition has neither marker.
        fun hasMain(marker: String) = tables.any { (def, _) ->
            def.tableName.contains(marker, ignoreCase = true) && def.tableName.contains("(MAIN)", ignoreCase = true)
        }
        if (hasMain("Ignition GDI+-PFI") || tables.any { (def, _) -> def.tableName.contains("DNWA", ignoreCase = true) }) {
            return DNWA_TARGET_DI_ON_TIME_MS
        }
        if (hasMain("Ignition GDI ex cam control")) return DAZA_TARGET_DI_ON_TIME_MS

        val nameHint = binFileName?.uppercase().orEmpty()
        val isDnwaByName = "DNWA" in nameHint || "404H" in nameHint || "404L" in nameHint
        val isDazaByName = "DAZA" in nameHint || "404E" in nameHint || "404A" in nameHint || "404G" in nameHint || "404J" in nameHint
        return when {
            isDnwaByName -> DNWA_TARGET_DI_ON_TIME_MS
            isDazaByName -> DAZA_TARGET_DI_ON_TIME_MS
            directInjectorFlowCcMin != null && directInjectorFlowCcMin >= 1200.0 -> DNWA_TARGET_DI_ON_TIME_MS
            gdiKrkateMsPerPct != null && gdiKrkateMsPerPct in 0.005..0.029 -> DNWA_TARGET_DI_ON_TIME_MS
            else -> DAZA_TARGET_DI_ON_TIME_MS
        }
    }

    private fun validateFuel(name: String, fuel: Med17FuelSpec) {
        require(fuel.densityGramsPerCm3.isFinite() && fuel.densityGramsPerCm3 > 0.0) {
            "$name fuel density must be a finite positive number"
        }
        require(fuel.stoichAfr.isFinite() && fuel.stoichAfr > 0.0) {
            "$name stoichiometric AFR must be a finite positive number"
        }
    }
}

package domain.session

import data.parser.xdf.TableDefinition
import domain.math.map.Map3d
import domain.model.med17.switches.Med17FuelBank
import domain.model.pfi.Med17FuelSpec
import domain.model.pfi.Med17InjectorCalculator
import domain.model.pfi.Med17InjectorInput
import domain.model.pfi.Med17InjectorResult
import domain.port.CalibrationMapSlot
import domain.port.CalibrationMapSlot.KRKTE_PFI
import domain.port.CalibrationMapSlot.TVUB_PFI
import ecu.api.EcuWorkflowDescriptor.CalibrationStepId.INJECTORS
import ecu.api.MapWriteTargetPolicy
import ecu.api.MapWriteTargetPolicy.CalibrationMapFamily
import java.util.Locale

fun resolveInjectorWriteBatch(
    catalog: MapWriteTargetPolicy.SwitchCatalog,
    nativeMap: Pair<TableDefinition, Map3d>?,
    selectedSwitch: Int,
    allSwitches: Boolean,
    result: Med17InjectorResult,
): List<Pair<TableDefinition, Map3d>> {
    val writes = mutableListOf<Pair<TableDefinition, Map3d>>()
    val seen = HashSet<TableDefinition>()
    fun addScalar(def: TableDefinition?, value: Double) {
        // Once per table; two tables on the same bytes both stay, for [injectorSharedBytesRefusal].
        if (def != null && seen.add(def)) {
            writes += def to Map3d(emptyArray(), emptyArray(), arrayOf(arrayOf(value)))
        }
    }
    if (catalog.hasSwitchSlots) {
        if (allSwitches) {
            catalog.gasolineSlots.forEach { addScalar(it.definition, result.krkteE0MsPerPct) }
            catalog.ethanolSlots.forEach { addScalar(it.definition, result.krkteE100MsPerPct) }
        } else {
            val gas = catalog.gasolineSlots.firstOrNull { it.mapSwitchIndex == selectedSwitch }
            val eth = catalog.ethanolSlots.firstOrNull { it.mapSwitchIndex == selectedSwitch }
            addScalar(gas?.definition, result.krkteE0MsPerPct)
            addScalar(eth?.definition, result.krkteE100MsPerPct)
        }
    } else {
        addScalar(nativeMap?.first ?: catalog.nativeTables.firstOrNull()?.first, result.krkteE0MsPerPct)
    }
    return writes
}

/** Why [writes] cannot go in as one batch: two of its constants sit on the same bytes. Null when none do. */
fun injectorSharedBytesRefusal(writes: List<Pair<TableDefinition, Map3d>>): String? {
    fun bytes(def: TableDefinition) = def.zAxis.address until def.zAxis.address + def.zAxis.sizeBits / 8
    for ((i, write) in writes.withIndex()) {
        val mine = bytes(write.first)
        val other = writes.drop(i + 1).firstOrNull { bytes(it.first).let { b -> b.first <= mine.last && mine.first <= b.last } }
            ?: continue
        return "'${write.first.tableName}' and '${other.first.tableName}' share bytes"
    }
    return null
}

fun formatInjectorInput(value: Double): String {
    if (!value.isFinite()) return ""
    val s = String.format(Locale.ROOT, "%.4f", value).trimEnd('0')
    return if (s.endsWith('.')) "${s}0" else s
}


internal fun injectorProbe(view: String, slot: CalibrationMapSlot, family: CalibrationMapFamily) =
    StepProbe(
        FlowStop(INJECTORS, view),
        maps = { inputs ->
            val targets = inputs.session.ecuModule.writeTargetPolicy.discoverTargets(family, inputs.tables)
            listOfNotNull(inputs.map(slot)?.first) + (targets.nativeTables + targets.allSwitchPairs).map { it.first }
        },
        prepare = prepare@{ inputs ->
            val catalog = inputs.session.ecuModule.writeTargetPolicy.discoverTargets(family, inputs.tables)
            val native = inputs.map(slot) ?: catalog.nativeTables.firstOrNull()
            if (native == null && !catalog.hasSwitchSlots) return@prepare null
            val primary = inputs.session.settings.loadPrimaryFuelingSettings()
            val dual = inputs.session.settings.loadDualInjectionSettings()
            val hardware = inputs.session.settings.hardware.value
            if (hardware.displacementUnset || hardware.cylindersUnset) return@prepare null
            val port = slot == KRKTE_PFI
            val rate = if (port) dual.portInjectorFlowRateCcMin.takeIf { it > 0.0 } ?: 145.0
                else dual.directInjectorFlowRateCcMin.takeIf { it > 0.0 } ?: 1077.0
            val bar = if (port) Med17InjectorCalculator.DEFAULT_PFI_REFERENCE_PRESSURE_BAR
                else Med17InjectorCalculator.DEFAULT_GDI_REFERENCE_PRESSURE_BAR
            val nativeOnly = !catalog.hasSwitchSlots && native != null
            val activeE0Factor = if (nativeOnly) 1.0 else hardware.dnwaFuelTrimFactors.activeFactor(Med17FuelBank.GASOLINE, inputs.tables)
            val activeE100Factor = if (nativeOnly) 1.0 else hardware.dnwaFuelTrimFactors.activeFactor(Med17FuelBank.ETHANOL, inputs.tables)
            fun shown(value: Double): Double = formatInjectorInput(value).toDouble()
            StepProposal(listOf(primary, rate, catalog, native, activeE0Factor, activeE100Factor)) {
                val base = Med17InjectorCalculator.calculate(Med17InjectorInput(
                    airDensityGramsPerDm3 = shown(primary.airDensity),
                    engineDisplacementLiters = shown(primary.displacement),
                    cylinderCount = primary.numCylinders,
                    ratedFlowCcPerMin = shown(rate),
                    ratedPressureBar = bar,
                    ecuReferencePressureBar = bar,
                    e0Fuel = if (nativeOnly) {
                        Med17FuelSpec(shown(primary.gasolineGramsPerCubicCentimeter), shown(primary.stoichiometricAfr))
                    } else Med17FuelSpec(shown(primary.e0Density), shown(primary.e0Afr)),
                    e100Fuel = Med17FuelSpec(shown(primary.e100Density), shown(primary.e100Afr)),
                ))
                val result = base.copy(
                    krkteE0MsPerPct = base.krkteE0MsPerPct * activeE0Factor,
                    krkteE100MsPerPct = base.krkteE100MsPerPct * activeE100Factor,
                )
                val switch = (catalog.gasolineSlots + catalog.ethanolSlots).minOfOrNull { it.mapSwitchIndex } ?: 0
                val writes = resolveInjectorWriteBatch(catalog, native, switch, allSwitches = true, result)
                writes.takeIf { injectorSharedBytesRefusal(it) == null }
            }
        },
    )

private fun StepInputs.portTvub(): FlowTable? = map(TVUB_PFI) ?: tables.firstOrNull { (d, m) ->
    (d.tableName.contains("TVUB", ignoreCase = true) || d.tableDescription.contains("TVUBAT", ignoreCase = true)) &&
        m.zAxis.isNotEmpty()
}

internal fun injectorDeadTimeProbe() = StepProbe(
    stop = FlowStop(INJECTORS, "Dead Time"),
    maps = { listOfNotNull(it.portTvub()?.first) },
    prepare = prepare@{ inputs ->
        val (definition, original) = inputs.portTvub() ?: return@prepare null
        val deadTime = inputs.session.settings.loadDualInjectionSettings().portInjectorDeadTimeMs
        if (deadTime <= 0.0) return@prepare null
        StepProposal(listOf(deadTime)) {
            val proposal = Med17InjectorCalculator.computePortTvub(
                formatInjectorInput(deadTime).toDouble(), emptyMap(), original,
            )
            listOf(definition to proposal)
        }
    },
)

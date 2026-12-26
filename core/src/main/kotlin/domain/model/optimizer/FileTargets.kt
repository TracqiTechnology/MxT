package domain.model.optimizer

import data.model.EcuPlatform
import data.parser.xdf.TableDefinition
import domain.math.map.Map3d
import domain.model.simulator.plant.EcuCalibrationSnapshot
import ecu.registry.EcuModules

/**
 * [wotEntries] with each row's target read by [targetAt], and the one figure that stands for them where an
 * analysis needs a single target: their mean, or [typed] where no row has one. Without [targetAt] the rows and
 * [typed] come back as they are.
 *
 * A row without a logged intake temperature or gear is looked up with the ones usual in these rows.
 */
fun withFileTargets(
    wotEntries: List<OptimizerCalculator.WotLogEntry>,
    typed: Double,
    targetAt: ((OptimizerCalculator.WotLogEntry) -> OptimizerCalculator.FileTarget)?
): Pair<List<OptimizerCalculator.WotLogEntry>, Double> {
    if (targetAt == null) return wotEntries to typed
    val temps = wotEntries.mapNotNull { it.loggedIntakeTemp }.sorted()
    val temp = if (temps.isEmpty()) FileTargetLookup.DEFAULT_INTAKE_C else temps[temps.size / 2]
    val gear = wotEntries.mapNotNull { it.gear }.groupingBy { it }.eachCount().maxByOrNull { it.value }?.key
        ?.coerceIn(2, 5) ?: FileTargetLookup.DEFAULT_GEAR
    val entries = wotEntries.map { entry ->
        val asked = entry.copy(loggedIntakeTemp = entry.loggedIntakeTemp ?: temp, gear = entry.gear?.takeIf { it in 1..7 } ?: gear)
        entry.copy(fileTarget = targetAt(asked))
    }
    val targets = entries.mapNotNull { it.fileTarget?.pct }
    return entries to (if (targets.isEmpty()) typed else targets.average())
}

object FileTargetLookup {
    const val DEFAULT_INTAKE_C = 25.0
    const val DEFAULT_GEAR = 3

    /**
     * The load (%) the open file's torque structure allows a row: what Simulate takes as the stock ceiling (LDRXN on
     * ME7 and MED9, the lowest of MED17's limits), else LDRXN. Null where the file names none. With it, the map that
     * holds the row below its torque limit, where one does.
     */
    fun of(
        platform: EcuPlatform,
        tables: List<Pair<TableDefinition, Map3d>>,
        snapshot: (List<Pair<TableDefinition, Map3d>>) -> EcuCalibrationSnapshot
    ): (OptimizerCalculator.WotLogEntry) -> OptimizerCalculator.FileTarget {
        // LDRXN shown in pressure units is the same curve under another scale, never a load target.
        val read = snapshot(tables.filterNot { (definition, _) -> isPressureView(definition) })
        val module = EcuModules.forPlatform(platform)
        return { entry ->
            val temp = entry.loggedIntakeTemp ?: DEFAULT_INTAKE_C
            val gear = entry.gear ?: DEFAULT_GEAR
            OptimizerCalculator.FileTarget(
                pct = module.simulator.baseLoadCeilingPct(read, entry.rpm, temp, gear) ?: read.ldrxnAt(entry.rpm),
                lowerLimit = module.optimizer.limitBelowTorque(read, entry.rpm, temp, gear),
            )
        }
    }

    private fun isPressureView(definition: TableDefinition): Boolean {
        val name = definition.tableName
        if (!name.contains("LDRXN", ignoreCase = true) && !name.contains("LDXRN", ignoreCase = true)) return false
        val description = definition.tableDescription
        val unit = definition.zAxis.unit
        return description.contains("psi", ignoreCase = true) || description.contains("(bar)", ignoreCase = true) ||
            unit.contains("psi", ignoreCase = true) || unit.equals("bar", ignoreCase = true)
    }
}

package domain.model.displacement

import data.project.CarHardware
import domain.math.map.Map3d
import domain.model.me7settings.span
import domain.model.wdkugdn.WdkTable
import domain.model.wdkugdn.WdkugdnInputs
import domain.port.BinWriteGateway
import domain.port.CalibrationState
import domain.port.CarSettingsRepository
import kotlin.math.abs

object DisplacementCalculation {
    const val KUMSRL = "KUMSRL"
    const val KISRM = "KISRM"
    val names = listOf(KUMSRL, KISRM)

    fun resolve(tables: List<WdkTable>): Map<String, WdkTable> = buildMap {
        val kumsrl = WdkugdnInputs.kumsrl(tables) as? WdkugdnInputs.Kumsrl.Found
        tables.singleOrNull { it.first == kumsrl?.definition && scalar(it) }?.let { put(KUMSRL, it) }
        tables.singleOrNull { named(it, KISRM) && scalar(it) }?.let { put(KISRM, it) }
    }

    private fun named(table: WdkTable, name: String) = WdkugdnInputs.isNamed(table.first.tableName.trim(), name)

    private fun scalar(table: WdkTable) = table.first.zAxis.address > 0 &&
        table.second.zAxis.singleOrNull()?.singleOrNull()?.isFinite() == true

    private fun WdkTable.value(): Double = second.zAxis[0][0]

    private fun WdkugdnInputs.Kumsrl.Found.near(displacement: Double, writer: BinWriteGateway): Boolean {
        val axis = definition.zAxis
        val count = runCatching { abs(writer.decodeRaw(axis, 1) - writer.decodeRaw(axis, 0)) }.getOrNull()
        val countLitres = count?.takeIf { it.isFinite() && it > 0.0 }?.let { it * litres / value } ?: 0.021
        return abs(displacement - litres) <= 1.5 * countLitres
    }

    private fun key(tables: Map<String, WdkTable>): String? {
        val kumsrl = tables[KUMSRL]?.value() ?: return null
        return listOfNotNull(kumsrl, tables[KISRM]?.value()).joinToString("|")
    }

    private fun CarHardware.remember(key: String, displacement: Double): CarHardware =
        copy(fileDisplacementByIntakeConstants = fileDisplacementByIntakeConstants + (key to displacement))

    /** Preserve the file's known displacement before changing the shared engine setting. */
    fun pinBaseline(
        tables: List<WdkTable>,
        hardware: CarHardware,
        previous: Double,
        writer: BinWriteGateway,
    ): CarHardware {
        val resolved = resolve(tables)
        val key = key(resolved) ?: return hardware
        val constant = resolved.getValue(KUMSRL)
        val kumsrl = WdkugdnInputs.Kumsrl.Found(constant.first, constant.value())
        if (key in hardware.fileDisplacementByIntakeConstants || !kumsrl.near(previous, writer)) return hardware
        return hardware.remember(key, previous)
    }

    fun rememberBeforeChange(cal: CalibrationState, settings: CarSettingsRepository, next: Double, writer: BinWriteGateway) {
        val previous = settings.loadPrimaryFuelingSettings().displacement
        if (!next.isFinite() || next <= 0.0 || next == previous || !previous.isFinite() || previous <= 0.0 ||
            cal.isReading || cal.isRereadPending || cal.mapSource == null) return
        val hardware = settings.hardware.value
        if (pinBaseline(cal.tables, hardware, previous, writer) != hardware) {
            settings.updateHardware { pinBaseline(cal.tables, it, previous, writer) }
        }
    }

    fun writtenBaseline(hardware: CarHardware, tables: List<WdkTable>, displacement: Double): CarHardware =
        key(resolve(tables))?.let { hardware.remember(it, displacement) } ?: hardware

    data class Constant(val name: String, val table: WdkTable, val value: Double)

    fun propose(
        tables: Map<String, WdkTable>,
        hardware: CarHardware,
        displacement: Double,
        writer: BinWriteGateway,
        overrides: Map<String, Double> = emptyMap(),
    ): List<Constant> {
        val file = tables[KUMSRL]?.let { WdkugdnInputs.Kumsrl.Found(it.first, it.value()) }
        val old = file?.let {
            hardware.fileDisplacementByIntakeConstants[key(tables)]
                ?: if (it.near(displacement, writer)) displacement else it.litres
        }
        val ratio = old?.takeIf { displacement.isFinite() && displacement > 0.0 }?.let { displacement / it }
        // Scale the open file's values. KISRM assumes unchanged manifold volume and cylinder count (FR l.54370-54388).
        return tables.map { (name, table) -> Constant(name, table, overrides[name] ?: table.value() * (ratio ?: 1.0)) }
    }

    /** Validate the storage and return the changed constants in write order. */
    fun changedBatch(cal: CalibrationState, constants: List<Constant>, writer: BinWriteGateway): List<WdkTable> {
        val bin = cal.mapSource ?: return emptyList()
        return constants.mapNotNull { (name, table, value) ->
            if (value == table.value()) return@mapNotNull null
            val (definition, original) = table
            val range = writer.encodableRange(definition.zAxis)
            require(value.isFinite() && (range == null || value in range)) {
                "Refusing to write '$name': value is outside its storage range"
            }
            val next = Map3d(original).apply { zAxis[0][0] = value }
            if (writer.changedCellCount(bin, definition, next).getOrThrow() == 0) return@mapNotNull null
            val span = checkNotNull(definition.zAxis.span(z = true))
            val overlap = (cal.allTableDefinitions + cal.definitionsInBin).firstOrNull { other ->
                val alias = other.tableName.equals(definition.tableName, ignoreCase = true) &&
                    other.zAxis.address == definition.zAxis.address
                !alias && listOfNotNull(
                    other.zAxis.span(z = true), other.xAxis?.span(z = false), other.yAxis?.span(z = false),
                ).any { it.first <= span.last && span.first <= it.last }
            }
            if (overlap != null) throw IllegalArgumentException("Refusing to write '$name': overlaps ${overlap.tableName}")
            definition to next
        }
    }
}

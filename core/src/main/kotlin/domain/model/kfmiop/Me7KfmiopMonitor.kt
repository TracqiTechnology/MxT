package domain.model.kfmiop

import data.parser.xdf.SharedAxisQuery
import data.parser.xdf.TableDefinition
import domain.math.RescaleAxis
import domain.math.map.Map3d
import domain.model.me7.MonitorMap
import domain.model.me7.MonitorTable
import domain.model.me7.TorqueMonitor
import domain.port.BinWriteGateway
import ecu.api.KfmiopAxisOrientation

/** KFMI_UM follows the torque model's load scale (%UFMIST, me7-raw.txt:243776-243843). */
object Me7KfmiopMonitor {
    fun proposal(
        before: Map3d,
        after: Map3d,
        definition: TableDefinition,
        rpmOnX: Boolean,
        tables: List<Pair<TableDefinition, Map3d>>,
        writer: BinWriteGateway,
    ): MonitorTable? {
        val original = TorqueMonitor.table(tables, MonitorMap.KFMI_UM.name) ?: return null
        val (monitorDef, fileMap) = original
        val monitorRpmOnX = TorqueMonitor.Speeds(fileMap).rpms === fileMap.xAxis
        val onLoad = KfmiopAxisOrientation.normalize(fileMap, monitorRpmOnX)
        val iopLoadAxis = if (rpmOnX) definition.yAxis else definition.xAxis
        val monitorLoadAxis = if (monitorRpmOnX) monitorDef.yAxis else monitorDef.xAxis
        val loadMoved = !after.xAxis.contentEquals(before.xAxis)
        val load = if (loadMoved && monitorLoadAxis != null && SharedAxisQuery.sameStorage(iopLoadAxis, monitorLoadAxis)) after.xAxis else {
            val top = after.xAxis.lastOrNull()
            if (loadMoved && top != null && top > onLoad.xAxis.first() && onLoad.xAxis.last() > onLoad.xAxis.first()) {
                RescaleAxis.rescaleAxis(onLoad.xAxis, top)
            } else onLoad.xAxis
        }
        val iopRpmAxis = if (rpmOnX) definition.xAxis else definition.yAxis
        val monitorRpmAxis = if (monitorRpmOnX) monitorDef.xAxis else monitorDef.yAxis
        val rpm = if (monitorRpmAxis != null && SharedAxisQuery.sameStorage(iopRpmAxis, monitorRpmAxis)) after.yAxis else onLoad.yAxis
        val reaxis = KfmiopAxisOrientation.denormalize(Map3d(load, rpm, onLoad.zAxis), monitorRpmOnX)
        val storedAxes = if (reaxis == fileMap) fileMap else {
            val stored = Kfmiop.asStored(reaxis, monitorDef, writer::storedValue)
            Map3d(stored.xAxis, stored.yAxis, fileMap.zAxis)
        }
        val checked = TorqueMonitor.check(after, listOf(monitorDef to storedAxes)) { writer.encodableRange(it.zAxis)?.endInclusive }.single()
        val proposed = Map3d(storedAxes.xAxis, storedAxes.yAxis, Array(fileMap.zAxis.size) { row ->
            Array(fileMap.zAxis[row].size) { column ->
                val current = fileMap.zAxis[row][column]
                val candidate = checked.proposed.zAxis[row][column]
                if (candidate == current) current else writer.storedValue(monitorDef.zAxis, candidate)
            }
        })
        val cells = fileMap.zAxis.indices.sumOf { row -> fileMap.zAxis[row].indices.count { proposed.zAxis[row][it] != fileMap.zAxis[row][it] } }
        return checked.copy(current = fileMap, proposed = proposed, changedCells = cells).takeIf { proposed != fileMap }
    }
}

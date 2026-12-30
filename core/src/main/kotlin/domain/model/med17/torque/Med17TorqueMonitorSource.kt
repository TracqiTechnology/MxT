package domain.model.med17.torque

import data.parser.xdf.SharedAxisQuery
import data.parser.xdf.TableDefinition
import domain.math.map.Map3d
import domain.model.med17.torque.Med17TorqueMaps.isGrid
import domain.model.platform.CalibrationPlatform
import domain.model.sharedaxis.AxisFamilies
import domain.port.CalibrationState

class Med17TorqueMonitorSource private constructor(
    val optimum: Pair<TableDefinition, Map3d>?,
    val families: AxisFamilies,
    val extraSource: Pair<TableDefinition, Map3d>? = null,
) {
    companion object {
        fun find(calibration: CalibrationState): Med17TorqueMonitorSource {
            val families = calibration.axisFamilies
            val primary = Med17TorqueMaps.findGrid(calibration.tables, Med17TorquePlanner.OPTIMUM_TORQUE)
            if (primary != null) return Med17TorqueMonitorSource(primary, families)
            val alternate = families.libraryAnchor(
                matches = { it.isGrid() && Med17TorqueMaps.hasSymbol(it, Med17TorquePlanner.OPTIMUM_TORQUE) },
                reference = { it.isGrid() && Med17TorqueMaps.hasSymbol(it, "AccPed_trqEng1_MAP") },
            ) ?: return Med17TorqueMonitorSource(null, families)
            val load = alternate.first.yAxis ?: return Med17TorqueMonitorSource(null, families)
            // On stock the writer only allows outside maps as followers of an axis the active definition reads.
            val stock = calibration.platformAnswer?.platform?.effectiveMed17Binary == CalibrationPlatform.STOCK ||
                calibration.platformPair.binary == CalibrationPlatform.STOCK
            if (stock && calibration.tables.none {
                    SharedAxisQuery.sameStorage(it.first.xAxis, load) || SharedAxisQuery.sameStorage(it.first.yAxis, load)
                }
            ) return Med17TorqueMonitorSource(null, families)
            return Med17TorqueMonitorSource(alternate, families.withLibraryAnchor(alternate), alternate)
        }
    }
}

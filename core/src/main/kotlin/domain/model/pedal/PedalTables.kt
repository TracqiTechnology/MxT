package domain.model.pedal

import data.parser.xdf.TableDefinition
import data.project.MapAssignment
import domain.math.map.Map3d
import domain.model.calibration.MapSlotResolver
import domain.model.me7.TorqueMonitor
import domain.model.med17.torque.Med17TorqueMaps
import domain.port.CalibrationMapSlot

typealias Table = Pair<TableDefinition, Map3d>

/** Which Pedal tab a definition gives: by what it holds, never by the car. */
sealed interface PedalTables {
    /** The driver pedal maps, in the order the definition has them. */
    val driver: List<Table>

    /** Every table the tab reads from the revision the car arrived with. */
    val referenced: List<Table>

    /** ME7: one pedal map in percent, KFPED, with what stands beside it. */
    data class Me7(
        val kfped: Table,
        /** KFPEDR and KFPEDL, where held. */
        val below: List<Pair<String, Table>>,
        val monitor: Table?,
        val filter: Table?,
        val offset: Table?,
    ) : PedalTables {
        override val driver get() = listOf(kfped)
        override val referenced get() = driver + below.map { it.second } + listOfNotNull(monitor)
    }

    /** MED17: every driver pedal map, in Nm. */
    data class Med17(override val driver: List<Table>, val monitor: Med17PedalMonitor.Maps) : PedalTables {
        override val referenced get() = driver + monitor.pedals
    }

    companion object {
        fun find(tables: List<Table>): PedalTables? {
            val maps = Med17TorqueMaps.driverPedals(tables)
            if (maps.isNotEmpty()) return Med17(maps, Med17PedalMonitor.maps(tables))
            fun named(vararg names: String) = names.firstNotNullOfOrNull { TorqueMonitor.table(tables, it) }
            val kfped = named("KFPED", "KFPED_0_A", "KFPED_0") ?: return null
            return Me7(
                kfped = kfped,
                below = listOfNotNull(
                    named("KFPEDR", "KFPEDR_0_A", "KFPEDR_0")?.let { "KFPEDR" to it },
                    named("KFPEDL", "KFPEDL_0_A", "KFPEDL_0")?.let { "KFPEDL" to it },
                ),
                monitor = named("KFMPED_UM"),
                filter = named("KFMIZUFIL"),
                offset = named("KFMIZUOF"),
            )
        }

        /** The torque map the tuner picked for [slot], else the one of that name. */
        fun torqueMap(
            tables: List<Table>,
            selected: Map<String, MapAssignment>,
            slot: CalibrationMapSlot,
            name: String,
        ): Map3d? = (MapSlotResolver.resolve(selected[slot.storageKey], tables) ?: TorqueMonitor.table(tables, name))?.second
    }
}

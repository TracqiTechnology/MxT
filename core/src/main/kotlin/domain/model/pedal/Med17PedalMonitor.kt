package domain.model.pedal

import data.parser.xdf.TableDefinition
import domain.math.map.Map3d
import domain.math.storedAtOrAbove
import domain.model.med17.torque.Med17TorqueMaps
import kotlin.math.abs

/**
 * MED17's torque monitor beside raised driver pedal maps. Level 2 reads `MoF_trqEngAPP_0/1/2_MAP`, picked by the car's
 * variant coding at run time, which no definition holds, so every variant held is raised (FR:1534189-1534198,
 * FR:1540636-1540651). Level 1 reads `MoX_trqEngAPP_MAP` (FR:1572377). Both maxima are asked to equal the extended
 * monitor's highest full-pedal value (FR:1534237, FR:1572345). All these maps are in Nm by pedal and engine speed, as
 * the driver maps are.
 */
object Med17PedalMonitor {
    const val EXTENDED_PEDAL = "MoX_trqEngAPP_MAP"
    val MAXIMA = listOf("MoF_trqEngAPPMax_C", "MoX_trqEngAPPMax_C")
    private const val MOVED = 1e-6

    class Maps(
        /** Level 1 first, then every level 2 variant the definition holds. */
        val pedals: List<Pair<TableDefinition, Map3d>>,
        val maxima: List<Pair<TableDefinition, Map3d>>,
        val missingMaxima: List<String>,
        private val tables: List<Pair<TableDefinition, Map3d>>,
    ) {
        /**
         * The factor level 1 (`MoX`) or level 2 (`MoF`) multiplies its pedal map by in sport mode (FR:1534198-1534204,
         * FR:1571686-1571690): the mode the definition's switch names, else both held.
         */
        fun sportFactors(level: String): List<Map3d> {
            val mode = Med17TorqueMaps.find(tables, "${level}_numSprtIndx_C")?.second?.zAxis?.firstOrNull()?.firstOrNull()?.toInt()
            val held = (0..1).map { Med17TorqueMaps.findGrid(tables, "${level}_facSprtMode${it}_MAP")?.second }
            return listOfNotNull(mode?.let { held.getOrNull(it) }).ifEmpty { held.filterNotNull() }
        }
    }

    fun maps(tables: List<Pair<TableDefinition, Map3d>>): Maps {
        val extended = Med17TorqueMaps.findGrid(tables, EXTENDED_PEDAL)
        val pedals = listOfNotNull(extended) + Med17TorqueMaps.monitorPedals(tables)
        val maxima = MAXIMA.mapNotNull { Med17TorqueMaps.find(tables, it) }
        return Maps(
            pedals = pedals.distinctBy { it.first.zAxis.address },
            maxima = maxima,
            missingMaxima = if (pedals.isEmpty()) emptyList() else MAXIMA.filter { Med17TorqueMaps.find(tables, it) == null },
            tables = tables,
        )
    }

    data class Proposal(
        /** The monitor maps and maxima that have to be raised. Nothing in them is lowered. */
        val writes: List<Pair<TableDefinition, Map3d>>,
        /** Cells, over all of [writes], the file falls short at. */
        val points: Int,
        /** Some of them are asked for by what this session changed. */
        val fromThisSession: Boolean,
        /** Points where a sport-mode factor holds the monitor below what the pedal maps now ask for. */
        val sportCapped: Int,
        /** Maxima the definition does not hold, where the raise passes what they would have to be. */
        val maximaBehind: List<String>,
    )

    /**
     * [now] are the driver maps as they will be written, [file] as the file has them and [reference] as the car arrived
     * with them; null where that cannot be read, and the raise is then measured from [file] and nothing is counted
     * against it. [ticked] says whether the writes go, which is what the sport factors are compared with.
     */
    fun propose(
        maps: Maps,
        now: List<Map3d>,
        file: List<Map3d>,
        reference: List<Map3d>?,
        ticked: Boolean,
        stored: (TableDefinition, Double) -> Double,
    ): Proposal {
        val asked = now.map(::PedalGrid)
        val opened = file.map(::PedalGrid)
        val arrived = reference?.map(::PedalGrid) ?: opened
        fun most(grids: List<PedalGrid>, position: Double, speed: Double) =
            grids.maxOfOrNull { it.at(position, speed) } ?: 0.0

        val writes = mutableListOf<Pair<TableDefinition, Map3d>>()
        var points = 0
        var session = false
        var sportCapped = 0
        val behind = mutableListOf<String>()
        var passedTop: Double? = null

        for ((definition, map) in maps.pedals) {
            val grid = PedalGrid(map)
            val step = storageStep(definition, stored)
            val extended = Med17TorqueMaps.hasSymbol(definition, EXTENDED_PEDAL)
            var short = 0
            val written = grid.replaced { r, p ->
                val speed = grid.rpm[r]
                val position = grid.pedal[p]
                val cell = grid.value(r, p)
                val needed = most(asked, position, speed)
                if (needed <= most(arrived, position, speed) + MOVED || needed - cell <= step) return@replaced cell
                short++
                if (needed > most(opened, position, speed) + MOVED) session = true
                storedAtOrAbove(definition.zAxis, needed) { stored(definition, it) }
            }
            if (short > 0) {
                points += short
                writes += definition to written
            }
            val kept = if (ticked) written else map
            val factors = maps.sportFactors(if (extended) "MoX" else "MoF")
            if (factors.isNotEmpty() && reference != null) {
                val held = PedalGrid(kept)
                sportCapped += held.rpm.indices.sumOf { r ->
                    held.pedal.indices.count { p ->
                        val speed = held.rpm[r]
                        val position = held.pedal[p]
                        val needed = most(asked, position, speed)
                        needed > most(arrived, position, speed) + MOVED &&
                            factors.minOf { it.bySpeed(speed, position) } * held.value(r, p) < needed - step
                    }
                }
            }
            if (extended) {
                val after = fullPedalTop(written)
                if (after > fullPedalTop(map) + MOVED) passedTop = after
            }
        }

        passedTop?.let { top ->
            for ((definition, map) in maps.maxima) {
                val held = map.zAxis.firstOrNull()?.firstOrNull() ?: continue
                if (top <= held + MOVED) continue
                val value = storedAtOrAbove(definition.zAxis, top) { stored(definition, it) }
                if (value <= held) continue
                points++
                writes += definition to Map3d(map.xAxis, map.yAxis, arrayOf(arrayOf(value)))
            }
            behind += maps.missingMaxima
        }
        return Proposal(writes, points, session, sportCapped, behind)
    }

    private fun fullPedalTop(map: Map3d): Double {
        val grid = PedalGrid(map)
        return grid.rpm.indices.maxOfOrNull { grid.value(it, grid.pedal.lastIndex) } ?: 0.0
    }

    /** One stored count of the map's cells near zero; a value closer than this to the file is not a change. */
    private fun storageStep(definition: TableDefinition, stored: (TableDefinition, Double) -> Double): Double {
        if (definition.zAxis.isFloat) return 1e-6
        var probe = 1e-4
        val zero = stored(definition, 0.0)
        while (probe < 1e4 && abs(stored(definition, probe) - zero) < 1e-12) probe *= 2
        return abs(stored(definition, probe) - zero).coerceAtLeast(1e-6)
    }
}

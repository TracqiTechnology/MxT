package domain.model.pedal

import domain.math.map.Map3d
import kotlin.math.max
import kotlin.math.min

/**
 * What ME7 holds beside the driver pedal map. Every count covers only the points where the pedal map moved from
 * [reference], the map the car arrived with: a stock file has points of its own that a plain comparison would name.
 */
object Me7PedalRules {
    private const val MOVED = 1e-6

    /**
     * KFPEDR and KFPEDL have to stay below KFPED at the same pedal and engine speed, so that the torque monitor depends
     * on KFPED alone (me7-raw.txt l.107098-107099). The points of [reverse] where KFPED was lowered to it or under it.
     */
    fun notBelow(kfped: PedalGrid, reference: PedalGrid, reverse: PedalGrid): Int =
        reverse.rpm.indices.sumOf { r ->
            reverse.pedal.indices.count { p ->
                val now = kfped.at(reverse.pedal[p], reverse.rpm[r])
                now < reference.at(reverse.pedal[p], reverse.rpm[r]) - MOVED && reverse.value(r, p) >= now - 1e-9
            }
        }

    /**
     * KFMIZUFIL with its offset KFMIZUOF limits the requested torque (%MDZUL, me7-raw.txt l.109187-109205). The points
     * of KFPED where the raised request is above what they permit.
     */
    fun filterCaps(kfped: PedalGrid, reference: PedalGrid, filter: Map3d, offset: Map3d?): Int =
        kfped.rpm.indices.sumOf { r ->
            kfped.pedal.indices.count { p ->
                val speed = kfped.rpm[r]
                val position = kfped.pedal[p]
                val request = kfped.value(r, p)
                if (request <= reference.at(position, speed) + MOVED) return@count false
                val filtered = filter.bySpeed(speed, position)
                request > filtered + (offset?.bySpeed(speed, filtered) ?: 0.0) + MOVED
            }
        }

    /** [written] is KFMPED_UM raised with the pedal map; [points] is how many cells the file falls short at. */
    data class MonitorRaise(val written: Map3d, val points: Int)

    /**
     * KFMPED_UM, what the monitor permits by pedal sensor voltage and engine speed (me7-raw.txt l.243615), raised by
     * as much as the pedal map was raised at that point over [reference], from [monitorReference]. Never lowered, and
     * held at [ceiling], the top of its storage. [roundUp] takes a value to the storage step at or above it.
     */
    fun raise(
        monitor: Map3d,
        monitorReference: Map3d,
        kfped: PedalGrid,
        reference: PedalGrid,
        scaling: PedalSensorScaling,
        ceiling: Double,
        step: Double,
        roundUp: (Double) -> Double,
    ): MonitorRaise {
        val grid = PedalGrid(monitor)
        val old = PedalGrid(monitorReference)
        var points = 0
        val written = grid.replaced { r, p ->
            val position = scaling.pedalAt(grid.pedal[p])
            val file = grid.value(r, p)
            val raised = max(0.0, kfped.at(position, grid.rpm[r]) - reference.at(position, grid.rpm[r]))
            if (raised <= MOVED) return@replaced file
            val needed = min(old.value(r, p) + raised, ceiling)
            if (needed - file <= step + 1e-9) return@replaced file
            points++
            max(file, roundUp(needed))
        }
        return MonitorRaise(written, points)
    }
}

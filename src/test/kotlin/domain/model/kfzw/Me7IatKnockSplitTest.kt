package domain.model.kfzw

import data.parser.xdf.AxisDefinition
import data.parser.xdf.TableDefinition
import domain.math.map.Map3d
import domain.model.simulator.plant.EngineLogSample
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** KFZW on load 40, 80 and 120 % and 2000 and 4000 rpm; KFZWWLNM on 20, 40 and 60 °C. */
class Me7IatKnockSplitTest {

    private val kfzw = Map3d(arrayOf(40.0, 80.0, 120.0), arrayOf(2000.0, 4000.0), Array(2) { Array(3) { 15.0 } })
    private val warmUp = Map3d(arrayOf(20.0, 40.0, 60.0), arrayOf(2000.0, 4000.0), Array(2) { Array(3) { 0.0 } })

    private fun row(rpm: Double, load: Double, iat: Double, retard: Double, logged: Boolean = true) = EngineLogSample(
        timeSec = 0.0, rpm = rpm, throttlePct = 100.0, actualLoadPct = load, maxKnockRetardDeg = retard,
        iatC = iat, iatLogged = logged,
    )

    private fun table(name: String, map: Map3d): Pair<TableDefinition, Map3d> = TableDefinition(
        tableName = name, tableDescription = "", xAxis = null, yAxis = null,
        zAxis = AxisDefinition("z", 0, 0, 0, 8, 0, 0, "", "X", "X", emptyList()),
    ) to map

    /** FZWWLRLN on load and engine speed, one weight for each load. */
    private fun weight(vararg byLoad: Double) = Map3d(
        arrayOf(40.0, 60.0, 90.0), arrayOf(1000.0, 6000.0), Array(2) { Array(3) { c -> byLoad[c] } },
    )

    private val full = listOf(table("FZWWLRLN", weight(1.0, 1.0, 1.0)), table("KFZWWLNM", warmUp))

    private fun split(rows: List<EngineLogSample>, tables: List<Pair<TableDefinition, Map3d>> = full) =
        Me7IatKnockSplit.split(rows, kfzw, tables)

    private fun parts(vararg rows: EngineLogSample) =
        split(rows.toList()).splitSamples.map { it.baseKnockRetardDeg to it.iatExcessKnockRetardDeg }

    @Test
    fun `a description that only mentions the other map does not make a table that map`() {
        val weighting = table("FZWWLRLN", weight(1.0, 1.0, 1.0)).let { (definition, map) ->
            definition.copy(
                tableDescription = "Weighting of the warm-up ignition offset KFZWWLNM by engine speed and load",
            ) to map
        }
        val offset = table("KFZWWLNM", warmUp).let { (definition, map) ->
            definition.copy(tableDescription = "Delta timing during warmup, weighted by FZWWLRLN") to map
        }

        for (tables in listOf(listOf(weighting, offset), listOf(offset, weighting))) {
            assertEquals("KFZWWLNM", Me7IatKnockSplit.offsetMap(tables)?.first?.tableName)
            assertEquals("FZWWLRLN", Me7IatKnockSplit.weightMap(tables)?.first?.tableName)
        }
        assertEquals(null, Me7IatKnockSplit.offsetMap(listOf(weighting)))
        assertEquals(null, Me7IatKnockSplit.weightMap(listOf(offset)))
    }

    @Test
    fun `knock above the level of its cell at 20 to 30 degrees goes to intake temperature`() {
        // The level of the 4000 rpm, 120 % cell is the greater of 3.0 and 1.5.
        assertEquals(
            listOf(3.0 to 0.0, 1.5 to 0.0, 3.0 to 1.5, 2.0 to 0.0),
            parts(
                row(4000.0, 120.0, iat = 20.0, retard = 3.0),
                row(4050.0, 118.0, iat = 30.0, retard = 1.5),
                row(3950.0, 125.0, iat = 45.0, retard = 4.5),
                row(4000.0, 120.0, iat = 40.0, retard = 2.0),
            ),
        )
    }

    @Test
    fun `cold rows and rows without intake temperature keep all their knock in KFZW and give no level`() {
        // Neither the 10 degree row nor the unlogged one sets a level, so the warm row's cell has none.
        val result = split(
            listOf(
                row(4000.0, 120.0, iat = 10.0, retard = 6.0),
                row(4000.0, 120.0, iat = 25.0, retard = 5.0, logged = false),
                row(4000.0, 120.0, iat = 50.0, retard = 3.0),
            ),
        )
        assertEquals(listOf(6.0, 5.0, 3.0), result.splitSamples.map { it.baseKnockRetardDeg })
        assertEquals(setOf(Me7IatKnockCell(4000.0, 120.0)), result.cellsKept)
        assertEquals(emptyMap(), result.levelByCell)
    }

    @Test
    fun `the level is read in the row's own cell, not across its rpm`() {
        assertEquals(
            listOf(3.0 to 0.0, 4.5 to 0.0),
            parts(row(4000.0, 80.0, iat = 25.0, retard = 3.0), row(4000.0, 120.0, iat = 45.0, retard = 4.5)),
        )
    }

    @Test
    fun `intake temperature takes the excess in its nearest cell and none where KFZW kept the knock`() {
        val result = split(
            listOf(
                row(4000.0, 120.0, iat = 25.0, retard = 3.0),
                row(4000.0, 120.0, iat = 45.0, retard = 5.0),
                row(2000.0, 80.0, iat = 50.0, retard = 3.0),
            ),
        )
        val pulls = Me7IatKnockSplit.projectExcessOntoKfzwwlnm(result, warmUp)
        // 2.0 above the level is two whole steps of the map: KFZW keeps the 0.5 that is left with its level.
        assertEquals(listOf(listOf(0.0, 0.0, 0.0), listOf(0.0, 1.5, 0.0)), pulls.map { it.toList() })

        // A map that counts in 0.75 degrees.
        val written = Me7IatKnockSplit.applyToKfzwwlnm(warmUp, pulls) { kotlin.math.ceil(it / 0.75) * 0.75 }
        assertEquals(listOf(0.0, -1.5, 0.0), written.zAxis[1].toList())
    }

    @Test
    fun `a row just above 30 degrees takes no timing out of the reference air`() {
        // 33 degrees is nearest the 30 degree breakpoint, where KFZW has already taken its level: it goes to 45.
        val result = split(
            listOf(row(4000.0, 120.0, iat = 25.0, retard = 1.5), row(4000.0, 120.0, iat = 33.0, retard = 4.5)),
        )
        val rpm = arrayOf(2000.0, 4000.0)
        val air = arrayOf(30.0, 45.0)
        fun pulls(map: Map3d) = Me7IatKnockSplit.projectExcessOntoKfzwwlnm(result, map).map { it.toList() }

        val airOnX = Map3d(air, rpm, Array(2) { Array(2) { 0.0 } })
        assertEquals(listOf(listOf(0.0, 0.0), listOf(0.0, 3.0)), pulls(airOnX))
        val rpmOnX = Map3d(rpm, arrayOf(20.0, 30.0, 45.0), Array(3) { Array(2) { 0.0 } })
        assertEquals(listOf(listOf(0.0, 0.0), listOf(0.0, 0.0), listOf(0.0, 3.0)), pulls(rpmOnX))
        val noneAbove = Map3d(arrayOf(20.0, 30.0), rpm, Array(2) { Array(2) { 0.0 } })
        assertEquals(listOf(listOf(0.0, 0.0), listOf(0.0, 0.0)), pulls(noneAbove))
    }

    @Test
    fun `only a row FZWWLRLN weighs fully takes anything to KFZWWLNM`() {
        val tables = listOf(table("FZWWLRLN", weight(0.0, 0.75, 1.0)), table("KFZWWLNM", warmUp))
        val rows = listOf(2000.0 to 40.0, 2000.0 to 75.0, 4000.0 to 90.0, 4000.0 to 120.0).flatMap { (rpm, load) ->
            listOf(row(rpm, load, iat = 25.0, retard = 0.0), row(rpm, load, iat = 45.0, retard = 3.0))
        }
        // At 75 % the weight is half way from 0.75 to 1; past the last column it stays 1. The 0 degree rows set the levels.
        assertEquals(
            listOf(0.0, 0.0, 3.0, 3.0),
            split(rows, tables).splitSamples.filterIndexed { i, _ -> i % 2 == 1 }.map { it.iatExcessKnockRetardDeg },
        )
        // A weight stored with load down the rows reads the same.
        val turned = Map3d(arrayOf(1000.0, 6000.0), arrayOf(40.0, 60.0, 90.0), arrayOf(arrayOf(0.0, 0.0), arrayOf(0.75, 0.75), arrayOf(1.0, 1.0)))
        assertEquals(
            split(rows, tables).splitSamples.map { it.iatExcessKnockRetardDeg },
            split(rows, listOf(table("FZWWLRLN", turned), table("KFZWWLNM", warmUp))).splitSamples.map { it.iatExcessKnockRetardDeg },
        )
        // A definition without the weight leaves every row's knock in KFZW.
        assertEquals(List(8) { 0.0 }, split(rows, listOf(table("KFZWWLNM", warmUp))).splitSamples.map { it.iatExcessKnockRetardDeg })
    }

    @Test
    fun `the pull carries up the engine speeds the logs did not reach, at each temperature they did`() {
        val air = arrayOf(20.0, 40.0, 60.0)
        val rpm = arrayOf(1000.0, 2000.0, 3000.0, 4000.0, 5000.0, 6000.0)
        val map = Map3d(air, rpm, Array(6) { Array(3) { 0.0 } })
        val result = split(
            listOf(
                row(2000.0, 120.0, iat = 25.0, retard = 0.0),
                row(2000.0, 120.0, iat = 40.0, retard = 2.25),
                row(4000.0, 120.0, iat = 25.0, retard = 0.0),
                row(4000.0, 120.0, iat = 40.0, retard = 0.0),
                // No KFZW level at 5000 rpm, so this row moves nothing, and yet it reached the cell.
                row(5000.0, 80.0, iat = 60.0, retard = 3.0),
                row(3000.0, 120.0, iat = 25.0, retard = 0.0),
                row(3000.0, 120.0, iat = 60.0, retard = 1.5),
            ),
        )
        val pulls = Me7IatKnockSplit.projectExcessOntoKfzwwlnm(result, map)
        // 40 degrees: 2.25 from 2000 to 3000 rpm, then the 0 logged at 4000 and above.
        assertEquals(listOf(0.0, 2.25, 2.25, 0.0, 0.0, 0.0), pulls.map { it[1] })
        // 60 degrees: 1.5 from 3000 to 4000 rpm, then the row at 5000 that had no excess.
        assertEquals(listOf(0.0, 0.0, 1.5, 1.5, 0.0, 0.0), pulls.map { it[2] })
        // 20 degrees is the reference's: nothing.
        assertEquals(List(6) { 0.0 }, pulls.map { it[0] })
    }

    @Test
    fun `the two pages together take out what was logged, to within one step`() {
        val tables = listOf(table("FZWWLRLN", weight(1.0, 1.0, 1.0)), table("KFZWWLNM", warmUp))
        val load = arrayOf(40.0, 60.0, 100.0)
        val pageKfzw = Map3d(load, arrayOf(2000.0, 4000.0), Array(2) { Array(3) { 15.0 } })
        // Loads, air and retards that fall between the map's steps, a level under the threshold and one above it.
        val rows = listOf(
            row(2000.0, 40.0, iat = 25.0, retard = 0.7),
            row(2000.0, 40.0, iat = 40.0, retard = 2.1),
            row(2000.0, 60.0, iat = 25.0, retard = 1.4),
            row(2000.0, 60.0, iat = 60.0, retard = 2.8),
            row(4000.0, 100.0, iat = 25.0, retard = 2.25),
            row(4000.0, 100.0, iat = 40.0, retard = 5.9),
            row(4000.0, 60.0, iat = 40.0, retard = 3.0),
        )
        val split = Me7IatKnockSplit.split(rows, pageKfzw, tables)
        val overlay = KfzwKnockOverlay.analyzeSamples(split.baseSamples, pageKfzw)
        val atStep = { value: Double -> kotlin.math.ceil(value / 0.75 - 1e-9) * 0.75 }
        val newKfzw = KfzwKnockOverlay.applySafeKnockRetard(pageKfzw, overlay, atStep)
        val newWarm = Me7IatKnockSplit.applyToKfzwwlnm(warmUp, Me7IatKnockSplit.projectExcessOntoKfzwwlnm(split, warmUp), atStep)
        for (r in rows) {
            val rpm = if (r.rpm == 2000.0) 0 else 1
            val column = load.indexOfFirst { it == r.actualLoadPct }
            val air = when (r.iatC) { 40.0 -> 1; 60.0 -> 2; else -> null }
            val kfzwPull = pageKfzw.zAxis[rpm][column] - newKfzw.zAxis[rpm][column]
            val warmPull = air?.let { warmUp.zAxis[rpm][it] - newWarm.zAxis[rpm][it] } ?: 0.0
            val total = kfzwPull + warmPull
            assertTrue(total >= r.maxKnockRetardDeg - 0.75 - 1e-9, "$r: $total taken for ${r.maxKnockRetardDeg}")
            // Nor twice: a warm row is never pulled further than its own knock and one step. A reference row is, where
            // knock the warm-up offset cannot take stays in its KFZW cell.
            if (air != null) {
                assertTrue(total <= r.maxKnockRetardDeg + 0.75 + 1e-9, "$r: $total taken for ${r.maxKnockRetardDeg}")
            }
        }
        // The 4000 rpm rows at 60 and 100 % share KFZWWLNM's cell, and only the 100 % one knocks more when warm.
        val alone = pageKfzw.zAxis[1][2] - newKfzw.zAxis[1][2] + warmUp.zAxis[1][1] - newWarm.zAxis[1][1]
        assertEquals(5.9, alone, 0.75)
    }

    /** 1.5° at 25 °C at 40, 60 and 100 % load, and [warm] at 45 °C: one KFZWWLNM cell under three KFZW cells. */
    private fun pullsByLoad(vararg warm: Double): List<Double> {
        val load = arrayOf(40.0, 60.0, 100.0)
        val pageKfzw = Map3d(load, arrayOf(2000.0, 4000.0), Array(2) { Array(3) { 15.0 } })
        val rows = load.indices.flatMap {
            listOf(row(4000.0, load[it], iat = 25.0, retard = 1.5), row(4000.0, load[it], iat = 45.0, retard = warm[it]))
        }
        val split = Me7IatKnockSplit.split(rows, pageKfzw, full)
        val atStep = { value: Double -> kotlin.math.ceil(value / 0.75 - 1e-9) * 0.75 }
        val newKfzw = KfzwKnockOverlay.applySafeKnockRetard(
            pageKfzw, KfzwKnockOverlay.analyzeSamples(split.baseSamples, pageKfzw), atStep
        )
        val newWarm = Me7IatKnockSplit.applyToKfzwwlnm(warmUp, Me7IatKnockSplit.projectExcessOntoKfzwwlnm(split, warmUp), atStep)
        val warmPull = warmUp.zAxis[1][1] - newWarm.zAxis[1][1]
        return load.indices.map { pageKfzw.zAxis[1][it] - newKfzw.zAxis[1][it] + warmPull } + warmPull
    }

    @Test
    fun `a warm-up cell under loads that knock differently gives no load more than its own knock and a step`() {
        // 40 % knocks no more when warm, so KFZWWLNM takes one step at most and KFZW the rest, each load exactly.
        assertEquals(listOf(2.25, 3.0, 4.5, 0.75), pullsByLoad(1.5, 3.0, 4.5))
        // Where every load knocks 3° more when warm, all of that is intake temperature's.
        assertEquals(listOf(4.5, 4.5, 4.5, 3.0), pullsByLoad(4.5, 4.5, 4.5))
    }
}

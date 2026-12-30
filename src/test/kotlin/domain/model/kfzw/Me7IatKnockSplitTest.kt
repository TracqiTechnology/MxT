package domain.model.kfzw

import domain.math.map.Map3d
import domain.model.simulator.plant.EngineLogSample
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals

/** KFZW on load 40, 80 and 120 % and 2000 and 4000 rpm; KFZWWLNM on 20, 40 and 60 °C. */
class Me7IatKnockSplitTest {

    private val kfzw = Map3d(arrayOf(40.0, 80.0, 120.0), arrayOf(2000.0, 4000.0), Array(2) { Array(3) { 15.0 } })
    private val warmUp = Map3d(arrayOf(20.0, 40.0, 60.0), arrayOf(2000.0, 4000.0), Array(2) { Array(3) { 0.0 } })

    private fun row(rpm: Double, load: Double, iat: Double, retard: Double, logged: Boolean = true) = EngineLogSample(
        timeSec = 0.0, rpm = rpm, throttlePct = 100.0, actualLoadPct = load, maxKnockRetardDeg = retard,
        iatC = iat, iatLogged = logged,
    )

    private fun parts(vararg rows: EngineLogSample) =
        Me7IatKnockSplit.split(rows.toList(), kfzw).splitSamples.map { it.baseKnockRetardDeg to it.iatExcessKnockRetardDeg }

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
        val result = Me7IatKnockSplit.split(
            listOf(
                row(4000.0, 120.0, iat = 10.0, retard = 6.0),
                row(4000.0, 120.0, iat = 25.0, retard = 5.0, logged = false),
                row(4000.0, 120.0, iat = 50.0, retard = 3.0),
            ),
            kfzw,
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
        val result = Me7IatKnockSplit.split(
            listOf(
                row(4000.0, 120.0, iat = 25.0, retard = 3.0),
                row(4000.0, 120.0, iat = 45.0, retard = 5.0),
                row(2000.0, 80.0, iat = 50.0, retard = 3.0),
            ),
            kfzw,
        )
        val pulls = Me7IatKnockSplit.projectExcessOntoKfzwwlnm(result, warmUp)
        assertEquals(listOf(listOf(0.0, 0.0, 0.0), listOf(0.0, 2.0, 0.0)), pulls.map { it.toList() })

        // A map that counts in 0.75 degrees holds -1.5, not -2.25, for a pull of 2.0.
        val written = Me7IatKnockSplit.applyToKfzwwlnm(warmUp, pulls) { kotlin.math.ceil(it / 0.75) * 0.75 }
        assertEquals(listOf(0.0, -1.5, 0.0), written.zAxis[1].toList())
    }

    @Test
    fun `a row just above 30 degrees takes no timing out of the reference air`() {
        // 33 degrees is nearest the 30 degree breakpoint, where KFZW has already taken its level: it goes to 45.
        val result = Me7IatKnockSplit.split(
            listOf(row(4000.0, 120.0, iat = 25.0, retard = 1.5), row(4000.0, 120.0, iat = 33.0, retard = 4.5)),
            kfzw,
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

}

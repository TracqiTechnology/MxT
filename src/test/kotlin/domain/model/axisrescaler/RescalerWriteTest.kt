package domain.model.axisrescaler

import data.parser.xdf.AxisDefinition
import data.parser.xdf.TableDefinition
import domain.math.map.Map3d
import domain.model.range.RangeSyntheticBin
import domain.model.sharedaxis.AxisFamilies
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * A synthetic car: KFMIOP on a load and an rpm axis, KFMIRL on a torque and the same rpm axis, KFLDIMX on the load
 * axis and an axis of its own, FUEL on both of KFMIOP's axes. Every map is 2 rows of 8 16-bit cells.
 */
class RescalerWriteTest {

    private val bin = RangeSyntheticBin()
    private val oneToEight = listOf(10, 20, 30, 40, 50, 60, 70, 80)
    private val load = bin.axis("x", 0x100, oneToEight)
    private val torque = bin.axis("x", 0x200, oneToEight)
    private val rpm = bin.axis("y", 0x300, listOf(1000, 2000))
    private val ownRpm = bin.axis("y", 0x400, listOf(3000, 4000))
    private val cells = listOf(0, 10, 20, 30, 40, 60, 80, 100)

    private fun map(name: String, address: Int, x: AxisDefinition, y: AxisDefinition) =
        bin.map(name, address, x, y, listOf(cells, cells))

    private val kfmiop = map("KFMIOP", 0x1000, load, rpm)
    private val kfmirl = map("KFMIRL", 0x1100, torque, rpm)
    private val kfldimx = map("KFLDIMX", 0x1200, load, ownRpm)
    private val fuel = map("FUEL", 0x1300, load, rpm)

    private fun values(definition: TableDefinition) = bin.tables().single { it.first == definition }.second

    private val torqueMaps
        get() = TorqueMaps(kfmiop = kfmiop to values(kfmiop), kfmirl = kfmirl to values(kfmirl))

    /** 10..40, 60, 80, 90, 100: the old 80 is the sixth breakpoint. */
    private val stretched = arrayOf(10.0, 20.0, 30.0, 40.0, 60.0, 80.0, 90.0, 100.0)

    private fun decide(
        definition: TableDefinition,
        x: Array<Double>? = null,
        y: Array<Double>? = null,
        torque: TorqueMaps = torqueMaps,
    ): RescalerWrite {
        val current = values(definition)
        val rescaled = Map3d(x ?: current.xAxis, y ?: current.yAxis, current.zAxis)
        return rescalerWrite(
            definition, current, rescaled, bin.calibration().copy(axisFamilies = AxisFamilies.NONE), torque,
            along = { null }, checkBatch = bin.gateway()::checkBatch,
        )
    }

    @Test
    fun `the file's own axes leave nothing to write`() {
        assertEquals(RescalerWrite.Nothing, decide(kfldimx))
        assertEquals(RescalerWrite.OpenTorqueTiming, decide(kfmiop), "a torque map is never written here")
    }

    @Test
    fun `an axis no other map has takes the map alone`() {
        val write = assertIs<RescalerWrite.Ready>(decide(kfldimx, y = arrayOf(3000.0, 5000.0)))

        assertEquals(listOf("KFLDIMX"), write.names)
        assertEquals(1, write.mapCount)
        assertEquals("axes and map", write.what)
        assertEquals("KFLDIMX", write.title)
        assertEquals(emptyList(), write.notes)
    }

    @Test
    fun `a shared axis takes every map on it and no other byte`() {
        val write = assertIs<RescalerWrite.Ready>(decide(kfldimx, x = stretched))

        assertEquals(listOf("KFLDIMX", "KFMIOP", "FUEL"), write.names)
        assertEquals(3, write.mapCount)
        assertEquals("axes and 3 maps", write.what)

        val before = bin.file.readBytes()
        bin.gateway().writeBatchToFile(bin.file, write.batch)
        val after = bin.file.readBytes()

        assertEquals(listOf(10, 20, 30, 40, 60, 80, 90, 100), bin.counts(0x100, 8))
        // No load axis is named to the planner, so the followers hold their last value past the old top.
        assertEquals(listOf(0, 10, 20, 30, 60, 100, 100, 100), bin.counts(0x1000, 8))
        assertEquals(listOf(0, 10, 20, 30, 60, 100, 100, 100), bin.counts(0x1300, 8))
        assertEquals(cells, bin.counts(0x1200, 8))
        val written = listOf(0x100 until 0x110, 0x1000 until 0x1020, 0x1300 until 0x1320)
        assertEquals(emptyList(), before.indices.filter { at -> before[at] != after[at] && written.none { at in it } })
        assertContentEquals(before.copyOfRange(0x1100, 0x1120), after.copyOfRange(0x1100, 0x1120))
    }

    @Test
    fun `an axis shared with one torque map and not its inverse is written with a warning`() {
        val write = assertIs<RescalerWrite.Ready>(decide(kfldimx, x = stretched))

        assertEquals(listOf("KFMIOP moves, KFMIRL stays as it is"), write.notes)
    }

    @Test
    fun `the warning names the inverse when only its axis moves`() {
        val boost = map("BOOST", 0x1400, torque, ownRpm)

        val write = assertIs<RescalerWrite.Ready>(decide(boost, x = stretched))

        assertEquals(listOf("KFMIRL moves, KFMIOP stays as it is"), write.notes)
    }

    @Test
    fun `moving only the map's other axis gives no warning`() {
        val write = assertIs<RescalerWrite.Ready>(decide(kfldimx, y = arrayOf(3000.0, 5000.0)))

        assertEquals(emptyList(), write.notes)
    }

    @Test
    fun `an axis both torque maps have gives no warning`() {
        val write = assertIs<RescalerWrite.Ready>(decide(fuel, y = arrayOf(1000.0, 2500.0)))

        assertEquals(listOf("FUEL", "KFMIOP", "KFMIRL"), write.names)
        assertEquals(emptyList(), write.notes)
    }

    @Test
    fun `a breakpoint typed closer than the file can tell apart leaves nothing to write`() {
        // One count is 1.0: 20.01 is stored as the 20 the file already has.
        val typed = arrayOf(10.0, 20.01, 30.0, 40.0, 50.0, 60.0, 70.0, 80.0)

        assertEquals(RescalerWrite.Nothing, decide(kfldimx, x = typed))
    }

    @Test
    fun `an axis the file stores as before takes none of the maps on it`() {
        // X moves by less than a count, Y moves: only the map itself has that Y axis.
        val typed = arrayOf(10.0, 20.01, 30.0, 40.0, 50.0, 60.0, 70.0, 80.0)

        val write = assertIs<RescalerWrite.Ready>(decide(kfldimx, x = typed, y = arrayOf(3000.0, 5000.0)))

        assertEquals(listOf("KFLDIMX"), write.names)
        assertEquals(1, write.mapCount)
        assertEquals("axes and map", write.what)
        assertEquals(emptyList(), write.notes)
        val before = bin.file.readBytes()
        bin.gateway().writeBatchToFile(bin.file, write.batch)
        val after = bin.file.readBytes()
        assertEquals(oneToEight, bin.counts(0x100, 8))
        assertEquals(listOf(3000, 5000), bin.counts(0x400, 2))
        val written = listOf(0x400 until 0x404, 0x1200 until 0x1220)
        assertEquals(emptyList(), before.indices.filter { at -> before[at] != after[at] && written.none { at in it } })
    }

    @Test
    fun `another size can be copied but not written`() {
        val current = values(kfldimx)
        val wider = Map3d(
            arrayOf(10.0, 80.0), current.yAxis, Array(2) { arrayOf(0.0, 100.0) },
        )

        val write = rescalerWrite(
            kfldimx, current, wider, bin.calibration(), torqueMaps, along = { null },
            checkBatch = bin.gateway()::checkBatch,
        )

        assertEquals(RescalerWrite.Refused("KFLDIMX is 2 × 8 in the file"), write)
    }

    @Test
    fun `a breakpoint the file cannot store is refused with the writer's reason`() {
        val past = stretched.copyOf().also { it[7] = 70_000.0 }

        val write = assertIs<RescalerWrite.Refused>(decide(kfldimx, x = past))

        assertTrue("70000" in write.reason, write.reason)
    }

    @Test
    fun `an axis that is not in the file is refused`() {
        val unstored = kfldimx.copy(xAxis = kfldimx.xAxis!!.copy(address = 0))
        val current = values(kfldimx)

        val write = rescalerWrite(
            unstored, current, Map3d(stretched, current.yAxis, current.zAxis), bin.calibration(), TorqueMaps(),
            along = { null }, checkBatch = bin.gateway()::checkBatch,
        )

        assertEquals(RescalerWrite.Refused("The X axis of KFLDIMX is not stored in the file"), write)
    }

    @Test
    fun `KFMIOP and KFMIRL open Torque and Timing, under any title of their cells`() {
        assertEquals(RescalerWrite.OpenTorqueTiming, decide(kfmiop, x = stretched))
        assertEquals(RescalerWrite.OpenTorqueTiming, decide(kfmirl, x = stretched))
        assertTrue(torqueMaps.writes(kfmiop.copy(tableName = "Optimal engine torque")))
    }

    @Test
    fun `an optimum ignition map opens Torque and Timing only on the torque maps' axes`() {
        val onTorqueAxes = map("KFZWOP", 0x1500, load, rpm)
        val ownAxes = map("KFZWOP", 0x1600, bin.axis("x", 0x500, oneToEight), ownRpm)
        fun maps(optimum: TableDefinition) = torqueMaps.copy(optimumIgnition = listOf(optimum to values(optimum)))

        assertEquals(RescalerWrite.OpenTorqueTiming, decide(onTorqueAxes, x = stretched, torque = maps(onTorqueAxes)))
        assertIs<RescalerWrite.Ready>(decide(ownAxes, x = stretched, torque = maps(ownAxes)))
        assertNull(maps(ownAxes).apartWarning(emptyList()))
    }
}

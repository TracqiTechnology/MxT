package domain.model.kfzw

import data.contract.LogHeaderConfig
import data.parser.xdf.TableDefinition
import di.fakeTableDef
import domain.math.map.Map3d
import data.model.EcuPlatform
import domain.model.simulator.plant.EngineLogSample
import domain.model.simulator.plant.PlantLogLoader
import java.io.File
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** %ZWGRU: the base ignition angle is KFZW · (1 − fnwue) + KFZW2 · fnwue. Knock belongs to the map that made the angle. */
class CamTimingTest {

    private fun map(fill: Double) = Map3d(arrayOf(50.0, 100.0, 150.0), arrayOf(2000.0, 4000.0, 6000.0), Array(3) { Array(3) { fill } })
    private fun knock(rpm: Double, degrees: Double, cam: Double) =
        EngineLogSample(timeSec = 0.0, rpm = rpm, throttlePct = 100.0, actualLoadPct = 150.0, maxKnockRetardDeg = degrees, camFactor = cam)

    private fun pulled(cam: Double, switched: Boolean) =
        KfzwKnockOverlay.analyzeSamples(listOf(knock(4000.0, 3.0, cam)), map(20.0), camSwitched = switched).cells[1][2].suggestedRetardDeg

    @Test
    fun `knock goes to the map the cam factor says was read`() {
        assertEquals(listOf(3.0, 0.0), listOf(pulled(0.0, false), pulled(0.0, true)), "cam at rest")
        assertEquals(listOf(0.0, 3.0), listOf(pulled(255 / 256.0, false), pulled(255 / 256.0, true)), "cam switched, one byte's largest value")
        assertEquals(listOf(3.0, 3.0), listOf(pulled(0.5, false), pulled(0.5, true)), "while it switches both are read")
        assertEquals(listOf(3.0, 0.0), listOf(pulled(0.05, false), pulled(0.05, true)), "a twentieth of KFZW2")
    }

    @Test
    fun `a log without the cam factor counts for both maps and says so`() {
        val log = listOf(knock(4000.0, 3.0, Double.NaN), knock(6000.0, 1.5, 0.0))
        val rest = KfzwKnockOverlay.analyzeSamples(log, map(20.0), camSwitched = false)
        val switched = KfzwKnockOverlay.analyzeSamples(log, map(20.0), camSwitched = true)
        assertEquals(listOf(3.0, 1.5), listOf(rest.cells[1][2].suggestedRetardDeg, rest.cells[2][2].suggestedRetardDeg))
        assertEquals(listOf(3.0, 0.0), listOf(switched.cells[1][2].suggestedRetardDeg, switched.cells[2][2].suggestedRetardDeg))
        assertEquals(listOf(2 to 1, 1 to 1), listOf(rest, switched).map { it.totalSamples to it.samplesWithoutCam })
        assertEquals(0, KfzwKnockOverlay.analyzeSamples(log, map(20.0)).samplesWithoutCam, "a map that is alone needs no cam factor")
    }

    /** Stock KFZW2 goes down to −18° at 440 rpm and −15.75° at 720 rpm, below the −13.5° an automatic pull stops at. */
    @Test
    fun `a pull never raises a cell that is already below the floor`() {
        val late = Map3d(arrayOf(50.0, 100.0, 150.0, 190.0), arrayOf(720.0, 2000.0), arrayOf(arrayOf(5.0, -12.0, -15.0, -14.25), arrayOf(20.0, 18.0, 12.0, 9.0)))
        val pulled = KfzwKnockOverlay.applySafeKnockRetard(late, KfzwKnockOverlay.analyzeSamples(listOf(knock(720.0, 3.0, 1.0), knock(720.0, 3.0, 1.0).copy(actualLoadPct = 100.0)), late, camSwitched = true))
        assertEquals(listOf(5.0, -13.5, -15.0, -14.25), pulled.zAxis[0].toList(), "down to the floor, or where it was")
        assertEquals(late.zAxis[1].toList(), pulled.zAxis[1].toList())
    }

    @Test
    fun `the ME7 log's fnwue is the cam factor`() {
        val dir = createTempDirectory("cam-log").toFile()
        try {
            val log = File(dir, "log.csv")
            log.writeText("TimeStamp,nmot,rl_w,wdkba,dwkrz_0,fnwue\ns,rpm,%,%,deg,-\n0.0,4000,150,100,-3.0,1.0\n0.1,6000,150,100,-3.0,0.25\n")
            assertEquals(listOf(1.0, 0.25), PlantLogLoader.loadFiles(listOf(log), EcuPlatform.ME7, headers = LogHeaderConfig.DEFAULT).map { it.camFactor })
            log.writeText("TimeStamp,nmot,rl_w,wdkba,dwkrz_0\ns,rpm,%,%,deg\n0.0,4000,150,100,-3.0\n")
            assertEquals(listOf(Double.NaN), PlantLogLoader.loadFiles(listOf(log), EcuPlatform.ME7, headers = LogHeaderConfig.DEFAULT).map { it.camFactor })
        } finally {
            dir.deleteRecursively()
        }
    }

    private fun table(name: String, z: Int, x: Int = 0x100, columns: Int = 3): Pair<TableDefinition, Map3d> =
        fakeTableDef(name, "", "deg", rows = 3, cols = columns, xAddress = x, yAddress = 0x200, zAddress = z) to map(z.toDouble())

    @Test
    fun `the second map stands on the first one's breakpoints`() {
        val kfzw = table("KFZW", 1)
        fun second(of: Pair<TableDefinition, Map3d>, vararg others: Pair<TableDefinition, Map3d>) =
            CamTiming.switched(of, listOf(of) + others)?.first?.let { it.tableName to it.zAxis.address }
        assertEquals("KFZW2" to 2, second(kfzw, table("KFZWOP2", 4), table("KFZWMS", 3), table("KFZW2", 2)))
        assertEquals("KFZW2 (16-bit load)" to 2, second(table("KFZW (16-bit load)", 1), table("KFZW2 8", 2, x = 0x300), table("KFZW2 (16-bit load)", 2)))
        assertEquals("KFZWOP2" to 4, second(table("KFZWOP", 5), table("KFZW2", 2), table("KFZWOP2", 4)))
        assertNull(second(kfzw, table("KFZW2", 2, x = 0x300)), "other breakpoints")
        assertNull(second(kfzw, table("KFZW2", 2, columns = 4)), "another size")
        assertNull(second(kfzw, table("KFZW2", 1)), "the same bytes under another name")
        assertNull(second(table("KFZW2", 2), kfzw), "KFZW2 has no second map")
        assertNull(CamTiming.switched(null, listOf(kfzw)))
    }
}

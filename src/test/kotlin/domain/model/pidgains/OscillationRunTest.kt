package domain.model.pidgains

import data.parser.xdf.AxisDefinition
import data.parser.xdf.TableDefinition
import domain.math.map.Map3d
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class OscillationRunTest {

    private fun def(name: String, rows: Int = 1, cols: Int = 1, eq: String = "0.05 * X", maxBits: Int = 16) = TableDefinition(
        tableName = name,
        tableDescription = name,
        xAxis = null,
        yAxis = null,
        zAxis = AxisDefinition(
            id = "z",
            type = 0,
            address = 0x1000,
            indexCount = rows * cols,
            sizeBits = maxBits,
            rowCount = rows,
            columnCount = cols,
            unit = "%/100hPa",
            equation = eq,
            varId = "X",
            axisValues = emptyList()
        )
    )

    private fun scalar(name: String, value: Double, eq: String = "10.0 * X", bits: Int = 8) =
        def(name, 1, 1, eq, bits) to Map3d(arrayOf(0.0), arrayOf(0.0), arrayOf(arrayOf(value)))

    private fun curve(name: String, values: List<Double>, eq: String = "0.05 * X") =
        def(name, 1, values.size, eq, 16) to Map3d(
            Array(values.size) { 1000.0 + it * 500.0 },
            arrayOf(0.0),
            arrayOf(values.toTypedArray())
        )

    @Test
    fun `resolves ME7 symbols including LDRSTQ1 alias and excludes LC variants and axis tables`() {
        val tables = listOf(
            scalar("LDRQ0S", 2.0, eq = "0.05 * X", bits = 16),
            curve("LDRSTQ1", listOf(0.3, 0.4, 0.5)),
            scalar("UMDYLDR", 100.0, eq = "10.0 * X", bits = 8),
            curve("LDRQ0STLC", listOf(9.0, 9.0, 9.0)),
            curve("LDRPID LDRQ0ST  x nmot(1/min)", listOf(1000.0, 2000.0, 3000.0))
        )
        val maps = SteadyGainMaps.resolve(tables, hack5120 = false)
        assertTrue(maps.isComplete)
        assertEquals("LDRQ0S", maps.steadyP?.first?.tableName)
        assertEquals("LDRSTQ1", maps.steadyI?.first?.tableName)
        assertEquals(listOf("UMDYLDR"), maps.limiters.map { it.symbol })
    }

    @Test
    fun `resolves MED17 LDRPID pair and refuses when only one limiter is present`() {
        val p = curve("LDRPID LDRQ0ST ", listOf(3.0, 3.0))
        val i = curve("LDRPID LDRQ1ST ", listOf(0.4, 0.4))
        val l = curve("LDRPID KLUMDYLDRL ", listOf(100.0, 120.0), eq = "10.0 * X")
        val r = curve("LDRPID KLUMDYLDRR ", listOf(100.0, 120.0), eq = "10.0 * X")

        val complete = SteadyGainMaps.resolve(listOf(p, i, l, r))
        assertTrue(complete.isComplete)
        assertEquals(listOf("KLUMDYLDRL", "KLUMDYLDRR"), complete.limiters.map { it.symbol })

        val missingRight = SteadyGainMaps.resolve(listOf(p, i, l))
        assertFalse(missingRight.isComplete)
        assertEquals("KLUMDYLDRR", missingRight.missingSymbol)

        val missingLeft = SteadyGainMaps.resolve(listOf(p, i, r))
        assertFalse(missingLeft.isComplete)
        assertEquals("KLUMDYLDRL", missingLeft.missingSymbol)
    }

    @Test
    fun `plans oscillation run for ME7 and MED17 and refuses when missing map or unknown sample time`() {
        val p = scalar("LDRQ0S", 2.0, eq = "0.05 * X", bits = 16)
        val i = curve("LDRQ1ST", listOf(0.3, 0.5))
        val lim = scalar("UMDYLDR", 100.0, eq = "10.0 * X", bits = 8)
        val maps = SteadyGainMaps.resolve(listOf(p, i, lim))

        val written = assertIs<OscillationRun.RunPlan.Write>(
            OscillationRun.plan(
                gainForRun = 10.0,
                maps = maps,
                encodableMax = { 2550.0 },
                validate = { null }
            )
        )
        assertEquals(3, written.batch.size)
        assertEquals(listOf("LDRQ1ST", "LDRQ0S", "UMDYLDR"), written.batch.map { it.first.tableName })
        assertEquals(listOf(0.0, 0.0), written.batch[0].second.zAxis[0].toList())
        assertEquals(listOf(10.0), written.batch[1].second.zAxis[0].toList())
        assertEquals(listOf(2550.0), written.batch[2].second.zAxis[0].toList())
        assertTrue(written.batch.all { it.second.xAxis.isEmpty() && it.second.yAxis.isEmpty() })

        assertIs<OscillationRun.RunPlan.Refused>(
            OscillationRun.plan(10.0, maps, sampleTimeSec = null, encodableMax = { 2550.0 }, validate = { null })
        )
        assertIs<OscillationRun.RunPlan.Refused>(
            OscillationRun.plan(0.0, maps, encodableMax = { 2550.0 }, validate = { null })
        )
        assertIs<OscillationRun.RunPlan.Refused>(
            OscillationRun.plan(10.0, maps, encodableMax = { null }, validate = { null })
        )
        assertIs<OscillationRun.RunPlan.Refused>(
            OscillationRun.plan(10.0, maps, encodableMax = { 2550.0 }, validate = { "Refusing to write 'LDRQ0S': unencodable" })
        )
        assertIs<OscillationRun.RunPlan.Refused>(
            OscillationRun.plan(
                10.02, maps, encodableMax = { 2550.0 },
                storedGain = { _, v -> kotlin.math.round(v / 0.05) * 0.05 },
                validate = { null }
            )
        )
    }

    @Test
    fun `restore puts limiters and steady gains back to result or base`() {
        val base = SteadyGainMaps.resolve(
            listOf(
                curve("LDRPID LDRQ0ST ", listOf(2.0, 2.5)),
                curve("LDRPID LDRQ1ST ", listOf(0.3, 0.4)),
                curve("LDRPID KLUMDYLDRL ", listOf(100.0, 120.0), eq = "10.0 * X"),
                curve("LDRPID KLUMDYLDRR ", listOf(110.0, 130.0), eq = "10.0 * X")
            )
        )
        val run = SteadyGainMaps.resolve(
            listOf(
                curve("LDRPID LDRQ0ST ", listOf(10.0, 10.0)),
                curve("LDRPID LDRQ1ST ", listOf(0.0, 0.0)),
                curve("LDRPID KLUMDYLDRL ", listOf(2550.0, 2550.0), eq = "10.0 * X"),
                curve("LDRPID KLUMDYLDRR ", listOf(2550.0, 2550.0), eq = "10.0 * X")
            )
        )
        assertTrue(run.looksLikeOscillationRun { 2550.0 })
        assertEquals(10.0, assertNotNull(run.criticalGain()), 1e-9)

        val toResult = OscillationRun.restore(run, base, SteadyGains.Result(steadyP = 4.0, steadyI = 0.5))
        assertEquals(listOf(4.0, 4.0), toResult[0].second.zAxis[0].toList())
        assertEquals(listOf(0.5, 0.5), toResult[1].second.zAxis[0].toList())
        assertEquals(listOf(100.0, 120.0), toResult[2].second.zAxis[0].toList())
        assertEquals(listOf(110.0, 130.0), toResult[3].second.zAxis[0].toList())

        val toBase = OscillationRun.restore(run, base, result = null)
        assertEquals(listOf(2.0, 2.5), toBase[0].second.zAxis[0].toList())
        assertEquals(listOf(0.3, 0.4), toBase[1].second.zAxis[0].toList())
        assertEquals(listOf(100.0, 120.0), toBase[2].second.zAxis[0].toList())
        assertEquals(listOf(110.0, 130.0), toBase[3].second.zAxis[0].toList())
    }

    @Test
    fun `looksLikeOscillationRun requires all limiters at max`() {
        val run = SteadyGainMaps.resolve(
            listOf(
                curve("LDRPID LDRQ0ST ", listOf(10.0, 10.0)),
                curve("LDRPID LDRQ1ST ", listOf(0.0, 0.0)),
                curve("LDRPID KLUMDYLDRL ", listOf(2550.0, 2550.0), eq = "10.0 * X"),
                curve("LDRPID KLUMDYLDRR ", listOf(2550.0, 120.0), eq = "10.0 * X")
            )
        )
        assertFalse(run.looksLikeOscillationRun { 2550.0 })
        assertNull(
            SteadyGainMaps.resolve(
                listOf(
                    curve("LDRPID LDRQ0ST ", listOf(8.0, 10.0)),
                    curve("LDRPID LDRQ1ST ", listOf(0.0, 0.0)),
                    curve("LDRPID KLUMDYLDRL ", listOf(2550.0, 2550.0), eq = "10.0 * X"),
                    curve("LDRPID KLUMDYLDRR ", listOf(2550.0, 2550.0), eq = "10.0 * X")
                )
            ).criticalGain()
        )
    }

    @Test
    fun `matchesSymbol handles ME7 5120 UMDYLDR dual definitions`() {
        val stock = scalar("UMDYLDR", 100.0, eq = "10.0 * X", bits = 8).let { (d, m) ->
            d.copy(tableDescription = "Changeover deviation threshold") to m
        }
        val hack = scalar("UMDYLDR", 200.0, eq = "20.0 * X", bits = 8).let { (d, m) ->
            d.copy(tableDescription = "Changeover deviation threshold\nDivide by 2") to m
        }
        assertEquals("10.0 * X", SteadyGainMaps.resolve(listOf(stock, hack), hack5120 = false).limiters.single().table.first.zAxis?.equation)
        assertEquals("20.0 * X", SteadyGainMaps.resolve(listOf(stock, hack), hack5120 = true).limiters.single().table.first.zAxis?.equation)
    }
}

package domain.model.med17.rows

import data.contract.Med17LogFileContract.Header as H
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class Med17RowWeightsTest {

    private fun weights(row: Med17LogRow, curve: BlendCurve? = null, kind: BlendKind = BlendKind.FUEL) =
        Med17RowWeights.fuelWeights(kind, row, curve)

    private fun assertSplit(expected: Pair<Double, Double>, source: FuelWeights.Source, actual: FuelWeights) {
        assertEquals(expected.first, actual.gasoline, 1e-9, "gasoline")
        assertEquals(expected.second, actual.ethanol, 1e-9, "ethanol")
        assertEquals(source, actual.source)
    }

    // 0 % ethanol content is 0 % blend and 50 % is 100 %, so 25 % reads half and half.
    private val curve = BlendCurve(listOf(0.0, 50.0), listOf(0.0, 100.0))

    @Test
    fun `the logged blend splits the row between the two tables`() {
        assertSplit(0.75 to 0.25, FuelWeights.Source.LOGGED_BLEND, weights(Med17LogRow(fuelBlendPct = 25.0)))
        assertSplit(1.0 to 0.0, FuelWeights.Source.LOGGED_BLEND, weights(Med17LogRow(fuelBlendPct = 0.0)))
        assertSplit(0.0 to 1.0, FuelWeights.Source.LOGGED_BLEND, weights(Med17LogRow(fuelBlendPct = 100.0)))
    }

    @Test
    fun `each kind of map goes by its own blend`() {
        val row = Med17LogRow(fuelBlendPct = 10.0, ignitionBlendPct = 20.0, loadBlendPct = 30.0)

        assertEquals(0.1, weights(row, kind = BlendKind.FUEL).ethanol, 1e-9)
        assertEquals(0.2, weights(row, kind = BlendKind.IGNITION).ethanol, 1e-9)
        assertEquals(0.3, weights(row, kind = BlendKind.LOAD).ethanol, 1e-9)
    }

    @Test
    fun `the logged blend beats the file's curve`() {
        val row = Med17LogRow(fuelBlendPct = 10.0, ethanolPct = 25.0)

        assertSplit(0.9 to 0.1, FuelWeights.Source.LOGGED_BLEND, weights(row, curve))
    }

    @Test
    fun `without a usable logged blend the file's curve reads the ethanol content`() {
        for (blend in listOf(Double.NaN, -5.0, 140.0)) {
            val row = Med17LogRow(fuelBlendPct = blend, ethanolPct = 25.0)

            assertSplit(0.5 to 0.5, FuelWeights.Source.FILE_CURVE, weights(row, curve))
        }
    }

    @Test
    fun `the curve is held flat beyond its ends`() {
        val narrow = BlendCurve(listOf(10.0, 50.0), listOf(20.0, 80.0))

        assertEquals(0.2, weights(Med17LogRow(ethanolPct = 0.0), narrow).ethanol, 1e-9)
        assertEquals(0.8, weights(Med17LogRow(ethanolPct = 90.0), narrow).ethanol, 1e-9)
    }

    @Test
    fun `without a usable blend the pure fuels each count for their own table`() {
        val unusable = BlendCurve(listOf(0.0, 100.0), listOf(-10.0, 110.0))
        for (kind in BlendKind.entries) {
            for (curve in listOf(null, unusable)) {
                val gasoline = weights(Med17LogRow(ethanolPct = 0.0), curve, kind)
                val ethanol = weights(Med17LogRow(ethanolPct = 100.0), curve, kind)
                assertEquals(listOf(1.0, 0.0), listOf(gasoline.gasoline, gasoline.ethanol), kind.name)
                assertEquals(listOf(0.0, 1.0), listOf(ethanol.gasoline, ethanol.ethanol), kind.name)
            }
        }
    }

    @Test
    fun `where nothing tells the fuel both tables count in full`() {
        val unknown = listOf(
            Med17LogRow() to curve,
            Med17LogRow(ethanolPct = 25.0) to null,
            Med17LogRow(ethanolPct = 130.0) to curve,
            Med17LogRow(fuelBlendPct = 140.0) to null
        )
        for ((row, own) in unknown) {
            assertSplit(1.0 to 1.0, FuelWeights.Source.UNKNOWN, weights(row, own))
        }
    }

    @Test
    fun `breakpoints that cannot be read as a curve give none`() {
        assertNull(BlendCurve.of(listOf(0.0, 50.0, 20.0), listOf(0.0, 50.0, 100.0)))
        assertNull(BlendCurve.of(listOf(0.0), listOf(0.0)))
        assertNull(BlendCurve.of(listOf(0.0, 0.0), listOf(0.0, 100.0)))
        assertNull(BlendCurve.of(listOf(0.0, 50.0), listOf(0.0, Double.NaN)))
    }

    @Test
    fun `the map switch is known only where the log says`() {
        assertEquals(3, Med17RowWeights.mapSwitch(Med17LogRow(mapSwitch = 3.0)))
        assertEquals(0, Med17RowWeights.mapSwitch(Med17LogRow(mapSwitch = 0.0)))
        assertNull(Med17RowWeights.mapSwitch(Med17LogRow()))
        assertNull(Med17RowWeights.mapSwitch(Med17LogRow(mapSwitch = -1.0)))
    }

    private fun shares(row: Med17LogRow): Map<StockBaseMap, Double> =
        Med17RowWeights.stockShares(row).associate { it.map to it.share }

    private fun map(
        intake: CamPosition = CamPosition.REFERENCE,
        exhaust: CamPosition = CamPosition.REFERENCE,
        flap: FlapPosition = FlapPosition.OPEN,
        lift: ValveLift = ValveLift.FIRST
    ) = StockBaseMap(intake, exhaust, flap, lift)

    private fun counted(row: Med17LogRow) = shares(row).filterValues { it != 0.0 }

    @Test
    fun `a stock row is shared between the maps its factors lie between`() {
        val row = Med17LogRow(intakeCamFactor = 0.25, exhaustCamFactor = 1.0, flapFactor = 0.0, valveLiftState = 64.0)

        assertEquals(16, shares(row).size)
        assertEquals(
            mapOf(
                map(exhaust = CamPosition.TARGET) to 0.75,
                map(intake = CamPosition.TARGET, exhaust = CamPosition.TARGET) to 0.25
            ),
            counted(row)
        )
    }

    @Test
    fun `the closed flap and the second lift have maps of their own`() {
        // %ZWGRU reads the second-lift maps only while the valve-lift bit is clear (Abbildung 7050 on page 8180 and
        // Abbildung 7057 on page 8188).
        val row = Med17LogRow(intakeCamFactor = 0.0, exhaustCamFactor = 0.0, flapFactor = 1.0, valveLiftState = 0.0)

        assertEquals(mapOf(map(flap = FlapPosition.CLOSED, lift = ValveLift.SECOND) to 1.0), counted(row))
    }

    @Test
    fun `a set valve lift bit is the first lift`() {
        // The ECU logs the set bit as 64.
        val row = Med17LogRow(intakeCamFactor = 0.0, exhaustCamFactor = 0.0, flapFactor = 0.0, valveLiftState = 64.0)

        assertEquals(mapOf(map() to 1.0), counted(row))
    }

    @Test
    fun `a factor the log cannot give leaves both of its maps in full`() {
        val row = Med17LogRow(intakeCamFactor = 0.25, exhaustCamFactor = 0.0, valveLiftState = 64.0)

        assertEquals(
            mapOf(
                map() to 0.75,
                map(intake = CamPosition.TARGET) to 0.25,
                map(flap = FlapPosition.CLOSED) to 0.75,
                map(intake = CamPosition.TARGET, flap = FlapPosition.CLOSED) to 0.25
            ),
            counted(row)
        )
        assertEquals(16, counted(Med17LogRow()).size)
        assertEquals(setOf(1.0), shares(Med17LogRow(intakeCamFactor = 1.5)).values.toSet())
    }

    @Test
    fun `the shares of a fully known row add up to one`() {
        val row = Med17LogRow(intakeCamFactor = 0.3, exhaustCamFactor = 0.6, flapFactor = 0.8, valveLiftState = 64.0)

        assertEquals(1.0, shares(row).values.sum(), 1e-9)
    }

    @Test
    fun `a sparse log holds each channel until its next sample and never across files`() {
        val gap = Double.NaN
        val rows = Med17LogRow.rows(
            mapOf(
                H.RPM_COLUMN_HEADER to listOf(3000.0, 3100.0, 3200.0, 3300.0),
                H.MAP_SWITCH_HEADER to listOf(2.0, gap, gap, 4.0),
                H.FUEL_BLEND_HEADER to listOf(gap, 30.0, gap, gap),
                H.SOURCE_FILE_INDEX_HEADER to listOf(0.0, 0.0, 1.0, 1.0)
            )
        )

        assertEquals(listOf(2.0, 2.0, gap, 4.0), rows.map { it.mapSwitch })
        assertEquals(listOf(gap, 30.0, gap, gap), rows.map { it.fuelBlendPct })
    }

    @Test
    fun `every channel of a parsed log reaches its own place in the row`() {
        val headers = listOf(
            H.MAP_SWITCH_HEADER, H.ETHANOL_CONTENT_HEADER, H.FUEL_BLEND_HEADER, H.IGNITION_BLEND_HEADER,
            H.LOAD_BLEND_HEADER, H.INTAKE_CAM_FACTOR_HEADER, H.EXHAUST_CAM_FACTOR_HEADER, H.FLAP_FACTOR_HEADER,
            H.VALVE_LIFT_STATE_HEADER
        )
        val log = headers.mapIndexed { i, header -> header to listOf(i + 1.0) }.toMap()

        assertEquals(
            listOf(Med17LogRow(1.0, 2.0, 3.0, 4.0, 5.0, 6.0, 7.0, 8.0, 9.0)),
            Med17LogRow.rows(log + (H.RPM_COLUMN_HEADER to listOf(3000.0)))
        )
    }
}

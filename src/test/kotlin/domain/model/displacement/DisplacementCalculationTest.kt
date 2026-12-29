package domain.model.displacement

import data.adapter.FileBinWriteGateway
import data.parser.bin.BinParser
import data.parser.xdf.XdfParser
import data.project.CarHardware
import domain.port.CalibrationState
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import replay.SweepOracles
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class DisplacementCalculationTest {
    @Test
    fun `stock has no proposal and changing displacement writes each constant once`(@TempDir tmp: File) {
        val cal = stock(tmp)
        val gateway = FileBinWriteGateway(knownDefinitionsProvider = { cal.allTableDefinitions })
        val tables = DisplacementCalculation.resolve(cal.tables)
        assertEquals(listOf("KUMSRL", "KISRM"), tables.keys.toList())
        val initial = CarHardware()
        for (litres in listOf(2.6976, 2.7)) {
            assertEquals(emptyList(), DisplacementCalculation.changedBatch(
                cal, DisplacementCalculation.propose(tables, initial, litres, gateway), gateway,
            ))
        }

        val hardware = DisplacementCalculation.pinBaseline(cal.tables, initial, 2.6976, gateway)
        assertEquals(mapOf("0.001046875|0.24087" to 2.6976), hardware.fileDisplacementByIntakeConstants)
        val batch = DisplacementCalculation.changedBatch(
            cal, DisplacementCalculation.propose(tables, hardware, 3.0, gateway), gateway,
        )
        assertEquals(listOf(0x10D6C, 0x13DEA), batch.map { it.first.zAxis.address })
        val bin = checkNotNull(cal.mapSource)
        val before = bin.readBytes()
        gateway.writeBatchToFile(bin, batch)
        val after = bin.readBytes()
        // 134 * 3 / 2.6976 = 149.02. 8029 * 3 / 2.6976 = 8929.05 (0x22E1, little endian).
        assertEquals(listOf(0x95, 0xE1, 0x22), listOf(0x10D6C, 0x13DEA, 0x13DEB).map { after[it].toInt() and 0xff })
        assertEquals(setOf(0x10D6C, 0x13DEA, 0x13DEB), SweepOracles.nonChecksumChangedOffsets(before, after).toSet())
    }

    @Test
    fun `out of range overrides and genuine overlaps refuse the batch`(@TempDir tmp: File) {
        val cal = stock(tmp)
        val gateway = FileBinWriteGateway()
        val tables = DisplacementCalculation.resolve(cal.tables)
        val invalid = DisplacementCalculation.propose(tables, CarHardware(), 2.7, gateway, mapOf("KUMSRL" to 0.002))
        val range = assertFailsWith<IllegalArgumentException> { DisplacementCalculation.changedBatch(cal, invalid, gateway) }
        assertTrue(range.message.orEmpty().startsWith("Refusing to write 'KUMSRL'"))

        val kumsrl = tables.getValue("KUMSRL").first
        val conflicting = cal.copy(tableDefinitions = cal.tableDefinitions + kumsrl.copy(tableName = "KUMSRL_LIMIT"))
        val valid = DisplacementCalculation.propose(tables, CarHardware(), 2.7, gateway, mapOf("KUMSRL" to 0.00125))
        val overlap = assertFailsWith<IllegalArgumentException> {
            DisplacementCalculation.changedBatch(conflicting, valid, gateway)
        }
        assertEquals("Refusing to write 'KUMSRL': overlaps KUMSRL_LIMIT", overlap.message)
    }

    @Test
    fun `a missing KUMSRL still leaves the file's KISRM available for typing`(@TempDir tmp: File) {
        val cal = stock(tmp)
        val tables = DisplacementCalculation.resolve(cal.tables.filterNot { it.first.tableName == "KUMSRL" })
        val gateway = FileBinWriteGateway()
        val stock = DisplacementCalculation.propose(tables, CarHardware(), 3.0, gateway)
        assertEquals("KISRM", stock.single().name)
        assertEquals(0.24087, stock.single().value, 1e-9)
        assertEquals(emptyList(), DisplacementCalculation.changedBatch(cal, stock, gateway))

        val typed = DisplacementCalculation.propose(tables, CarHardware(), 3.0, gateway, mapOf("KISRM" to 0.27))
        val batch = DisplacementCalculation.changedBatch(cal, typed, gateway)
        assertEquals(0x13DEA, batch.single().first.zAxis.address)
        assertEquals(0.27, batch.single().second.zAxis[0][0])
    }

    private fun stock(tmp: File): CalibrationState {
        val bin = File("example/me7/bin/8D0907551M-0002.bin").copyTo(File(tmp, "draft.bin"))
        val xdf = File("example/me7/xdf/8D0907551M-20190711.xdf")
        val definitions = xdf.inputStream().use { XdfParser.parseToList(it).second }
        val tables = bin.inputStream().use { BinParser.parseToList(it, definitions) }
        return CalibrationState(tables = tables, tableDefinitions = definitions, binFile = bin, mapSource = bin)
    }
}

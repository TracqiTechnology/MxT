package data.project.draft

import data.logs.FuelChangeBoundary
import data.parser.bin.BinParser
import data.parser.xdf.XdfParser
import support.PrivateTestData
import java.io.FileInputStream
import kotlin.test.Test

class TmpKrkteDiagTest {
    @Test
    fun diag() {
        val xdf = PrivateTestData.file("example/med17/404E/404E_normal.xdf")
        val bin = PrivateTestData.file("example/med17/404E/MED17_1_62_STOCK.bin")
        val (_, xdfDefs) = FileInputStream(xdf).use { XdfParser.parseToList(it) }
        val merged = BinParser.mergeDefinitionsWithReasons(xdfDefs, emptyList(), emptyList(), emptyList()).tables
        val r0 = bin.readBytes()
        val r2 = r0.copyOf()
        fun put16(addr: Int, v: Int) { r2[addr] = (v and 0xFF).toByte(); r2[addr + 1] = ((v shr 8) and 0xFF).toByte() }
        put16(0x516C2, 3099)
        put16(0x51A7A, 11679)
        put16(0x70F80, 3099)
        put16(0x70FF8, 11679)
        for (d in merged) {
            if (d.zAxis.address in listOf(0x516C2, 0x51A7A, 0x70F80, 0x70FF8)) {
                println("DEF name='${d.tableName}' addr=0x${d.zAxis.address.toString(16)} z=${d.zAxis} ranges=${FuelChangeBoundary.byteRangesFor(listOf(d))}")
            }
        }
        val names = changedMaps(r0, r2, merged, emptyList())
        println("CHANGED COUNT=${names.size}:")
        names.forEach { println("  - $it") }
    }
}

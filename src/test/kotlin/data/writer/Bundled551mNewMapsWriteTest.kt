package data.writer

import data.parser.bin.BinParser
import data.parser.xdf.TableDefinition
import data.parser.xdf.XdfParser
import domain.math.map.Map3d
import java.io.File
import java.io.FileInputStream
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/**
 * #184: KFDZK (s8, 0.75) and KFSWKFZK (u8, -0.75) of the bundled 2019 XDF, written and resampled. The stock
 * maps are flat (all 0x00 / all 0x80), so only non-flat values show whether the negative factor and the
 * signed type encode and resample. Expected bytes are hand-derived: raw = value / factor.
 */
class Bundled551mNewMapsWriteTest {
    private val xdf = File("example/me7/xdf/8D0907551M-20190711.xdf")
    private val stockBin = File("example/me7/bin/8D0907551M-0002.bin")
    private lateinit var defs: List<TableDefinition>
    private lateinit var tmp: File

    @BeforeTest
    fun setUp() {
        defs = BinParser.mergeDefinitions(XdfParser.parseToList(FileInputStream(xdf)).second, emptyList())
        tmp = File.createTempFile("mxt-184", ".bin")
        stockBin.copyTo(tmp, overwrite = true)
    }

    @AfterTest
    fun tearDown() {
        tmp.delete()
    }

    private fun read(def: TableDefinition): Map3d = BinParser.parseToList(FileInputStream(tmp), listOf(def)).single().second
    private fun byteAt(at: Int): Int = tmp.readBytes()[at].toInt() and 0xFF

    @Test
    fun `KFSWKFZK encodes through its negative factor`() {
        val def = defs.single { it.tableName == "KFSWKFZK" }
        val map = read(def)
        val z = Array(16) { r -> Array(12) { c -> map.zAxis[r][c] } }
        z[0][0] = -60.0     // 80 * -0.75
        z[0][1] = -0.75     // 1
        z[15][11] = -191.25 // 255
        BinWriter.write(tmp, def, Map3d(map.xAxis, map.yAxis, z), knownDefinitions = defs)
        assertEquals(80, byteAt(0x1A273))
        assertEquals(1, byteAt(0x1A273 + 1))
        assertEquals(128, byteAt(0x1A273 + 2))
        assertEquals(255, byteAt(0x1A273 + 191))
        assertEquals(-60.0, read(def).zAxis[0][0], 1e-9)
    }

    @Test
    fun `KFDZK encodes negative angles as signed bytes`() {
        val def = defs.single { it.tableName == "KFDZK" }
        val map = read(def)
        val z = Array(16) { r -> Array(12) { c -> map.zAxis[r][c] } }
        z[0][0] = -3.0 // -4 = 0xFC
        z[0][1] = 0.75 // 1
        BinWriter.write(tmp, def, Map3d(map.xAxis, map.yAxis, z), knownDefinitions = defs)
        assertEquals(0xFC, byteAt(0x1A1B3))
        assertEquals(1, byteAt(0x1A1B3 + 1))
        assertEquals(-3.0, read(def).zAxis[0][0], 1e-9)
    }

    @Test
    fun `a KFZW load axis write resamples KFSWKFZK and KFDZK`() {
        // Row 0 ramps: KFSWKFZK raw 100, 110, ... 210; KFDZK raw -10, -8, ... 12.
        val sw = defs.single { it.tableName == "KFSWKFZK" }
        val dzk = defs.single { it.tableName == "KFDZK" }
        val swMap = read(sw)
        val dzkMap = read(dzk)
        val swZ = Array(16) { r -> Array(12) { c -> if (r == 0) -0.75 * (100 + 10 * c) else swMap.zAxis[r][c] } }
        val dzkZ = Array(16) { r -> Array(12) { c -> if (r == 0) 0.75 * (-10 + 2 * c) else dzkMap.zAxis[r][c] } }
        BinWriter.write(tmp, sw, Map3d(swMap.xAxis, swMap.yAxis, swZ), knownDefinitions = defs)
        BinWriter.write(tmp, dzk, Map3d(dzkMap.xAxis, dzkMap.yAxis, dzkZ), knownDefinitions = defs)
        assertEquals(110, byteAt(0x1A273 + 1))
        assertEquals(0xF8, byteAt(0x1A1B3 + 1))

        // Stock load axis raw 13, 24, 36, ...: move breakpoint 1 from 24 to 30, halfway to 36.
        val kfzw = defs.first { it.tableName == "KFZW" && it.xAxis!!.address == 0x100FF }
        val zwMap = read(kfzw)
        assertEquals(24 * 0.75, zwMap.xAxis[1], 1e-9)
        assertEquals(36 * 0.75, zwMap.xAxis[2], 1e-9)
        val newX = zwMap.xAxis.copyOf().also { it[1] = 30 * 0.75 }
        val primary = kfzw to Map3d(newX, zwMap.yAxis, zwMap.zAxis)
        val missing = assertFailsWith<SharedAxisWriteRefusedException> {
            BinWriter.writeBatch(tmp, listOf(primary), knownDefinitions = defs)
        }.missing
        assertEquals(true, missing.any { it.tableName == "KFSWKFZK" }, "KFSWKFZK is a sharer: ${missing.map { it.tableName }}")
        assertEquals(true, missing.any { it.tableName == "KFDZK" }, "KFDZK is a sharer: ${missing.map { it.tableName }}")
        BinWriter.writeBatch(tmp, SharedAxisBatch.build(primary, BinParser.parseToList(FileInputStream(tmp), missing)), knownDefinitions = defs)

        assertEquals(30, byteAt(0x100FF + 1), "the axis breakpoint")
        // Halfway between columns 1 and 2: raw (110 + 120) / 2 = 115 and (-8 + -6) / 2 = -7 = 0xF9.
        assertEquals(115, byteAt(0x1A273 + 1), "KFSWKFZK row 0 column 1")
        assertEquals(0xF9, byteAt(0x1A1B3 + 1), "KFDZK row 0 column 1")
        assertEquals(100, byteAt(0x1A273), "KFSWKFZK row 0 column 0")
        assertEquals(120, byteAt(0x1A273 + 2), "KFSWKFZK row 0 column 2")
    }

    /** FZWWLRLN shares only its rpm axis, with KFZWWLNM: a move of that axis resamples it, a KFZWWLNM cell does not. */
    @Test
    fun `a KFZWWLNM rpm axis move resamples FZWWLRLN and a cell write leaves it`() {
        val offset = defs.single { it.tableName == "KFZWWLNM" }
        val weight = defs.single { it.tableName == "FZWWLRLN" }
        val weightMap = read(weight)
        // Row 2 of the weight a different value from rows 1 and 3, so a resample shows: 32, 96, 32 counts.
        val z = Array(12) { r -> Array(6) { c -> weightMap.zAxis[r][c] } }
        z[1][0] = 0.25; z[2][0] = 0.75; z[3][0] = 0.25
        BinWriter.write(tmp, weight, Map3d(weightMap.xAxis, weightMap.yAxis, z), knownDefinitions = defs)
        assertEquals(96, byteAt(0x11DF3 + 2 * 6))

        val before = tmp.readBytes()
        val offsetMap = read(offset)
        val cell = Array(offsetMap.zAxis.size) { offsetMap.zAxis[it].copyOf() }.also { it[0][0] = it[0][0] - 0.75 }
        BinWriter.write(tmp, offset, Map3d(offsetMap.xAxis, offsetMap.yAxis, cell), knownDefinitions = defs)
        for (i in 0 until 72) assertEquals(before[0x11DF3 + i], tmp.readBytes()[0x11DF3 + i], "weight byte $i")

        // rpm raw at 0x10097: 13, 18, 25, 38, ... (520, 720, 1000, 1520). Move 1000 (25) to 1240 (31).
        assertEquals(25, byteAt(0x10097 + 2))
        val map = read(offset)
        val rpm = map.yAxis.copyOf().also { it[2] = 31 * 40.0 }
        val primary = offset to Map3d(map.xAxis, rpm, map.zAxis)
        val missing = assertFailsWith<SharedAxisWriteRefusedException> {
            BinWriter.writeBatch(tmp, listOf(primary), knownDefinitions = defs)
        }.missing
        assertEquals(true, missing.any { it.tableName == "FZWWLRLN" }, "FZWWLRLN is a sharer: ${missing.map { it.tableName }}")
        BinWriter.writeBatch(tmp, SharedAxisBatch.build(primary, BinParser.parseToList(FileInputStream(tmp), missing)), knownDefinitions = defs)
        assertEquals(31, byteAt(0x10097 + 2))
        // 1240 rpm lies (31 - 25) / (38 - 25) = 6/13 of the way from row 2 (96) to row 3 (32): 96 - 64 x 6/13 = 66.5.
        assertEquals(true, byteAt(0x11DF3 + 2 * 6) in 66..67, "resampled: ${byteAt(0x11DF3 + 2 * 6)}")
        assertEquals(32, byteAt(0x11DF3 + 1 * 6))
    }
}

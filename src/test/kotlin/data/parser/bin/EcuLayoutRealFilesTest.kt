package data.parser.bin

import data.parser.csv.WinOlsCsvParser
import data.parser.kp.KpHintParser
import data.parser.xdf.TableDefinition
import data.parser.xdf.XdfParser
import data.writer.BinWriter
import domain.math.map.Map3d
import java.io.ByteArrayInputStream
import java.io.File
import kotlin.math.abs
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.test.fail
import support.PrivateTestData

/**
 * KFZW (ME7 551M) and KFMIOPS / WDKUGDN (MED9 1K0907115) read and edit from the
 * layout the ECU stores in the BIN, not from the XDF where the two disagree.
 *
 * - 1K090711S.xdf puts KFMIOPS and WDKUGDN 4 bytes early, on top of the ECU's
 *   [nx][ny] / [n] count header. MxT moves them onto the header.
 * - The 551M 16-bit KFZW load axis only exists in BINs with that code patch. On an
 *   unpatched BIN, a 16-bit KFZW definition takes the 8-bit load axis from another
 *   loaded definition of the same map (the 2019 XDF's own 8-bit entry, or the KP).
 * - Kaleb's 551M definitions from the S4 Drive folder (private test data under
 *   example/me7/s4) behave the same way: the 2017 XDF there is a 16-bit KFZW
 *   definition too, and the newest 2019 XDF adds a 16-bit KFLDHBN.
 */
class EcuLayoutRealFilesTest {

    private val files = mutableListOf<File>()

    @AfterTest
    fun cleanup() = files.forEach { it.delete() }

    private fun xdf(path: String) = File(path).inputStream().use { XdfParser.parseToList(it).second }

    private fun parse(bin: ByteArray, defs: List<TableDefinition>) =
        BinParser.parseToList(ByteArrayInputStream(bin), defs)

    private fun copyOf(path: String): File =
        File.createTempFile("mxt-ecu-layout", ".bin").also { File(path).copyTo(it, overwrite = true); files += it }

    private fun assertClose(expected: List<Double>, actual: List<Double>, what: String) {
        assertEquals(expected.size, actual.size, "$what size")
        expected.zip(actual).forEachIndexed { i, (e, a) ->
            assertTrue(abs(e - a) <= 1e-3 * maxOf(1.0, abs(e)), "$what[$i]: expected $e, read $a")
        }
    }

    /** Edit every cell (rotate the values), write, re-read with all definitions, and compare. */
    private fun editAndReopen(file: File, defs: List<TableDefinition>, title: String, description: String? = null) {
        val original = file.readBytes()
        val (def, map) = parse(original, defs).firstOrNull { (d, _) ->
            d.tableName == title && (description == null || d.tableDescription == description)
        } ?: fail("'$title' not found")

        BinWriter.write(file, def, Map3d(map))
        assertContentEquals(original, file.readBytes(), "'$title' written back unchanged must not change the BIN")

        val cells = map.zAxis.flatMap { it.toList() }
        val rotated = cells.drop(1) + cells.first()
        val cols = map.zAxis.first().size
        val edited = Map3d(map).apply {
            for (r in zAxis.indices) for (c in zAxis[r].indices) zAxis[r][c] = rotated[r * cols + c]
        }
        assertTrue(cells != rotated, "'$title' has no distinct values to edit")
        BinWriter.write(file, def, edited)

        val after = file.readBytes()
        val z = def.zAxis
        val zEnd = z.address + maxOf(z.rowCount, 1) * maxOf(z.columnCount, 1) * (z.sizeBits / 8)
        val outside = original.indices.filter { original[it] != after[it] && it !in z.address until zEnd }
        assertTrue(outside.isEmpty(), "'$title' edit changed bytes outside its values: ${outside.take(8).map { "0x" + it.toString(16) }}")

        val reopened = parse(after, defs).first { (d, _) -> d.tableName == title && (description == null || d.tableDescription == description) }.second
        assertClose(rotated, reopened.zAxis.flatMap { it.toList() }, "'$title' reopened")
        file.writeBytes(original)
    }

    // ── MED9 1K0907115 ───────────────────────────────────────────────────

    private val med9Xdf = "example/med9/1K090711S.xdf"
    private val med9Bin = "example/med9/MED9_STOCK.bin"
    private val kfmiops = "Optimal Engine Torque Stratified (KFMIOPS)"
    private val wdkugdn = "Throttle Angle No-Restriction (WDKUGDN)"

    @Test
    fun `MED9 KFMIOPS reads from the ECU's 16 by 11 header`() {
        val (def, map) = parse(File(med9Bin).readBytes(), xdf(med9Xdf)).first { it.first.tableName == kfmiops }
        assertEquals(0x1ca9ac, def.xAxis!!.address)
        assertEquals(0x1ca9cc, def.yAxis!!.address)
        assertEquals(0x1ca9e2, def.zAxis.address)
        assertClose(
            listOf(500.0, 700.0, 800.0, 1000.0, 1240.0, 1520.0, 2000.0, 2520.0, 3000.0, 3520.0, 4000.0, 4520.0, 5000.0, 5520.0, 6000.0, 6520.0),
            map.xAxis.toList(), "KFMIOPS rpm"
        )
        assertClose(listOf(427 * 0.023438, 6400 * 0.023438), listOf(map.yAxis.first(), map.yAxis.last()), "KFMIOPS load")
        assertClose(listOf(3533 * 0.001526, 5391 * 0.001526), listOf(map.zAxis[0][0], map.zAxis[1][0]), "KFMIOPS first rpm column")
    }

    @Test
    fun `MED9 WDKUGDN reads from the ECU's count word`() {
        val (def, map) = parse(File(med9Bin).readBytes(), xdf(med9Xdf)).first { it.first.tableName == wdkugdn }
        assertEquals(0x1d087e, def.xAxis!!.address)
        assertEquals(0x1d0896, def.zAxis.address)
        assertClose(
            listOf(1000.0, 1250.0, 1500.0, 1750.0, 2000.0, 2500.0, 3000.0, 3500.0, 4000.0, 5000.0, 6000.0, 6520.0),
            map.xAxis.toList(), "WDKUGDN rpm"
        )
        assertClose(listOf(50, 58, 64, 68, 73, 81, 93, 103, 111, 119, 128, 141).map { it * 0.390625 }, map.zAxis[0].toList(), "WDKUGDN")
    }

    @Test
    fun `MED9 KFMIOPS and WDKUGDN edit and reopen`() {
        val file = copyOf(med9Bin)
        val defs = xdf(med9Xdf)
        editAndReopen(file, defs, kfmiops)
        editAndReopen(file, defs, wdkugdn)
    }

    // ── ME7 551M KFZW ────────────────────────────────────────────────────

    private val me7Xdf2019 = "example/me7/xdf/8D0907551M-20190711.xdf"
    private val me7Xdf16 = "example/me7/xdf/8D0907551M-20170411-16bit-kfzw.xdf"
    private val unpatched = "example/me7/bin/8D0907551M-0002.bin"
    private val patched = "example/me7/bin/8D0907551M-0002 (16Bit KFZW).bin"
    private val kpCsv = "example/me7/kp/8D0907551M-20190711.csv"
    private val load8 = listOf(13, 24, 36, 52, 67, 83, 99, 130, 161, 193, 224, 255).map { it * 0.75 }

    @Test
    fun `2019 XDF - every KFZW entry reads the 8-bit load axis on an unpatched BIN`() {
        val kfzw = parse(File(unpatched).readBytes(), xdf(me7Xdf2019)).filter { it.first.tableName == "KFZW" }
        assertEquals(3, kfzw.size)
        for ((def, map) in kfzw) {
            assertEquals(0x100ff, def.xAxis!!.address, def.tableDescription)
            assertClose(load8, map.xAxis.toList(), "KFZW '${def.tableDescription}' load")
        }
    }

    @Test
    fun `2019 XDF - KFZW and KFZW2 16-bit entries edit and reopen on an unpatched BIN`() {
        val file = copyOf(unpatched)
        val defs = xdf(me7Xdf2019)
        editAndReopen(file, defs, "KFZW", "Ignition angle map, 16 bit load")
        val kfzw2Sixteen = defs.first { it.tableName == "KFZW2" && it.xAxis!!.sizeBits == 16 }.tableDescription
        editAndReopen(file, defs, "KFZW2", kfzw2Sixteen)
    }

    @Test
    fun `2019 XDF - a patched BIN keeps its 16-bit load axis`() {
        val maps = parse(File(patched).readBytes(), xdf(me7Xdf2019))
        val sixteen = maps.filter { it.first.tableName == "KFZW" && it.first.tableDescription.contains("16 bit") }
        assertTrue(sixteen.isNotEmpty())
        for ((def, map) in sixteen) {
            assertEquals(0x10032, def.xAxis!!.address)
            assertTrue(map.xAxis.toList().zipWithNext().all { (a, b) -> b > a }, "16-bit load axis in order: ${map.xAxis.toList()}")
        }
    }

    @Test
    fun `2017 16-bit XDF with the KP loaded reads and edits KFZW on an unpatched BIN`() {
        val defs = BinParser.mergeDefinitions(xdf(me7Xdf16), WinOlsCsvParser.parseFile(File(kpCsv)))
        val (def, map) = parse(File(unpatched).readBytes(), defs).first { it.first.tableName == "KFZW (16-bit load)" }
        assertEquals(0x100ff, def.xAxis!!.address)
        assertClose(load8, map.xAxis.toList(), "KFZW (16-bit load) load")
        editAndReopen(copyOf(unpatched), defs, "KFZW (16-bit load)")
    }

    @Test
    fun `2017 16-bit XDF alone still refuses KFZW edits on an unpatched BIN, and says why`() {
        // Nothing loaded says where this BIN's load axis is, so MxT keeps refusing.
        val file = copyOf(unpatched)
        val before = file.readBytes()
        val (def, map) = parse(before, xdf(me7Xdf16)).first { it.first.tableName == "KFZW (16-bit load)" }
        val edited = Map3d(map).apply { zAxis[0][0] = zAxis[0][0] + 0.75 }
        val error = assertFailsWith<IllegalArgumentException> { BinWriter.write(file, def, edited) }
        assertTrue(error.message.orEmpty().contains("does not match"), error.message)
        assertTrue(error.message.orEmpty().contains("blank bytes at 0x10032"), error.message)
        assertContentEquals(before, file.readBytes())
    }

    private val kp2019 = "example/me7/kp/8D0907551M-20190711.kp"

    @Test
    fun `2019 KP alone reads KFZW and KFZW2 on the 8-bit load axis and edits them on an unpatched BIN`() {
        // KFZW and KFZW2 have plain names in the KP (no "(AR ...)" note).
        val defs = BinParser.mergeDefinitions(emptyList(), emptyList(), KpHintParser.parseFileDefinitions(File(kp2019)))
        val parsed = parse(File(unpatched).readBytes(), defs)
        for ((name, address) in listOf("KFZW" to 0x11c72, "KFZW2" to 0x11d32)) {
            val (def, map) = parsed.first { it.first.tableName == name }
            assertEquals(address, def.zAxis.address, "$name address")
            assertEquals(0x100ff, def.xAxis!!.address, "$name load axis address")
            assertEquals(0x100c2, def.yAxis!!.address, "$name rpm axis address")
            assertClose(load8, map.xAxis.toList(), "$name load axis")
        }
        val file = copyOf(unpatched)
        for (name in listOf("KFZW", "KFZW2")) editAndReopen(file, defs, name)
    }

    @Test
    fun `2019 KP alone reads KFMIOP, KFMIRL, KFPBRK and KFLDRQ2 on their own axes and edits them`() {
        // These are named with an "(AR ...)" note. They used to read axes the legacy scan
        // guessed: KFMIOP's load axis at 0x10000, KFLDRQ2's 8-bit rpm axis as 16-bit (#138).
        val defs = BinParser.mergeDefinitions(emptyList(), emptyList(), KpHintParser.parseFileDefinitions(File(kp2019)))
        val parsed = parse(File(unpatched).readBytes(), defs)
        val expected = mapOf(
            "KFMIOP" to Triple(0x16186, 0x162e8, 0x12b04),
            "KFMIRL" to Triple(0x14bee, 0x14bd6, 0x14bb6),
            "KFPBRK" to Triple(0x1bb4e, 0x1bb3a, 0x1bb26),
            "KFLDRQ2" to Triple(0x1d8ee, 0x10070, 0x10085),
        )
        for ((name, addresses) in expected) {
            val (def, _) = parsed.first { it.first.tableName == name }
            assertEquals(addresses.first, def.zAxis.address, "$name address")
            assertEquals(addresses.second, def.xAxis!!.address, "$name x axis address")
            assertEquals(addresses.third, def.yAxis!!.address, "$name y axis address")
        }
        val kfmiop = parsed.first { it.first.tableName == "KFMIOP" }.second
        assertClose(listOf(416, 768, 1152).map { it * 0.023438 }, kfmiop.xAxis.take(3), "KFMIOP load axis")
        assertClose(listOf(1760, 2880, 4000).map { it * 0.25 }, kfmiop.yAxis.take(3), "KFMIOP rpm axis")
        val kfldrq2 = parsed.first { it.first.tableName == "KFLDRQ2" }
        assertEquals(8, kfldrq2.first.yAxis!!.sizeBits, "KFLDRQ2 rpm axis size")
        assertClose(listOf(25, 38, 50, 63, 75, 100, 125, 150).map { it * 40.0 }, kfldrq2.second.yAxis.toList(), "KFLDRQ2 rpm axis")

        val file = copyOf(unpatched)
        for (name in expected.keys) editAndReopen(file, defs, name)
    }

    @Test
    fun `2017 16-bit XDF with the 2019 KP loaded reads and edits KFZW on an unpatched BIN`() {
        val defs = BinParser.mergeDefinitions(xdf(me7Xdf16), emptyList(), KpHintParser.parseFileDefinitions(File(kp2019)))
        val (def, map) = parse(File(unpatched).readBytes(), defs).first { it.first.tableName == "KFZW (16-bit load)" }
        assertEquals(0x100ff, def.xAxis!!.address)
        assertClose(load8, map.xAxis.toList(), "KFZW (16-bit load) load")
        editAndReopen(copyOf(unpatched), defs, "KFZW (16-bit load)")
    }

    // ── ME7 551M definitions from Kaleb's S4 Drive folder (private test data) ──

    private val s4Xdf2017 = "example/me7/s4/8D0907551M-20170411.xdf"
    private val s4Xdf2019 = "example/me7/s4/8D0907551M-20190711-kfldhbn16.xdf"
    private val s4KfldhbnBin = "example/me7/s4/8D0907551M-0002 (16Bit KFZW-KFLDHBN).bin"
    private val s4Kp16 = "example/me7/s4/8D0907551M-0002 (16Bit KFZW).kp"
    private val kfzw16 = listOf("KFZW (16-bit load)", "KFZW2 (16-bit load)")

    private fun s4(path: String): String = PrivateTestData.file(path).path

    @Test
    fun `S4 2017 XDF - its KFZW entries are the 16-bit load ones as well`() {
        // The 2017 XDF without "16bit" in its name still points KFZW at the patch's 16-bit axis.
        val defs = xdf(s4(s4Xdf2017))
        assertTrue(defs.none { it.tableName == "KFZW" || it.tableName == "KFZW2" })
        for (name in kfzw16) {
            val x = defs.single { it.tableName == name }.xAxis!!
            assertEquals(0x10032, x.address, name)
            assertEquals(16, x.sizeBits, name)
        }
    }

    @Test
    fun `S4 2017 XDF alone edits KFZW on an unpatched BIN through the ECU's own 8-bit load axis, and on a patched one`() {
        val defs = xdf(s4(s4Xdf2017))
        // The unpatched BIN has no 16-bit load axis; its rpm axis (count at 0x100C1)
        // runs straight on to the 8-bit load axis (count at 0x100FE), which the XDF
        // also defines on its own as "Axis: Load (timing)".
        val load8 = listOf(13, 24, 36, 52, 67, 83, 99, 130, 161, 193, 224, 255).map { it * 0.75 }
        val parsed = parse(File(unpatched).readBytes(), defs)
        for (name in kfzw16) {
            val (def, map) = parsed.first { it.first.tableName == name }
            assertEquals(0x100FF, def.xAxis!!.address, "$name load axis address")
            assertEquals(8, def.xAxis!!.sizeBits, "$name load axis size")
            assertClose(load8, map.xAxis.toList(), "$name load axis")
        }
        val unpatchedCopy = copyOf(unpatched)
        for (name in kfzw16) editAndReopen(unpatchedCopy, defs, name)

        val patchedCopy = copyOf(patched)
        for (name in kfzw16) editAndReopen(patchedCopy, defs, name)
    }

    @Test
    fun `16-bit KFZW KP reads and edits on its patched BIN and is refused on an unpatched one`() {
        // Its maps are named "KFZW 16" and "KFZW2 16", with no "(AR ...)" note.
        val defs = KpHintParser.parseFileDefinitions(File(s4(s4Kp16))).let { BinParser.mergeDefinitions(emptyList(), emptyList(), it) }
        val kfzw = defs.single { it.zAxis.address == 0x11c72 }
        assertEquals("KFZW 16", kfzw.tableName)
        assertEquals(0x10032, kfzw.xAxis!!.address)

        val (_, map) = parse(File(patched).readBytes(), defs).first { it.first.tableName == kfzw.tableName }
        val load16 = listOf(416, 768, 1152, 1664, 2144, 2656, 3167, 4159, 5151, 6175, 7168, 8159).map { it * 0.023438 }
        assertClose(load16, map.xAxis.toList(), "${kfzw.tableName} load")
        editAndReopen(copyOf(patched), defs, kfzw.tableName)

        val file = copyOf(unpatched)
        val before = file.readBytes()
        val (def, unpatchedMap) = parse(before, defs).first { it.first.tableName == kfzw.tableName }
        val edited = Map3d(unpatchedMap).apply { zAxis[0][0] = zAxis[0][0] + 0.75 }
        val error = assertFailsWith<IllegalArgumentException> { BinWriter.write(file, def, edited) }
        assertTrue(error.message.orEmpty().contains("does not match"), error.message)
        assertContentEquals(before, file.readBytes())
    }

    @Test
    fun `newest 2019 XDF - KFLDHBN 16bit reads and edits on the KFLDHBN-patched BIN and is refused on an unpatched one`() {
        val defs = xdf(s4(s4Xdf2019))
        val name = "KFLDHBN (16bit)"
        val (_, map) = parse(File(s4(s4KfldhbnBin)).readBytes(), defs).first { it.first.tableName == name }
        assertClose(listOf(37, 64, 91, 117, 144, 171, 197, 224).map { it * 0.75 - 48 }, map.xAxis.toList(), "$name intake air temperature")
        assertClose(listOf(25, 38, 50, 63, 75, 100, 125, 150).map { it * 40.0 }, map.yAxis.toList(), "$name rpm")
        editAndReopen(copyOf(s4(s4KfldhbnBin)), defs, name)

        val file = copyOf(unpatched)
        val before = file.readBytes()
        val (def, unpatchedMap) = parse(before, defs).first { it.first.tableName == name }
        // Lower the value: the blank cells already hold the largest value 16 bits can store.
        val edited = Map3d(unpatchedMap).apply { zAxis[0][0] = zAxis[0][0] - 1.0 }
        val error = assertFailsWith<IllegalArgumentException> { BinWriter.write(file, def, edited) }
        assertTrue(error.message.orEmpty().contains("does not match"), error.message)
        assertContentEquals(before, file.readBytes())
    }
}

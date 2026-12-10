package replay

import data.model.EcuPlatform
import data.parser.a2l.A2lCalibrationParser
import data.parser.bin.BinParser
import data.parser.csv.WinOlsCsvParser
import data.parser.kp.KpHintParser
import data.parser.xdf.TableDefinition
import data.preferences.a2l.A2lFilePreferences
import data.preferences.bin.BinFilePreferences
import data.preferences.csv.WinOlsCsvFilePreferences
import data.preferences.kp.KpFilePreferences
import data.preferences.platform.EcuPlatformPreference
import data.preferences.xdf.XdfFilePreferences
import domain.math.map.Map3d
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.util.Collections
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * Choosing another definition file (XDF, KP, WinOLS CSV, A2L) while the BIN stays (#200), and choosing another
 * definition and BIN while the new definition is still being parsed (#258, the shape of #250 for the three
 * definition sources that did not record their file).
 *
 * The 551M 0002 BIN (KFZW is 12x16 signed bytes at 0x11C72, x 0.75: z[0][8] is the byte at 0x11C7A, `f2` = -14 ->
 * -10.5, derivation in [ConfigurationW6]) and the MED9 BIN (BSGTYP, one byte).
 *
 * The definitions the app is switched to are copies of the shipped ones with one number changed by hand:
 *  - XDF: KFZW's z equation `0.750000 * X` -> `0.375000 * X`: z[0][8] = -14 x 0.375 = -5.25.
 *  - KP: KFZW's z address 0x11C72 -> 0x11C76 (start and end in the counted record): z[0][8] is then the byte at
 *    0x11C7E, `26` = 38 -> 38 x 0.75 = 28.5.
 *  - CSV: the KFZW row's address 0x11c72 -> 0x11c76.
 *  - A2L: BSGTYP's address 0x1E0110 -> 0x1E0111 (the bytes there are `0c` and `7d`).
 */
class DefinitionSwitchReplayTest : ReplayTestBase() {

    private companion object {
        val XDF = ReplayFixtures.file("example/me7/xdf/8D0907551M-20190711.xdf")
        val BIN = ReplayFixtures.file("example/me7/bin/8D0907551M-0002.bin")
        val KP = ReplayFixtures.file("example/me7/kp/8D0907551M-20190711.kp")
        val CSV = ReplayFixtures.file("example/me7/kp/8D0907551M-20190711.csv")
        val MED9_BIN get() = ReplayFixtures.MED9_BIN
        val A2L = File("src/test/resources/a2l/med9_sample.a2l")

        const val KFZW_Z = 0x11C72
        const val KFZW_Z_OTHER = 0x11C76
        const val BSGTYP = 0x1E0110

        /** Long enough for a publish of a parse to land if one were going to. */
        const val OBSERVE_MS = 3_000L
        const val TIMEOUT_MS = 60_000L
    }

    @AfterTest
    fun clearDefinitions() {
        XdfFilePreferences.clear()
        KpFilePreferences.clear()
        WinOlsCsvFilePreferences.clear()
        A2lFilePreferences.clear()
        BinFilePreferences.clear()
    }

    // ── #200: the old maps do not stay up while the new definition is read ───────────────────────────────────

    @Test
    fun `another XDF over the same BIN takes the previous XDF's maps off the screens until it is read`() {
        ReplayFixtures.require(XDF); ReplayFixtures.require(BIN)
        withTemp { dir ->
            val other = File(dir, "other.xdf").also { it.writeBytes(xdfWithKfzwEquation(XDF, "0.375000 * X")) }
            ReplayHarness.open(XDF, BIN).use { s ->
                assertEquals(-10.5, kfzwCell(s.shown), "KFZW z[0][8] with the first XDF")

                // A slow read: BinParser's parse lock is held while the user picks the other XDF.
                val mutex = assertNotNull(ReplayHarness.parseMutex(), "BinParser's parse lock")
                runBlocking { mutex.lock() }
                try {
                    XdfFilePreferences.setFile(other)
                    assertEquals(emptyList(), BinParser.mapList.value.map { it.first.tableName },
                        "the maps of the previous XDF are still shown while the new XDF's BIN read is pending")
                    assertNull(ReplayHarness.mapSource()?.value, "the file the shown maps were read from")
                } finally {
                    mutex.unlock()
                }
                awaitUntil("the BIN decoded with the other XDF") {
                    ReplayHarness.mapSource()?.value?.canonicalFile == s.binFile.canonicalFile && kfzwCell(BinParser.mapList.value) == -5.25
                }
            }
        }
    }

    @Test
    fun `another KP over the same BIN takes the previous KP's maps off the screens until it is read`() {
        ReplayFixtures.require(KP); ReplayFixtures.require(BIN)
        withTemp { dir ->
            val first = KP.copyTo(File(dir, "first.kp"))
            val second = KP.copyTo(File(dir, "second.kp"))
            val bin = BIN.copyTo(File(dir, "car.bin"))
            ReplayHarness.ensureStarted()
            EcuPlatformPreference.platform = EcuPlatform.ME7
            XdfFilePreferences.clear()
            KpFilePreferences.setFile(first)
            BinFilePreferences.setFile(bin)
            awaitUntil("the BIN decoded with the first KP") {
                ReplayHarness.mapSource()?.value == bin && kfzwCell(BinParser.mapList.value) == -10.5
            }

            val mutex = assertNotNull(ReplayHarness.parseMutex(), "BinParser's parse lock")
            runBlocking { mutex.lock() }
            try {
                KpFilePreferences.setFile(second)
                assertEquals(emptyList(), BinParser.mapList.value.map { it.first.tableName },
                    "the maps of the previous KP are still shown while the new KP's BIN read is pending")
                assertNull(ReplayHarness.mapSource()?.value, "the file the shown maps were read from")
            } finally {
                mutex.unlock()
            }
            awaitUntil("the BIN decoded with the second KP") {
                ReplayHarness.mapSource()?.value == bin && kfzwCell(BinParser.mapList.value) == -10.5
            }
        }
    }

    // ── #258: a BIN chosen before the new KP / CSV / A2L is parsed is not published with the old one's tables ──

    @Test
    fun `a BIN chosen before the new KP is parsed is not published with the previous KP's tables`() {
        ReplayFixtures.require(KP); ReplayFixtures.require(BIN)
        withTemp { dir ->
            val first = KP.copyTo(File(dir, "first.kp"))
            val second = File(dir, "second.kp").also { variantKp(KP, it, KFZW_Z, KFZW_Z_OTHER) }
            val bin1 = BIN.copyTo(File(dir, "first.bin"))
            val bin2 = BIN.copyTo(File(dir, "second.bin"))
            val expectedOther = (BIN.readBytes()[KFZW_Z_OTHER + 8].toInt()) * 0.75 // the byte, signed, x 0.75
            assertEquals(28.5, expectedOther, "hand derivation: 0x26 = 38 x 0.75")
            switchWhileParsing(
                parser = KpHintParser, platform = EcuPlatform.ME7,
                setDefinition = { KpFilePreferences.setFile(it) }, first = first, second = second, bin1 = bin1, bin2 = bin2,
                probeName = "KFZW", firstAddress = KFZW_Z, secondAddress = KFZW_Z_OTHER
            )
            val cell = kfzwCell(BinParser.mapList.value)
            assertEquals(expectedOther, cell, "KFZW z[0][8] of ${bin2.name} as decoded with the second KP")
        }
    }

    @Test
    fun `a BIN chosen before the new WinOLS CSV is parsed is not published with the previous CSV's tables`() {
        ReplayFixtures.require(CSV); ReplayFixtures.require(BIN)
        withTemp { dir ->
            val first = CSV.copyTo(File(dir, "first.csv"))
            val text = String(CSV.readBytes(), Charsets.ISO_8859_1)
            val row = "\"KFZW\",\"0x11c72\","
            assertTrue(text.split("\n").count { it.startsWith(row) } == 1, "the CSV no longer has one KFZW row to change")
            val second = File(dir, "second.csv").also {
                it.writeBytes(text.replace(row, "\"KFZW\",\"0x11c76\",").toByteArray(Charsets.ISO_8859_1))
            }
            val bin1 = BIN.copyTo(File(dir, "first.bin"))
            val bin2 = BIN.copyTo(File(dir, "second.bin"))
            switchWhileParsing(
                parser = WinOlsCsvParser, platform = EcuPlatform.ME7,
                setDefinition = { WinOlsCsvFilePreferences.setFile(it) }, first = first, second = second, bin1 = bin1, bin2 = bin2,
                probeName = "KFZW", firstAddress = KFZW_Z, secondAddress = KFZW_Z_OTHER
            )
        }
    }

    @Test
    fun `a BIN chosen before the new A2L is parsed is not published with the previous A2L's tables`() {
        ReplayFixtures.require(MED9_BIN)
        assertTrue(A2L.isFile, "A2L fixture missing: ${A2L.path}")
        withTemp { dir ->
            val first = A2L.copyTo(File(dir, "first.a2l"))
            val text = String(A2L.readBytes(), Charsets.ISO_8859_1)
            val characteristic = Regex("""(BSGTYP\s+"[^"]*"\s+VALUE\s+)0x1E0110""")
            assertEquals(1, characteristic.findAll(text).count(), "the sample A2L no longer has the BSGTYP block this test changes")
            val second = File(dir, "second.a2l").also {
                it.writeBytes(characteristic.replace(text) { m -> m.groupValues[1] + "0x1E0111" }.toByteArray(Charsets.ISO_8859_1))
            }
            val bin1 = MED9_BIN.copyTo(File(dir, "first.bin"))
            val bin2 = MED9_BIN.copyTo(File(dir, "second.bin"))
            switchWhileParsing(
                parser = A2lCalibrationParser, platform = EcuPlatform.MED9,
                setDefinition = { A2lFilePreferences.setFile(it) }, first = first, second = second, bin1 = bin1, bin2 = bin2,
                probeName = "BSGTYP", firstAddress = BSGTYP, secondAddress = BSGTYP + 1
            )
        }
    }

    /**
     * The shared scenario: [first] and [bin1] shown, then [parser]'s collector is held back (its parse has not
     * finished), the user switches to [second] and [bin2], and for [OBSERVE_MS] no publication of [bin2] may carry
     * the probe table with [firstAddress]. Then the parse finishes and [bin2] is shown with [secondAddress].
     */
    private fun switchWhileParsing(
        parser: Any, platform: EcuPlatform, setDefinition: (File) -> Unit,
        first: File, second: File, bin1: File, bin2: File,
        probeName: String, firstAddress: Int, secondAddress: Int,
    ) {
        ReplayHarness.ensureStarted()
        EcuPlatformPreference.platform = platform
        XdfFilePreferences.clear()
        setDefinition(first)
        BinFilePreferences.setFile(bin1)
        awaitUntil("the first BIN decoded with the first definition") {
            ReplayHarness.mapSource()?.value == bin1 && addressOf(probeName) == firstAddress
        }

        val published = Collections.synchronizedList(mutableListOf<Pair<File, Int?>>())
        val recorder = CoroutineScope(Dispatchers.Unconfined)
        stopCollectors(parser)
        try {
            val source = assertNotNull(ReplayHarness.mapSource(), "BinParser.mapSource")
            recorder.launch {
                // publish sets the list before the source, so each value is read with the list it names.
                source.filterNotNull().collect { file -> published += file to addressOf(probeName) }
            }
            setDefinition(second)
            BinFilePreferences.setFile(bin2)
            Thread.sleep(OBSERVE_MS)
        } finally {
            startCollectors(parser)
            recorder.cancel()
        }
        awaitUntil("the second BIN decoded with the second definition") {
            ReplayHarness.mapSource()?.value == bin2 && addressOf(probeName) == secondAddress
        }
        val ofSecond = published.filter { it.first == bin2 }
        val stale = ofSecond.filter { it.second == firstAddress }
        assertTrue(
            stale.isEmpty(),
            "${stale.size} of ${ofSecond.size} publications of ${bin2.name} held $probeName at 0x${firstAddress.toString(16)}, " +
                "the previous definition's address, instead of the selected file's 0x${secondAddress.toString(16)}"
        )
    }

    // ── helpers ───────────────────────────────────────────────────────────────────────────────────────────────

    private fun addressOf(name: String): Int? =
        BinParser.mapList.value.firstOrNull { it.first.tableName == name }?.first?.zAxis?.address

    /** KFZW z[0][8] as shown, or null when KFZW is not shown. */
    private fun kfzwCell(list: List<Pair<TableDefinition, Map3d>>): Double? =
        list.firstOrNull { it.first.tableName == "KFZW" && it.first.zAxis.address == KFZW_Z }?.second?.zAxis?.get(0)?.get(8)
            ?: list.firstOrNull { it.first.tableName == "KFZW" }?.second?.zAxis?.get(0)?.get(8)

    /** The parser's collectors are its scope's children; the scope itself stays, so `init()` starts them again. */
    private fun stopCollectors(parser: Any) {
        val scope = scopeOf(parser)
        runBlocking { scope.coroutineContext[Job]!!.children.toList().forEach { it.cancelAndJoin() } }
    }

    private fun startCollectors(parser: Any) {
        when (parser) {
            KpHintParser -> KpHintParser.init()
            WinOlsCsvParser -> WinOlsCsvParser.init()
            A2lCalibrationParser -> A2lCalibrationParser.init()
            else -> fail("unknown parser $parser")
        }
    }

    private fun scopeOf(parser: Any): CoroutineScope {
        val field = parser.javaClass.getDeclaredField("scope")
        field.isAccessible = true
        return field.get(parser) as CoroutineScope
    }

    private fun awaitUntil(what: String, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + TIMEOUT_MS
        while (System.currentTimeMillis() < deadline) {
            if (condition()) return
            Thread.sleep(25)
        }
        fail("Timed out waiting for $what")
    }

    private fun withTemp(block: (File) -> Unit) {
        val dir = Files.createTempDirectory("mxt-definition-switch").toFile()
        try { block(dir) } finally { dir.deleteRecursively() }
    }

    /** [xdf] with its first "Ignition angle map" KFZW's z equation (`0.750000 * X`) replaced. */
    private fun xdfWithKfzwEquation(xdf: File, equation: String): ByteArray {
        val text = String(xdf.readBytes(), Charsets.ISO_8859_1)
        val table = text.indexOf("<description>Ignition angle map</description>")
        val z = text.indexOf("<XDFAXIS id=\"z\">", table)
        val at = text.indexOf("<MATH equation=\"0.750000 * X\">", z)
        assertTrue(table > 0 && z > table && at > z, "the XDF no longer has the equation this test changes")
        return text.replaceRange(at, at + "<MATH equation=\"0.750000 * X\">".length, "<MATH equation=\"$equation\">")
            .toByteArray(Charsets.ISO_8859_1)
    }

    /**
     * Writes a copy of [source] whose counted records put every map at [oldAddress] (start and end, eight bytes) at
     * [newAddress] instead: KFZW, whose z is at 0x11C72, then reads 0x11C76. Rebuilt around the same container prefix.
     */
    private fun variantKp(source: File, target: File, oldAddress: Int, newAddress: Int) {
        val raw = source.readBytes()
        val zip = (0 until raw.size - 4).first {
            raw[it] == 0x50.toByte() && raw[it + 1] == 0x4B.toByte() && raw[it + 2] == 3.toByte() && raw[it + 3] == 4.toByte()
        }
        val intern = ZipInputStream(raw.inputStream(zip, raw.size - zip)).use { z ->
            generateSequence { z.nextEntry }.first { it.name == "intern" }.let { z.readBytes() }
        }
        fun le(vararg ints: Int): ByteArray = ByteArray(ints.size * 4) { i -> (ints[i / 4] ushr (8 * (i % 4))).toByte() }
        val length = 192 // 12 x 16 bytes
        val old = le(oldAddress, oldAddress + length)
        val new = le(newAddress, newAddress + length)
        var replaced = 0
        var i = 0
        while (i <= intern.size - old.size) {
            if ((old.indices).all { intern[i + it] == old[it] }) {
                new.copyInto(intern, i); replaced++; i += old.size
            } else i++
        }
        assertTrue(replaced > 0, "the KP no longer has a record at 0x${oldAddress.toString(16)}")
        val out = ByteArrayOutputStream()
        out.write(raw, 0, zip)
        ZipOutputStream(out).use { z -> z.putNextEntry(ZipEntry("intern")); z.write(intern); z.closeEntry() }
        target.writeBytes(out.toByteArray())
    }
}

package replay

import androidx.compose.ui.geometry.Size
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextReplacement
import replay.LoggerInteractions.tableRow
import replay.LoggerInteractions.textsUnderTag
import replay.RevisionLogsInteractions.screenText
import replay.RevisionLogsInteractions.tagExists
import replay.RevisionLogsInteractions.textUnderTag
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.onNodeWithText
import data.model.EcuPlatform
import support.PrivateTestData
import support.RequiresPrivateTestData
import ui.navigation.CarSection
import ui.navigation.NavigationState
import java.io.File
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes
import support.runReplayUiTest

/**
 * RAM sniffer on the ME7 8D0907551M 0002 (551M) image, against the Bosch DAMOS for that same
 * software (`example/me7/damos/C22mb31g.dam`, private fixture; its `C22mb31g.hex` decodes
 * byte-for-byte to the public stock BIN `example/me7/bin/8D0907551M-0002.bin`, so the DAMOS
 * addresses are this BIN's addresses and the DAMOS is an oracle MxT did not compute).
 *
 * The DAMOS matches the BIN (plain reads, little-endian C167, ME7 flash base 0x800000):
 *   `/SPZ, KFMIRL, …, $814BB2`  → file offset 0x14BB2:  `xxd -s 0x14BB2 -l 4` = 10 00 0c 00 = 16 × 12 axis counts
 *   `/SPZ, KFPED,  …, $815DF8`  → file offset 0x15DF8:  `xxd -s 0x15DF8 -l 4` = 10 00 0c 00 = 16 × 12 axis counts
 *   `/SPZ, KFMIOP, …, $816186`  → file offset 0x16186 = the KFMIOP z `mmedaddress` in
 *       example/me7/xdf/8D0907551M-20190711.xdf (16 rows × 11 cols of 16-bit data)
 *   `/SPZ, KFLDRL, …, $81D7AE`  → file offset 0x1D7AE = the KFLDRL z `mmedaddress` in the same XDF
 *
 * Counts (read from the .dam text): 7658 lines start `/UMP,` and 204 lines match `N, /SRC, …`
 * (the header line `/SRC, 204` says the same); no name is in both lists, so 7862 variables.
 *
 * RAM addresses straight from the .dam (UMP: `/UMP, {}, name, {desc}, $addr, …`;
 * SRC: `N, /SRC, name, {desc}, $addr, …`; a 4-digit SRC address is on-chip RAM, C167 0x00xxxx):
 *   line 37296  SRC ub      $380AF3        line 37398  SRC vfzg   $380984
 *   line 49322  UMP pus_w   $382206        line 37220  SRC nmot   $F878   (→ 0x00F878)
 *   line 37244  SRC nmot_w  $F87A (0x00F87A) line 37390 SRC rl_w   $F990   (0x00F990)
 */
@OptIn(ExperimentalTestApi::class)
@RequiresPrivateTestData
class RamSnifferReplayTest : ReplayTestBase() {

    private val temps = mutableListOf<File>()

    private fun tempCopy(source: File, suffix: String): File {
        assertTrue(source.isFile, "Fixture missing: ${source.absolutePath}")
        return File.createTempFile("mxt-w12-", suffix).also { temps += it; source.copyTo(it, overwrite = true) }
    }

    @AfterTest
    fun cleanTemps() { temps.forEach { it.delete() }; temps.clear() }

    private val damosSource get() = PrivateTestData.file("example/me7/damos/C22mb31g.dam")
    private val stockBin = File(PROJECT_ROOT, "example/me7/bin/8D0907551M-0002.bin")
    private val tunedBin = File(PROJECT_ROOT, "example/me7/bin/8D0907551M-0002 (stock MAP 5120).bin")

    /** name → address for every `/UMP,` and `N, /SRC,` line of the .dam, read with our own regexes. */
    private fun damosAddresses(dam: File): Map<String, Long> {
        val ump = Regex("""^/UMP, \{[^}]*\}, (\S+), \{[^}]*\}, \$([0-9A-Fa-f]+),""")
        val src = Regex("""^\d+,\s*/SRC,\s*(\S+),\s*\{[^}]*\},\s*\$([0-9A-Fa-f]+),""")
        val out = linkedMapOf<String, Long>()
        for (line in dam.readText(Charsets.ISO_8859_1).lines()) {
            val m = ump.find(line) ?: src.find(line) ?: continue
            out[m.groupValues[1]] = m.groupValues[2].toLong(16)
        }
        return out
    }

    /** name → address of every entry line written to an `.ecu`. */
    private fun ecuAddresses(ecu: File): Map<String, Long> {
        val line = Regex("""^(\S+)\s*,\s*\{[^}]*\}\s*,\s*0x([0-9A-Fa-f]+)\s*,\s*\d+\s*,""")
        return ecu.readLines(Charsets.ISO_8859_1).mapNotNull { line.find(it) }
            .associate { it.groupValues[1] to it.groupValues[2].toLong(16) }
    }

    private data class EcuLine(val address: Long, val size: Int, val unit: String, val factor: Double, val signed: Int)

    /** The fields of one entry line of a written `.ecu`: `name, {alias}, 0xADDR, size, 0xMASK, {unit}, signed, inverse, factor, offset, {comment}`. */
    private fun ecuLine(ecu: File, name: String): EcuLine {
        val line = Regex(
            """^\Q$name\E\s*,\s*\{[^}]*\}\s*,\s*0x([0-9A-Fa-f]+),\s*(\d+),\s*0x[0-9A-Fa-f]+,\s*\{([^}]*)\}\s*,\s*(\d+),\s*\d+,\s*(\S+),"""
        )
        val m = ecu.readLines(Charsets.ISO_8859_1).firstNotNullOfOrNull { line.find(it) }
            ?: error("No entry for $name in ${ecu.name}")
        return EcuLine(m.groupValues[1].toLong(16), m.groupValues[2].toInt(), m.groupValues[3], m.groupValues[5].toDouble(), m.groupValues[4].toInt())
    }

    private val me7Xdf = File(PROJECT_ROOT, "example/me7/xdf/8D0907551M-20190711.xdf")

    private fun androidx.compose.ui.test.ComposeUiTest.press(tag: String) {
        onNodeWithTag(tag).performClick()
        waitForIdle()
    }

    private fun androidx.compose.ui.test.ComposeUiTest.awaitTag(tag: String, timeoutMs: Long = 30_000L, matches: (String) -> Boolean) {
        try {
            waitUntil(timeoutMillis = timeoutMs) { textUnderTag(tag)?.let(matches) == true }
        } catch (e: Throwable) {
            throw AssertionError("Timed out on $tag, which shows: ${textUnderTag(tag)}\n${screenText()}", e)
        }
    }

    /**
     * A car whose Rev. 0 is [target], with its Logger open on "Find addresses in a BIN": the BIN the page scans is
     * the one on the car.
     */
    private fun sniffing(target: File, chooser: FakeFileChooser, test: androidx.compose.ui.test.SkikoComposeUiTest.() -> Unit) {
        LogsCar.install(EcuPlatform.ME7, target, me7Xdf).use { car ->
            val nav = NavigationState()
            runReplayUiTest(size = Size(1500f, 1300f), testTimeout = 6.minutes) {
                showCarApp(chooser, nav, fixture = car.fixture)
                runOnUiThread { nav.openCarSection(CarSection.Logger) }
                waitForIdle()
                press("logger-edit-signals")
                press("logger-ecu-from-bin")
                test()
            }
        }
    }

    private fun androidx.compose.ui.test.ComposeUiTest.loadReferenceAndBuild() {
        press("sniffer-reference")
        press("sniffer-reference-bin")
        // 7658 UMP + 204 SRC = 7862 variables (see class KDoc); the build takes about a minute.
        awaitTag("sniffer-built", timeoutMs = 150_000) { it.endsWith("signature sets from 7,862 variables") }
        awaitTag("sniffer-found", timeoutMs = 60_000) { it.endsWith(" of 7,862 found") }
    }

    private fun androidx.compose.ui.test.ComposeUiTest.assertResultRow(name: String, address: String) {
        onNodeWithTag("sniffer-filter").performTextReplacement(name)
        waitForIdle()
        assertEquals(listOf(name, address, "100.0 %"), tableRow("sniffer-row-$name").take(3))
    }

    /** Saves what the page keeps and waits for Variables, which lists the new file. */
    private fun androidx.compose.ui.test.ComposeUiTest.saveAndOpenInTheLogger(ecuOut: File) {
        press("sniffer-save")
        awaitTag("logger-variables-count", timeoutMs = 60_000) { !it.startsWith("0 ") }
        assertEquals(ecuOut.name, textsUnderTag("logger-ecu-picker").first())
        onNodeWithTag("logger-variables-filter").performTextReplacement("nmot_w")
        waitForIdle()
        val row = tableRow("logger-variable-nmot_w", tableTag = "logger-variable-rows")
        assertTrue("0x00F87A" in row, "Variables tab row for nmot_w in ${ecuOut.name}: $row")
    }

    @Test
    fun damosWithARawBinBuildsSignaturesAndSniffsTheSameImage() {
        val dam = tempCopy(damosSource, ".dam")
        val bin = tempCopy(stockBin, ".bin")
        sniffing(bin, FakeFileChooser(openAnswers = listOf(dam, bin))) {
            loadReferenceAndBuild()

            // Named variables vs the DAMOS addresses (see class KDoc).
            assertResultRow("ub", "0x380AF3")
            assertResultRow("vfzg", "0x380984")
            assertResultRow("pus_w", "0x382206")
            assertResultRow("nmot", "0x00F878")
            assertResultRow("nmot_w", "0x00F87A")
            assertResultRow("rl_w", "0x00F990")
        }
    }

    @Test
    fun savedEcuOfTheSameImageScanHoldsOnlyDamosAddressesAndOpensInTheLogger() {
        val dam = tempCopy(damosSource, ".dam")
        val bin = tempCopy(stockBin, ".bin")
        val outDir = File.createTempFile("mxt-w12-", "").also { it.delete(); it.mkdirs(); temps += it }
        val ecuOut = File(outDir, "sniffed_551M.ecu")
        sniffing(bin, FakeFileChooser(openAnswers = listOf(dam, bin), saveAnswers = listOf(ecuOut))) {
            loadReferenceAndBuild()

            // Only the results over 90 % confidence, the page's default, are exported.
            press("sniffer-confidence-90")
            saveAndOpenInTheLogger(ecuOut)
            assertTrue(ecuOut.isFile, "The .ecu was not written")
            assertTrue(File(outDir, "sniffed_551M_basic.cfg").isFile, "The _basic.cfg was not written")

            assertWrittenAddressesAreDamos(dam, ecuOut)
            // Width and sign come from the 5th field of the SRC line (1/2 = unsigned byte/word, -1/-2 = signed),
            // the conversion from the REG record the 7th field names. 8-bit vs 16-bit is confirmed by the REG
            // full-scale value: 17.952 V / 255 = 0.0704 (ub), 16383.75 / 65535 = 0.25 (nmot_w); DAMOS names the
            // types too (nmot_ub_q40, nmot_uw_q0p25, nmotd_sb_q10):
            //   13, /SRC, nmot_w, …, $F87A,   2, 169, 2, 2  REG 169 nmot_uw_q0p25 {U/min}  1,0,0,0.25   → 2 bytes unsigned, 0.25
            //   39, /SRC, ub,     …, $380AF3, 1, 296, 2, 3  REG 296 spg_ubatt {V}          1,0,0,0.0704 → 1 byte unsigned, 0.0704
            //   86, /SRC, rl_w,   …, $F990,   2, 270, 2, 2  REG 270 rel_uw_q0p0234 {%}     32,0,0,0.75  → 2 bytes unsigned, 0.75/32
            //   38, /SRC, dns,    …, $380C83, -1, 151, 2, 3 REG 151 nmotd_sb_q10 {U/min}                → 1 byte signed
            assertEquals(EcuLine(0x00F87AL, 2, "U/min", 0.25, 0), ecuLine(ecuOut, "nmot_w"))
            assertEquals(EcuLine(0x380AF3L, 1, "V", 0.0704, 0), ecuLine(ecuOut, "ub"))
            assertEquals(EcuLine(0x00F990L, 2, "%", 0.0234375, 0), ecuLine(ecuOut, "rl_w"))
            val dns = ecuLine(ecuOut, "dns")
            assertEquals(listOf(0x380C83L, 1, "U/min", 1), listOf(dns.address, dns.size, dns.unit, dns.signed))
        }
    }

    /** Every address written to [ecuOut] must be the DAMOS address of that name. */
    private fun assertWrittenAddressesAreDamos(dam: File, ecuOut: File) {
        val expected = damosAddresses(dam)
        val written = ecuAddresses(ecuOut)
        assertTrue(written.size > 500, "Only ${written.size} variables exported")
        val wrong = written.filter { (name, address) -> expected[name] != address }
        assertTrue(
            wrong.isEmpty(),
            "${wrong.size} of ${written.size} exported addresses differ from the DAMOS, e.g. " +
                wrong.entries.take(8).joinToString { (n, a) -> "$n=0x%06X (DAMOS 0x%06X)".format(a, expected[n] ?: -1) }
        )
    }

    /**
     * Targets for the tuned-BIN scan; every one is software 6005.01 like the reference image, and
     * `cmp -l <stock> <target> | wc -l` is the number of bytes the tune changed (map data and some code,
     * so only variables whose signatures it left intact are found and exported):
     *   `8D0907551M-0002 (stock MAP 5120).bin`            448 bytes differ
     *   `8D0907551M-0002 (16Bit KFZW).bin`                 53 bytes differ
     *   `8D0907551M-002_5120-stock_map-nyet.bin`          448 bytes differ
     * The quick scope runs the first, the full scope all three.
     */
    private val tunedTargets get() = listOf(
        "8D0907551M-0002 (stock MAP 5120).bin", "8D0907551M-0002 (16Bit KFZW).bin", "8D0907551M-002_5120-stock_map-nyet.bin"
    ).let { if (BinSweepPairs.full) it else it.take(1) }

    @Test
    fun tunedTargetReportsTheSameDamosAddresses() {
        for (targetName in tunedTargets) {
            val dam = tempCopy(damosSource, ".dam")
            val bin = tempCopy(stockBin, ".bin")
            val tuned = tempCopy(File(PROJECT_ROOT, "example/me7/bin/$targetName"), ".bin")
            val outDir = File.createTempFile("mxt-w12-", "").also { it.delete(); it.mkdirs(); temps += it }
            val ecuOut = File(outDir, "sniffed_tuned.ecu")
            sniffing(tuned, FakeFileChooser(openAnswers = listOf(dam, bin), saveAnswers = listOf(ecuOut))) {
                loadReferenceAndBuild()
                assertEquals("Rev. 0 · ${tuned.nameWithoutExtension}", textsUnderTag("sniffer-target").first())

                assertResultRow("ub", "0x380AF3")
                assertResultRow("nmot_w", "0x00F87A")

                onNodeWithTag("sniffer-filter").performTextReplacement("")
                press("sniffer-confidence-90")
                saveAndOpenInTheLogger(ecuOut)
                assertTrue(File(outDir, "sniffed_tuned_basic.cfg").isFile, "The _basic.cfg was not written for $targetName")
                assertWrittenAddressesAreDamos(dam, ecuOut)
                assertEquals(0x00F87AL, ecuLine(ecuOut, "nmot_w").address, "nmot_w on disk for $targetName")
            }
        }
    }

    @Test
    fun unsupportedReferenceAndEmptyImageShowTheirReason() {
        val dam = tempCopy(damosSource, ".dam")
        val unsupported = File.createTempFile("mxt-w12-", ".txt").also { temps += it; it.writeText("unsupported\n") }
        val bin = tempCopy(stockBin, ".bin")
        val empty = File.createTempFile("mxt-w12-", ".bin").also { temps += it }
        assertEquals(0L, empty.length())
        // The page builds as soon as both files are chosen, so each pick below that completes a pair starts one.
        sniffing(bin, FakeFileChooser(openAnswers = listOf(unsupported, bin, empty, dam, bin))) {
            press("sniffer-reference")
            press("sniffer-reference-bin")
            awaitTag("sniffer-error") { it == "Unsupported reference format: .txt" }

            press("sniffer-reference-bin")   // a zero-byte image
            press("sniffer-reference")       // now the DAMOS
            awaitTag("sniffer-error", timeoutMs = 60_000) { it == "Build failed: Reference ${empty.name} contains no image data" }
            assertTrue(!tagExists("sniffer-built"), "nothing was built from an empty image")
            onNodeWithTag("sniffer-save").assertIsNotEnabled()

            // A refused build must leave the page usable: the user picks the real image and it builds again.
            onNodeWithTag("sniffer-reference-bin").assertIsEnabled()
            press("sniffer-reference-bin")   // now the stock BIN
            awaitTag("sniffer-built", timeoutMs = 150_000) { it.endsWith("signature sets from 7,862 variables") }
            assertTrue(!tagExists("sniffer-error"))
        }
    }

}

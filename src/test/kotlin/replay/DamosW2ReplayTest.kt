package replay

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import data.model.EcuPlatform
import data.parser.bin.BinParser
import data.parser.bin.InlineLayout
import data.parser.xdf.AxisDefinition
import data.parser.xdf.TableDefinition
import data.parser.xdf.XdfParser
import domain.math.map.Map3d
import domain.port.CalibrationMapSlot
import ecu.api.EcuWorkflowDescriptor.CalibrationStepId
import org.junit.jupiter.api.Tag
import replay.AxisRescalerKfzwSession.openRail
import replay.AxisRescalerKfzwSession.tagText
import replay.DamosW2.Claim
import replay.DamosW2.Def
import support.PrivateTestData
import support.RequiresPrivateTestData
import ui.components.LocalFileChooser
import ui.navigation.NavigationState
import ui.screens.axisrescaler.InMemoryClipboard
import java.io.ByteArrayInputStream
import java.io.File
import java.nio.file.Files
import kotlin.math.abs
import kotlin.math.max
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes
import support.runReplayUiTest

/**
 * W2: every map MxT reads from the 551M 0002, against Bosch's DAMOS for that software and the Funktionsrahmen's
 * axis distributions.
 *
 * Each definition and BIN pair is opened from the Configuration screen's file cards (the only seam is the file
 * dialog's answer). KFZW, KFMIOP and KFMIRL are then read cell by cell on their Calibration screens, and every
 * other table of the map list the screens use is compared with the DAMOS layout decoded from the BIN's bytes
 * ([DamosW2]). Any difference that is not listed with its reason in [DamosW2Known] fails, and so does a listed
 * difference that no longer shows. Nothing is written.
 */
@Tag("replay")
@RequiresPrivateTestData
@OptIn(ExperimentalTestApi::class)
class DamosW2ReplayTest : ReplayTestBase() {

    private companion object {
        val WINDOW = Size(1800f, 2000f)
        const val STOCK_BIN = "example/me7/bin/8D0907551M-0002.bin"
        const val ROW_NAME = "config-map-row-name-"

        /** Pull requests: the stock BIN with the 2019 XDF and the 2019 KP, and a tuned BIN. */
        val QUICK = listOf("551M 0002", "551M 0002, 2019 KP", "551M stock MAP 5120")
        val FULL = QUICK + listOf(
            "551M 0002, S4 2017 XDF", "551M 0002, newest 2019 XDF", "551M stock MAP 5120, 2019 KP", "551M nyet 5120"
        )

        /** The calibration screens read cell by cell: step+view, its table's tag prefix, and the profile's choice of map. */
        val SCREENS: List<Triple<Pair<CalibrationStepId, String>, String, CalibrationMapSlot>> = listOf(
            Triple(CalibrationStepId.TORQUE_TIMING to "KFZW", "kfzw-calculated", CalibrationMapSlot.KFZW),
            Triple(CalibrationStepId.TORQUE_TIMING to "KFMIOP", "kfmiop-output", CalibrationMapSlot.KFMIOP),
            Triple(CalibrationStepId.TORQUE_TIMING to "KFMIRL", "kfmirl-calculated", CalibrationMapSlot.KFMIRL)
        )

        fun defOf(pair: BinPair): Def = Def.entries.single { it.file == pair.xdfPath.substringAfterLast('/') }
    }

    private class Run(val damos: DamosW2.Damos, val fr: Map<String, Set<String>>) {
        val used = HashSet<Pair<Def, DamosW2.Known>>()
        val usedFr = HashSet<DamosW2.FrDifference>()
        val defs = HashSet<Def>()
    }

    // One plain test over the pairs in scope (not a factory): scripts/verify-test-catches-bug matches by method name.
    @Test
    fun `every 551M 0002 map matches Bosch's DAMOS and the Funktionsrahmen`() {
        val damos = DamosW2.Damos(PrivateTestData.file(DamosW2.DAMOS_FILE))
        DamosW2.selfCheck(damos, ReplayFixtures.file(STOCK_BIN).readBytes())
        val run = Run(damos, DamosW2.distributionsByMap(PrivateTestData.file(DamosW2.FR_FILE)))

        val labels = if (BinSweepPairs.full) FULL else QUICK
        val pairs = labels.map { label -> BinSweepPairs.all.single { it.label == label } }
        val failures = ArrayList<String>()
        for (pair in pairs) {
            val problems = runCatching { pairSession(run, pair) }
                .getOrElse { listOf("${it.javaClass.simpleName}: ${it.message?.take(1500)}") }
            problems.forEach { println("DAMOS: $pair: DIFFERENCE $it") }
            if (problems.isNotEmpty()) {
                failures += "$pair: ${problems.size} differences, first:\n" + problems.take(12).joinToString("\n") { "  $it" }
            }
        }
        if (failures.isEmpty()) {
            // Only judged once every pair has been read to the end.
            val stale = DamosW2Known.differences.flatMap { k ->
                k.defs.filter { it in run.defs && (it to k) !in run.used }
                    .map { "listed difference no longer shows in ${it.file}: $k" }
            } +
                DamosW2Known.frDifferences.filter { it !in run.usedFr }
                    .map { "listed Funktionsrahmen difference no longer shows: ${it.map} on ${it.distribution}" }
            if (stale.isNotEmpty()) failures += stale.joinToString("\n")
        }
        assertTrue(failures.isEmpty(), failures.joinToString("\n"))
    }

    // DLBTS: "1258, /SPZ, DLBTS, ..., 2, $81C49E", /FKX 8; x REG 238 rel_ub_b127p5 "/REP, 2, 0, 0, 1" (raw / 2),
    // values REG 43 fak_sb_b1 "/REP, 256, 0, 0, 2" (raw / 128).
    // xxd -s 0x1c49e: 08, then x `08 09 0c 0f 13 17 1c 22`, then values `00 fa f8 f6 f3 f1 e9 dc`.
    @Test
    fun `a curve axis MxT gives no points or one point is compared with the DAMOS breakpoints`() {
        val damos = DamosW2.Damos(PrivateTestData.file(DamosW2.DAMOS_FILE))
        val bin = ReplayFixtures.file(STOCK_BIN).readBytes()
        val x = doubleArrayOf(4.0, 4.5, 6.0, 7.5, 9.5, 11.5, 14.0, 17.0)
        val z = listOf(0, -6, -8, -10, -13, -15, -23, -36).map { it / 128.0 }.toDoubleArray()
        fun differences(points: Int): List<Pair<String, String>> {
            val axis = DamosW2.ShownAxis(0x1C49F, points, 1, false, true, false, "%", x.copyOf(points))
            val shown = DamosW2.ShownMap("DLBTS", 0x1C4A7, 1, true, true, 1, 8, "-", listOf(z), axis, null)
            return DamosW2.compare(damos, bin, shown, emptyList()).map { it.check to it.message }
        }
        assertEquals(emptyList(), differences(8), "DLBTS as the DAMOS has it")
        for (points in listOf(0, 1)) {
            assertEquals(listOf("x-count" to "DLBTS (kind 2): x axis has 8 points, MxT shows $points"), differences(points))
        }
    }

    private fun pairSession(run: Run, pair: BinPair): List<String> = ConfigurationW6.withOwnPreferences {
        ReplayFixtures.require(pair.xdf)
        ReplayFixtures.require(pair.bin)
        val dir = Files.createTempDirectory("mxt-damos").toFile()
        val definition = pair.xdf.copyTo(File(dir, pair.xdf.name))
        val bin = pair.bin.copyTo(File(dir, pair.bin.name))
        // MxT's own table names are only used to know when its load has finished.
        val loaded = if (pair.isKp) ConfigurationW6.kpNames(definition).present
        else XdfParser.parseToList(ByteArrayInputStream(definition.readBytes())).second.map { it.tableName }
        ReplayCar.installFixture()
        ReplaySession(dir, definition, bin, loaded, ReplayHarness.DEFAULT_TIMEOUT_MS).use { session ->
            val before = session.bytes()
            val def = defOf(pair)
            run.defs += def
            val problems = ArrayList<String>()
            val chooser = FakeFileChooser(openAnswers = listOf(definition, bin))
            runReplayUiTest(size = WINDOW, testTimeout = 10.minutes) {
                setContent {
                    CompositionLocalProvider(
                        LocalClipboardManager provides InMemoryClipboard(),
                        LocalFileChooser provides chooser
                    ) { MxTAppWithCar(NavigationState()) }
                }
                waitForIdle()
                openFiles(session, definition, bin)
                for ((target, prefix, slot) in SCREENS) {
                    openStep(target.first, target.second)
                    problems += readScreen(run, def, before, prefix, slot, session)
                }
            }
            problems += mapList(run, pair, def, session, before)
            assertContentEquals(before, session.bytes(), "$pair: the BIN is only read")
            problems
        }
    }

    // ── loading, as a user does ───────────────────────────────────────────

    private fun ComposeUiTest.openFiles(session: ReplaySession, definition: File, bin: File) {
        val kp = definition.extension.equals("kp", ignoreCase = true)
        openBlankCar(EcuPlatform.ME7)
        openRail("Setup")
        openCard(if (kp) "kp" else "xdf", definition)
        if (kp) {
            ConfigurationW6.awaitKpDefinitions(definition)
            assertEquals(emptyList(), session.fixture.calibration.state.value.xdfDefinitions, "no XDF is open with the KP")
        } else {
            val names = XdfParser.parseToList(ByteArrayInputStream(definition.readBytes())).second.map { it.tableName }
            await("the app to parse ${definition.name}") {
                session.fixture.calibration.state.value.xdfDefinitions.map { it.tableName } == names
            }
        }
        openCard("bin", bin)
        session.awaitShownMatchesDisk()
        // The ME7 default profile applies itself once both files are in.
        waitUntil("the default profile to assign KFZW, KFMIOP and KFMIRL", 60_000) {
            listOf("KFZW", "KFMIOP", "KFMIRL").all { tagText("$ROW_NAME$it") != "Not found" }
        }
    }

    private fun ComposeUiTest.openCard(kind: String, file: File) {
        onNodeWithTag(setupOpenTag(kind)).performScrollTo().performClick()
        waitForIdle()
        assertEquals(file.name, tagText(setupFileNameTag(kind)), "the $kind card after opening")
    }

    private fun await(what: String, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + ReplayHarness.DEFAULT_TIMEOUT_MS
        while (!condition()) {
            assertTrue(System.currentTimeMillis() < deadline, "timed out waiting for $what")
            Thread.sleep(50)
        }
    }

    // ── the calibration screens ───────────────────────────────────────────

    /** The text of every node of a table whose tag starts with [prefix]. */
    private fun ComposeUiTest.tableTexts(prefix: String): Map<String, String> {
        fun text(n: SemanticsNode): String =
            (listOfNotNull(n.config.getOrNull(SemanticsProperties.Text)?.joinToString(" ") { it.text }) +
                n.children.map(::text)).filter { it.isNotBlank() }.joinToString(" ")
        val found = HashMap<String, String>()
        fun walk(n: SemanticsNode) {
            val tag = n.config.getOrNull(SemanticsProperties.TestTag)
            if (tag != null && tag.startsWith(prefix)) found[tag] = text(n)
            n.children.forEach(::walk)
        }
        walk(onRoot(useUnmergedTree = true).fetchSemanticsNode())
        return found
    }

    /**
     * Every breakpoint and value of the table the screen shows for the profile's map, against the DAMOS (or the
     * listed difference of its definition file). The screens print two decimals.
     */
    private fun ComposeUiTest.readScreen(
        run: Run, def: Def, bin: ByteArray, prefix: String, slot: CalibrationMapSlot, session: ReplaySession
    ): List<String> {
        val (selected, parsed) = session.fixture.findMap(slot) ?: return listOf("$prefix: the profile selected no map")
        val record = DamosW2.named(run.damos, selected.tableName).first()
        val layout = run.damos.layout(record, bin)!!
        val claims = claimsFor(def, selected).map { it.claim }
        val what = "screen $prefix ('${selected.tableName}')"
        if (selected.zAxis.address != layout.zAt) return listOf("$what: values at 0x${layout.zAt.toString(16)} in the DAMOS")
        val factor = claims.filterIsInstance<Claim.ZConv>().singleOrNull()
        val conv = factor?.let { DamosW2.Conv.linear(it.factor, it.offset) } ?: layout.conv
        val texts = tableTexts("$prefix-")
        val problems = ArrayList<String>()
        var wrong = 0
        fun check(tag: String, expected: Double, by: DamosW2.Conv, shown: Double? = texts[tag]?.toDoubleOrNull()) {
            if (shown != null && abs(shown - expected) <= max(by.quantum / 2, 0.005) + 1e-9) return
            if (wrong++ < 3) problems += "$what: $tag: DAMOS $expected, read $shown"
        }
        // All three maps are rpm (DAMOS x) down the rows, load or torque (DAMOS y) across.
        for (r in 0 until layout.nx) for (c in 0 until layout.ny) {
            val at = layout.zAt + (r * layout.ny + c) * layout.width
            val tag = "$prefix-cell-$r-$c"
            val expected = conv.phys(DamosW2.raw(bin, at, layout.width, layout.signed))
            if (slot == CalibrationMapSlot.KFMIRL) {
                check("file KFMIRL[$r,$c]", expected, conv, parsed.zAxis.getOrNull(r)?.getOrNull(c))
                if (texts[tag]?.toDoubleOrNull()?.isFinite() != true) problems += "$what: missing proposed load at $tag"
            } else check(tag, expected, conv)
        }
        for ((id, axis) in listOf('x' to layout.y!!, 'y' to layout.x!!)) {
            if (claims.any { it is Claim.AxisUnread && it.axis == id }) continue
            val claimed = claims.filterIsInstance<Claim.AxisConv>().singleOrNull { it.axis == id }
            val by = claimed?.let { DamosW2.Conv.linear(it.factor, it.offset) } ?: axis.conv
            for (i in 0 until axis.count) check("$prefix-$id-$i", by.phys(axis.raw[i]), by)
        }
        if (wrong > 3) problems += "$what: $wrong cells and breakpoints differ in all"
        println("DAMOS: ${def.file}: $what: ${layout.nx * layout.ny} cells read, $wrong differ")
        return problems
    }

    // ── every other table ─────────────────────────────────────────────────

    private fun copyOf(d: TableDefinition) = "${if (d.zAxis.isSigned) "s" else "u"}${d.zAxis.sizeBits} ${d.zAxis.equation}"

    private fun claimsFor(def: Def, d: TableDefinition) = DamosW2Known.differences.filter {
        def in it.defs && it.table == d.tableName && it.zAt == d.zAxis.address && (it.copy == null || it.copy == copyOf(d))
    }

    private fun axisAt(d: TableDefinition, id: Char): AxisDefinition? = if (id == 'x') d.xAxis else d.yAxis

    private fun shownAxis(d: AxisDefinition, values: Array<Double>) = DamosW2.ShownAxis(
        d.address, d.indexCount, d.sizeBits / 8, d.isSigned, d.lsbFirst, d.isVirtual, d.unit, values.toDoubleArray()
    )

    private fun shownMap(d: TableDefinition, m: Map3d) = DamosW2.ShownMap(
        d.tableName, d.zAxis.address, d.zAxis.sizeBits / 8, d.zAxis.isSigned, d.zAxis.lsbFirst,
        max(d.zAxis.rowCount, 1), max(d.zAxis.columnCount, 1), d.zAxis.unit, m.zAxis.map { it.toDoubleArray() },
        d.xAxis?.let { shownAxis(it, m.xAxis) }, d.yAxis?.let { shownAxis(it, m.yAxis) }
    )

    private fun mapList(run: Run, pair: BinPair, def: Def, session: ReplaySession, bin: ByteArray): List<String> {
        val visible = session.shown
        val visibleDefinitions = session.definitions
        assertEquals(visibleDefinitions.map { it.tableName }, visible.map { it.first.tableName }, "$pair: parsed and shown tables")

        // The car shows one pressure view per table. The DAMOS audit still checks the other
        // equation when the XDF supplies two views of the same stored cells.
        val alternateViews = session.fixture.calibration.state.value.xdfDefinitions.filter { alternate ->
            alternate.tableName in setOf("KFURL", "KFPRG") &&
                visible.any { (definition, _) ->
                    definition.tableName == alternate.tableName && definition.zAxis.address == alternate.zAxis.address
                } &&
                visible.none { (definition, _) ->
                    definition.tableName == alternate.tableName && definition.zAxis.address == alternate.zAxis.address &&
                        definition.zAxis.equation == alternate.zAxis.equation
                }
        }
        val parsed = visibleDefinitions + InlineLayout.onEcuAxes(bin, alternateViews)
        val shown = visible + BinParser.parseToList(ByteArrayInputStream(bin), alternateViews)
        assertEquals(parsed.map { it.tableName }, shown.map { it.first.tableName }, "$pair: include alternate pressure views in the audit")

        val problems = ArrayList<String>()
        val unnamed = ArrayList<String>()
        val strings = ArrayList<String>()
        val patches = ArrayList<String>()
        val known = HashSet<DamosW2.Known>()
        var checked = 0
        for ((index, entry) in shown.withIndex()) {
            val (table, map) = entry
            val records = DamosW2.named(run.damos, table.tableName)
            if (records.isEmpty()) {
                unnamed += table.tableName
                continue
            }
            if (records.first().kind == 12) {
                strings += table.tableName
                continue
            }
            val id = "'${table.tableName}' (z 0x${table.zAxis.address.toString(16)} | ${copyOf(table)})"
            val listed = claimsFor(def, table)
            val notBosch = listed.singleOrNull { it.claim == Claim.NotInDamos }
            if (notBosch != null) {
                patches += table.tableName
                known += notBosch
                continue
            }
            checked++
            val parsedClaims = listed.filter { it.claim is Claim.ParsedAxis }
            val others = listed - parsedClaims.toSet()
            known += others
            DamosW2.compare(run.damos, bin, shownMap(table, map), others.map { it.claim })
                .forEach { problems += "$id [${it.check}] ${it.message}" }

            // Where MxT replaced what the definition says, the definition's own claim must be a listed difference.
            val original = parsed[index]
            if (original != table) {
                if (original.zAxis != table.zAxis) problems += "$id [resolved] MxT moved the values the definition names"
                for (axis in listOf('x', 'y')) {
                    val from = axisAt(original, axis)
                    if (from == axisAt(table, axis)) continue
                    val claim = parsedClaims.singleOrNull {
                        val c = it.claim as Claim.ParsedAxis
                        c.axis == axis && c.at == from?.address
                    }
                    if (claim == null) {
                        problems += "$id [resolved] the definition's $axis axis at 0x${from?.address?.toString(16)} " +
                            "was replaced; not a listed difference"
                    } else known += claim
                }
            }

            // Group curves and maps: the Funktionsrahmen must file the map under the distributions the DAMOS names.
            val record = records.first()
            if (record.kind in listOf(7, 8) && !DamosW2.isAxisTable(table.tableName)) {
                val listedUnder = run.fr[record.name] ?: continue
                for (ref in listOfNotNull(record.x, record.y.takeIf { record.kind == 8 })) {
                    val distribution = run.damos.record(ref.distribution).name
                    if (distribution in listedUnder) continue
                    val difference = DamosW2Known.frDifferences.singleOrNull {
                        it.map == record.name && it.distribution == distribution
                    }
                    if (difference == null || difference.listed != listedUnder) {
                        problems += "$id [funktionsrahmen] DAMOS puts ${record.name} on $distribution; " +
                            "the Funktionsrahmen lists it under $listedUnder"
                    } else run.usedFr += difference
                }
            }
        }
        run.used += known.map { def to it }

        println(
            "DAMOS: $pair: $checked maps checked, ${known.size} known differences, " +
                "${unnamed.size + strings.size + patches.size} skipped"
        )
        println("DAMOS: $pair: skipped, no DAMOS name in the table name: ${unnamed.joinToString("; ")}")
        if (strings.isNotEmpty()) println("DAMOS: $pair: skipped, DAMOS strings (kind 12): ${strings.joinToString("; ")}")
        if (patches.isNotEmpty()) println("DAMOS: $pair: skipped, listed as not Bosch's: ${patches.joinToString("; ")}")
        val units = known.filter { it.claim is Claim.ZUnit || it.claim is Claim.AxisUnit }
        println("DAMOS: $pair: ${units.size} listed unit differences")
        units.sortedBy { it.table }.forEach { println("DAMOS: $pair: unit $it") }
        assertTrue(checked > 250, "$pair: only $checked tables carry a DAMOS name; the map list did not load")
        return problems
    }
}

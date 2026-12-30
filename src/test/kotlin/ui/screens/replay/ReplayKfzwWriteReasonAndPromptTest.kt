package ui.screens.replay

import replay.clickPageWrite
import replay.pageWriteLabel
import replay.pageStatus
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.pressKey
import org.junit.jupiter.api.Tag
import support.Med17RealWiringTestBase
import support.nodeText
import support.textsContaining
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import support.runReplayUiTest

/**
 * Bug #15 / A1 + B3(i) on the 404E KFZW screen, through the app's real wiring.
 *
 * A1: a write the writer refuses must show the writer's actual reason on
 * screen (selectable, persistent), not the bare "Write failed", and must
 * leave the BIN byte-identical.
 *
 * B3(i): a write that changes the KFZW load axis — raw storage 0x9D98D6,
 * which 68 XDF tables reference (grep mmedaddress="0x9D98D6" = 68) — must
 * first list the affected maps; Cancel leaves the BIN unchanged, Confirm
 * writes.
 *
 * Changed for #136 (ME7 KFZWOP/KFZWOP2 shared-axis fix): Confirm's
 * SharedAxisBatch.build resamples every listed map onto the new breakpoints
 * instead of keeping its current values, so the listed sibling's re-parsed z
 * must equal the independent oracle's resample of its stock values.
 */
@OptIn(ExperimentalTestApi::class)
@Tag("replay")
class ReplayKfzwWriteReasonAndPromptTest : Med17RealWiringTestBase() {

    private fun ComposeUiTest.clickWriteKfzw() {
        onNode(hasText("Write KFZW to Rev. 1") and hasClickAction()).performClick()
        waitForIdle()
    }

    private fun assertResampledFromStock(
        def: data.parser.xdf.TableDefinition,
        stock: domain.math.map.Map3d,
        reparsed: domain.math.map.Map3d
    ) {
        val expected = support.SharedAxisResampleOracle.expectedResampledValues(
            stock.xAxis.toDoubleArray(),
            Array(stock.zAxis.size) { r -> stock.zAxis[r].toDoubleArray() },
            reparsed.xAxis.toDoubleArray(),
            // A shared-axis sibling gets no -13.5 ignition floor and holds its edge
            // values past the old range (#136: SharedAxisBatch.build).
            floor = Double.NEGATIVE_INFINITY,
            holdEdges = true
        )
        fun rawStep(axis: data.parser.xdf.AxisDefinition): Double {
            val range = data.writer.BinWriter.encodableRange(axis)!!
            return (range.endInclusive - range.start) / ((1L shl axis.sizeBits) - 1)
        }
        val zStep = rawStep(def.zAxis)
        val axisStep = rawStep(def.xAxis!!)
        for (r in expected.indices) for (c in expected[r].indices) {
            val tol = support.SharedAxisResampleOracle.rowTolerance(
                stock.xAxis.toDoubleArray(), stock.zAxis[r].toDoubleArray(), zStep, axisStep
            )
            assertTrue(
                kotlin.math.abs(expected[r][c] - reparsed.zAxis[r][c]) <= tol,
                "'${def.tableName}' z[$r][$c]: oracle ${expected[r][c]}, re-parsed ${reparsed.zAxis[r][c]}"
            )
        }
    }

    @Test
    fun writerRefusesSharedAxisChangeOutsideFullBatchListingAllSiblings() {
        // Admiral rule: BinWriter itself refuses an axis change on shared
        // storage when the batch does not include every table on that axis.
        val (kfzwDef, kfzwMap) = parsedMap(KFZW_TITLE)!!
        val edited = domain.math.map.Map3d(
            kfzwMap.xAxis.copyOf().also { it[it.lastIndex] = it.last() + 40.0 },
            kfzwMap.yAxis.copyOf(),
            kfzwMap.zAxis
        )
        val preWriteHash = sha256(tempBinFile)
        val e = kotlin.test.assertFailsWith<IllegalArgumentException> {
            fixture.binWriter.writeBatchToFile(tempBinFile, listOf(kfzwDef to edited))
        }
        val message = e.message ?: ""
        // The writer counts maps, not titles: all 68 XDF consumers of 0x9D98D6
        // are parsed (same-title maps are kept as separate maps), so KFZW's
        // axis is shared by 67 other maps; the prompt below lists 65 titles.
        assertTrue(message.contains("shared by 67 other map(s)"), "got: $message")
        assertTrue(
            message.contains("Ignition special valve lift") &&
                message.contains("Ignition closed charge flap"),
            "refusal must name the missing sibling tables; got: ${message.take(400)}"
        )
        assertEquals(preWriteHash, sha256(tempBinFile), "refused write must leave the BIN byte-identical")
    }

    @Test
    fun refusedWriteShowsRealReasonPersistsAndLeavesBinUntouched() {
        val preWriteHash = sha256(tempBinFile)

        runReplayUiTest {
            setFixtureContent { ui.screens.torquetiming.TorqueTimingScreen(navState = null, initialPill = ui.screens.torquetiming.TorqueTimingPill.KFZW) }
            waitForIdle()

            // Edit one KFZW ignition cell to a value the 8-bit signed storage
            // (eq X*0.75, hand max = 127 * 0.75 = 95.25) cannot encode.
            onNodeWithTag("torque-timing-map-plate").performScrollTo()
            val cell = onNodeWithTag("kfzw-calculated-cell-0-0")
            cell.performScrollTo()
            cell.performClick()
            waitForIdle()
            cell.performClick()
            waitForIdle()
            onNode(hasSetTextAction() and androidx.compose.ui.test.isFocused()).performTextReplacement("500")
            onNode(hasSetTextAction() and androidx.compose.ui.test.isFocused()).performKeyInput { pressKey(Key.Enter) }
            waitForIdle()
            mainClock.advanceTimeBy(300)
            waitForIdle()

            clickWriteKfzw()
            onNode(hasText("Yes") and hasClickAction()).performClick()
            waitForIdle()

            // The writer's real reason, not the bare legacy text. Found by
            // text first, so older code fails here and not on a newer tag.
            assertEquals(
                1, textsContaining("outside 8-bit signed range").size,
                "the screen must show the writer's refusal reason, 'outside 8-bit signed range'"
            )
            val text = pageStatus()
            assertTrue(
                text.contains("outside 8-bit signed range") && text.contains("'$KFZW_TITLE'"),
                "status must carry the writer's refusal reason naming the table, got: $text"
            )

            // Persistence: the error must survive the old 3-second auto-reset.
            mainClock.advanceTimeBy(4000)
            waitForIdle()
            assertTrue(
                pageStatus().contains("outside 8-bit signed range"),
                "error status must persist until the next write attempt"
            )
        }

        assertEquals(preWriteHash, sha256(tempBinFile), "a refused write must leave the BIN byte-identical")
    }

    @Test
    fun sharedAxisEditPromptsListsSharersAndCancelLeavesBinUntouched() {
        val preWriteHash = sha256(tempBinFile)
        val kfzwDef = parsedMap(KFZW_TITLE)!!.first
        // A sibling on the same load-axis storage that is NOT being written.
        val siblingTitle = "Ignition special valve lift"
        val (siblingDef, siblingStock) = parsedMap(siblingTitle)!!
        val siblingZLen = siblingDef.zAxis.rowCount * siblingDef.zAxis.columnCount * (siblingDef.zAxis.sizeBits / 8)
        val stockSiblingZ = readBinBytes(stockBinCopy, siblingDef.zAxis.address.toLong(), siblingZLen)
        // #136 (sharers keyed by map, not title): two maps share the title
        // 'Ignition closed charge flap/exh cam control' and both read this load
        // axis. 404E_normal.xdf: z mmedaddress 0x9D4A77 and 0x9D90EE, minus
        // BASEOFFSET 0x980000 = file 0x54A77 and 0x590EE; each x axis links to an
        // '... x rlzwgru_w(%)' view at 0x9D98D6 (16 x 16-bit), KFZW's load axis.
        val flapTitle = "Ignition closed charge flap/exh cam control"
        fun flapMaps(list: List<Pair<data.parser.xdf.TableDefinition, domain.math.map.Map3d>>) =
            list.filter { (def, _) -> def.tableName == flapTitle && def.xAxis?.address == kfzwDef.xAxis!!.address }
        val flapStock = flapMaps(fixture.tables)
        assertEquals(
            listOf(0x54a77, 0x590ee), flapStock.map { it.first.zAxis.address }.sorted(),
            "both same-title '$flapTitle' maps must read KFZW's load axis"
        )
        val stockFlapZ = flapStock.map { (def, _) ->
            val z = def.zAxis
            readBinBytes(stockBinCopy, z.address.toLong(), z.rowCount * z.columnCount * (z.sizeBits / 8))
        }

        runReplayUiTest {
            setFixtureContent { ui.screens.torquetiming.TorqueTimingScreen(navState = null, initialPill = ui.screens.torquetiming.TorqueTimingPill.KFZW) }
            waitForIdle()

            // Edit breakpoint [14] (16-point axis, native 10..260, [14] = 240) to 255. A typed row may not end below
            // the file's top, so the last one stays. 255 (raw 10880, exact) lies inside the old range, three quarters of
            // the way to 260: each sibling's column 14 is re-interpolated past a rounding boundary (#452) and the
            // confirmed batch visibly writes it.
            val cell = onNodeWithTag("kfzw-input-x_cell_0_14")
            cell.performScrollTo()
            cell.performClick(); waitForIdle()
            cell.performClick(); waitForIdle()
            onNode(hasSetTextAction() and androidx.compose.ui.test.isFocused()).performTextReplacement("255")
            onNode(hasSetTextAction() and androidx.compose.ui.test.isFocused()).performKeyInput { pressKey(Key.Enter) }
            waitForIdle()
            mainClock.advanceTimeBy(300)
            waitForIdle()

            assertEquals("Write 88 maps to Rev. 1", pageWriteLabel(), "the typed load row takes every map on the axis along")
            clickPageWrite()
            waitForIdle()

            // The prompt lists the other sharers of the axis storage. Names
            // first, by text, so older code fails here and not on a newer tag.
            for (name in listOf("Ignition special valve lift", "Ignition closed charge flap")) {
                assertTrue(
                    textsContaining(name).isNotEmpty(),
                    "before writing, the prompt must list '$name', which reads the axis being changed"
                )
            }
            onNodeWithTag("shared-axis-warning").assertExists()
            val warning = nodeText("shared-axis-warning")
            val count = Regex("by (\\d+) other").find(warning)?.groupValues?.get(1)?.toInt() ?: 0
            // 68 XDF consumer maps link their load axis to storage 0x9D98D6
            // (the 68 "x rlzwgru_w(%)" tables are axis-definition views and
            // excluded). Changed for #136: same-title maps are kept as separate
            // maps, so all 68 are parsed (KFZW plus 67 siblings), but two titles
            // name two maps each and the prompt counts titles: 65.
            assertEquals(65, count, "expected exactly 65 affected maps, prompt said: $warning")
            val list = nodeText("shared-axis-affected-list")
            assertTrue(
                list.contains("Ignition special valve lift") &&
                    list.contains("Ignition closed charge flap"),
                "affected list must name known sharers of 0x9D98D6; got: ${list.take(300)}"
            )
            // Admiral ruling (#136): the user must see every map Confirm rewrites, so
            // a title that names more than one map is listed once per map, as title
            // plus z address, sorted by z; a title naming one map stays as it is.
            val listed = list.split("•").map { it.trim() }.filter { it.isNotEmpty() }
            val flapEntries = listed.filter { it == flapTitle || it.startsWith("$flapTitle (z ") }
            assertEquals(
                listOf("$flapTitle (z 0x54a77)", "$flapTitle (z 0x590ee)"), flapEntries,
                "'$flapTitle' names two maps, so it is listed once per map and never bare"
            )
            assertTrue(siblingTitle in listed, "a title naming one map stays as it is; got: ${listed.take(10)}")

            // Cancel: BIN untouched.
            onNodeWithText("No").performClick()
            waitForIdle()
        }
        assertEquals(preWriteHash, sha256(tempBinFile), "cancelling the shared-axis prompt must not write")

        runReplayUiTest {
            setFixtureContent { ui.screens.torquetiming.TorqueTimingScreen(navState = null, initialPill = ui.screens.torquetiming.TorqueTimingPill.KFZW) }
            waitForIdle()
            val cell = onNodeWithTag("kfzw-input-x_cell_0_14")
            cell.performScrollTo()
            cell.performClick(); waitForIdle()
            cell.performClick(); waitForIdle()
            onNode(hasSetTextAction() and androidx.compose.ui.test.isFocused()).performTextReplacement("255")
            onNode(hasSetTextAction() and androidx.compose.ui.test.isFocused()).performKeyInput { pressKey(Key.Enter) }
            waitForIdle()
            mainClock.advanceTimeBy(300)
            waitForIdle()

            assertEquals("Write 88 maps to Rev. 1", pageWriteLabel(), "the typed load row takes every map on the axis along")
            clickPageWrite()
            waitForIdle()
            onNodeWithText("Write anyway").performClick()
            waitForIdle()
            assertTrue(
                pageStatus().contains("Written successfully"),
                "confirming the prompt must write"
            )
        }
        assertTrue(sha256(tempBinFile) != preWriteHash, "confirmed write must change the BIN")

        // On disk: the shared load axis (16 x 16-bit LE, eq X*0.0234375) holds
        // the typed 255 % -> raw 255 / 0.0234375 = 10880, below the old top.
        val axis = java.nio.ByteBuffer.wrap(readBinBytes(tempBinFile, kfzwDef.xAxis!!.address.toLong(), 16 * 2))
            .order(java.nio.ByteOrder.LITTLE_ENDIAN)
        assertEquals(10880, (0 until 16).map { java.lang.Short.toUnsignedInt(axis.short) }[14])
        // The listed sibling's z bytes are rewritten (resampled; #136) ...
        assertTrue(
            !stockSiblingZ.contentEquals(readBinBytes(tempBinFile, siblingDef.zAxis.address.toLong(), siblingZLen)),
            "a confirmed batch resamples every listed map's z"
        )
        // ... and the app's own re-parse reads the oracle's resample of its stock
        // values onto the new breakpoints (within one raw step of its z equation).
        val reparsed = awaitParsedMap(siblingTitle) { it.xAxis.isNotEmpty() && kotlin.math.abs(it.xAxis[14] - 255.0) < 1e-9 }
        assertResampledFromStock(siblingDef, siblingStock, reparsed)
        // Both same-title flap maps were in the confirmed batch: each one's z bytes
        // are rewritten and its re-parse reads the oracle's resample of its stock.
        flapStock.forEachIndexed { i, (def, _) ->
            val z = def.zAxis
            assertTrue(
                !stockFlapZ[i].contentEquals(
                    readBinBytes(tempBinFile, z.address.toLong(), z.rowCount * z.columnCount * (z.sizeBits / 8))
                ),
                "'$flapTitle' z@0x${z.address.toString(16)} must be rewritten by the confirmed batch"
            )
        }
        val reparsedFlaps = flapMaps(
            awaitMapList { list ->
                flapMaps(list).let { maps ->
                    maps.size == 2 && maps.all { kotlin.math.abs(it.second.xAxis[14] - 255.0) < 1e-9 }
                }
            }
        )
        for ((def, stock) in flapStock) {
            val reparsedFlap = reparsedFlaps.single { it.first.zAxis.address == def.zAxis.address }.second
            assertResampledFromStock(def, stock, reparsedFlap)
        }
        assertEquals(255.0, awaitParsedMap(KFZW_TITLE) { it.xAxis.isNotEmpty() && it.xAxis[14] == 255.0 }.xAxis[14])
    }
}

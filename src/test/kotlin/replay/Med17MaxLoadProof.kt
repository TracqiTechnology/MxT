package replay

import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.text.AnnotatedString
import replay.TunerSession404e.fieldText
import java.util.Locale
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** A target on a whole MDNORM count, derived from the definition and the bytes of this revision. */
internal fun med17MaxLoadTarget(xdf: RawXdf, torque: RawXdf.Table, before: ByteArray, ratio: Double): Double {
    val normalization = xdf.med17TorqueTable("MDNORM").z
    val fileNm = normalization.values(before).single().single()
    val step = normalization.oneCount(before)
    val next = floor(fileNm * ratio / step + 0.5) * step
    val load = torque.otherAxis(before)
    // Use one representable load count below the ratio's exact endpoint, so the peak that is
    // already at 100% stays inside its encoding even when the new load has to be rounded.
    return load.values(before).flatten().last() * next / fileNm - load.oneCount(before)
}

internal fun RawXdf.med17TorqueTable(symbol: String): RawXdf.Table {
    val token = Regex("""(?<!\w)${Regex.escape(symbol)}(?!\w)""", RegexOption.IGNORE_CASE)
    return tables.filter { token.containsMatchIn(it.name) || token.containsMatchIn(it.description) }
        .maxBy { it.z.rows * it.z.cols }
}

internal fun RawXdf.med17TorqueFollowers(): List<RawXdf.Table> {
    val names = Regex(
        """(?<!\w)(?:MDNORM|Mo[FX]_trqNorm_C|AccPed_trqEng\w*_MAP|AccPed_tqEngDO_MAP|KLMDMXNMOT\w*|KFMDMAXNMOT\w*|KFMDRLMXNMOT)(?!\w)""",
        RegexOption.IGNORE_CASE,
    )
    return tables.filter { names.containsMatchIn(it.name) || names.containsMatchIn(it.description) }.distinctBy { it.z.address }
}

/** ECU pedal/limit lookup over the stored inverse, independent of the simulator. */
internal class Med17RawTorqueRequest(raw: RawXdf, private val image: ByteArray) {
    private val optimum = raw.med17TorqueTable("KFMIOP")
    private val inverse = raw.med17TorqueTable("KFMIRL")
    private val pedal = raw.med17TorqueTable("AccPed_trqEng1_MAP")
    private val normalization = raw.med17TorqueTable("MDNORM").z.values(image).single().single()
    private val indexed = raw.tables.firstOrNull { it.description.startsWith("KLMDMXNMOT ") || it.name == "KLMDMXNMOT" }
    private val gearLimit = raw.tables.firstOrNull { it.description.startsWith("KFMDRLMXNMOT ") || it.name == "KFMDRLMXNMOT" }
    private val temperatureLimit = raw.tables.firstOrNull { it.description.startsWith("KFRLXTSRN ") || it.name == "KFRLXTSRN" }
    val maximum = optimum.otherAxis(image).values(image).flatten().last()
    val maximumTorque = inverse.otherAxis(image).values(image).flatten().last()

    fun limitAt(rpm: Double, gear: Int): Double = minOf(
        indexed?.let { t ->
            val axis = t.speedAxis(image).values(image).flatten()
            val values = t.z.values(image).flatten()
            axis.zip(values).interpolateAt(rpm).takeIf { it in 15.0..120.0 }
        } ?: maximumTorque,
        gearLimit?.at(image, gear.toDouble(), rpm)?.takeIf { it in 15.0..120.0 } ?: maximumTorque,
    )

    fun at(rpm: Double, gear: Int): Double {
        val fullPedal = pedal.otherAxis(image).values(image).flatten().last()
        val demanded = pedal.at(image, fullPedal, rpm) / normalization * 100.0
        return inverse.at(image, minOf(demanded, limitAt(rpm, gear)), rpm)
    }

    fun simulatorLimitAt(rpm: Double, gear: Int, intakeTemperature: Double?): Double {
        val temperature = intakeTemperature?.let { temperatureLimit?.at(image, it, rpm) }?.takeIf { it in 40.0..450.0 }
        return minOf(inverse.at(image, limitAt(rpm, gear), rpm), temperature ?: Double.POSITIVE_INFINITY)
    }
}

private fun List<Pair<Double, Double>>.interpolateAt(value: Double): Double {
    val lower = indexOfLast { it.first <= value }.coerceIn(0, lastIndex - 1)
    val (start, low) = this[lower]
    val (end, high) = this[lower + 1]
    return low + (high - low) * ((value - start) / (end - start)).coerceIn(0.0, 1.0)
}

/** Read the written torque and its mandatory followers independently of the desktop parser. */
internal fun RawXdf.assertMed17MaxLoadWrite(before: ByteArray, after: ByteArray, target: Double) {
    val iop = med17TorqueTable("KFMIOP")
    val irl = med17TorqueTable("KFMIRL")
    val load = iop.otherAxis(before)
    val fileLoad = load.values(before).flatten().last()
    val storedLoad = load.values(after).flatten().last()
    assertTrue(abs(target - storedLoad) <= load.oneCount(before) * 0.51, "stored Max Load")
    assertTrue(storedLoad != fileLoad, "the load axis moved")

    val scalars = listOf("MDNORM", "MoF_trqNorm_C", "MoX_trqNorm_C").map { med17TorqueTable(it).z }
    val mdnorm = scalars.first()
    val step = scalars.maxOf { it.oneCount(before) }
    val fileNm = mdnorm.values(before).single().single()
    val newNm = floor((fileNm * storedLoad / fileLoad) / step + 0.5) * step
    for ((index, scalar) in scalars.withIndex()) {
        assertTrue(abs(newNm - scalar.values(after).single().single()) < 1e-6, "stored normalization copy $index")
    }

    val fileRow = load.values(before).flatten()
    val storedRow = load.values(after).flatten()
    val requestedRow = fileRow.map { point ->
        fileRow.first() + (point - fileRow.first()) * (storedLoad - fileRow.first()) / (fileLoad - fileRow.first())
    }
    val speeds = iop.speedAxis(after).values(after).flatten()
    val count = iop.z.oneCount(before)
    for (column in requestedRow.indices) {
        assertTrue(abs(requestedRow[column] - storedRow[column]) <= load.oneCount(before) * 0.51, "load axis column $column")
        val loadScale = if (fileRow[column] == 0.0) 1.0 else requestedRow[column] / fileRow[column]
        for ((row, rpm) in speeds.withIndex()) {
            val original = iop.at(before, fileRow[column], rpm)
            val torque = minOf(iop.z.largest(), original * loadScale * fileNm / newNm)
            assertTrue(abs(torque - iop.at(after, storedRow[column], rpm)) <= count * 0.51 + 1e-6, "torque at row $row, column $column")
        }
    }

    val written = SweepOracles.nonChecksumChangedOffsets(before, after)
    val followers = med17TorqueFollowers()
    val limitSymbol = Regex("""\b(?:KLMDMXNMOT(?:VS)?|KFMDMAXNMOT(?:S|VS|VSS)|KFMDRLMXNMOT)\b""")
    val limits = followers.filter { limitSymbol.containsMatchIn(it.name) || limitSymbol.containsMatchIn(it.description) }
    val topTorque = irl.otherAxis(after).values(after).flatten().last()
    val writtenLimits = limits.mapIndexedNotNull { index, limit ->
        val cells = limit.z
        val source = cells.values(before).flatten()
        val result = cells.values(after).flatten()
        val step = cells.oneCount(before)
        val zero = cells.value(0.0)
        val storedFloor = cells.value(ceil((topTorque - zero) / step - 1e-8))
        for (cell in source.indices) {
            val expected = if (source[cell] < topTorque - 1e-9) storedFloor else source[cell]
            assertTrue(abs(result[cell] - expected) <= step * 1e-5, "torque limit $index, cell $cell")
        }
        cells.bytes?.takeIf { source.any { it < topTorque - 1e-9 } }
    }
    val regions = (listOf(iop, irl) + (followers - limits.toSet()))
        .flatMap { listOfNotNull(it.x?.bytes, it.y?.bytes, it.z.bytes) }
    val allowed = regions + writtenLimits
    assertTrue(written.isNotEmpty())
    assertEquals(emptyList(), written.filter { byte -> allowed.none { byte in it } }.take(8), "bytes outside the torque batch")
}

/** Exercise Max Load independently of the optional axis and monitor followers in other replay steps. */
@OptIn(ExperimentalTestApi::class)
internal fun ComposeUiTest.typeMed17MaxLoad(
    target: Double,
    ignition: Boolean = false,
    monitor: Boolean = false,
) {
    onNode(hasTestTag("med17-max-load"))
        .performSemanticsAction(SemanticsActions.SetText) {
            check(it(AnnotatedString(target.toString())))
        }
    for ((tag, checked) in listOf("med17-ignition-axis-tick" to ignition, "med17-monitor-tick" to monitor)) {
        val nodes = onAllNodes(hasTestTag(tag)).fetchSemanticsNodes()
        if (nodes.size != 1) continue
        val on = nodes.single().config[SemanticsProperties.ToggleableState] ==
            ToggleableState.On
        if (on != checked) onNode(hasTestTag(tag)).performSemanticsAction(
            SemanticsActions.OnClick,
        ) { check(it()) }
    }
}

@OptIn(ExperimentalTestApi::class)
internal fun ComposeUiTest.confirmMed17TorqueWrite(raw: RawXdf, target: Double, bin: () -> ByteArray) {
    val before = bin()
    onNodeWithTag("write-confirm-yes").performClick()
    waitForIdle()
    assertTrue(pageStatus().contains("Written successfully"), "the Max Load write succeeded")
    raw.assertMed17MaxLoadWrite(before, bin(), target)
}

@OptIn(ExperimentalTestApi::class)
internal fun ComposeUiTest.assertMed17MaxLoadShown(iop: RawXdf.Table, bin: ByteArray) {
    val file = iop.otherAxis(bin).values(bin).flatten().last()
    assertTrue(abs(file - fieldText("med17-max-load").toDouble()) <= 0.0051, "Max Load shown from the draft")
}

internal data class TorqueBoundaryCell(val row: Int, val column: Int, val description: String)

internal data class TorqueBoundary(val target: Double, val cells: List<TorqueBoundaryCell>)

/** Find a stored load count that puts the peak the requested number of torque counts past the limit. */
internal fun RawXdf.med17TorqueBoundary(before: ByteArray, peakCounts: ClosedFloatingPointRange<Double>): TorqueBoundary {
    val torque = med17TorqueTable("KFMIOP")
    val normalization = med17TorqueTable("MDNORM").z
    val fileNm = normalization.values(before).single().single()
    val step = normalization.oneCount(before)
    val load = torque.otherAxis(before)
    val fileLoads = load.values(before).flatten()
    val fileTop = fileLoads.last()
    val loadCount = load.oneCount(before)
    val values = torque.z.values(before)
    val max = torque.z.largest()
    val count = torque.z.oneCount(before)
    val speeds = torque.speedAxis(before).values(before).flatten()
    val candidates = ceil(fileTop * 1.02 / loadCount).toInt()..floor(fileTop * 1.45 / loadCount).toInt()
    for (rawTop in candidates) {
        val target = load.value(rawTop.toDouble())
        val newNm = floor(fileNm * target / fileTop / step + 0.5) * step
        val newRow = fileLoads.map { fileLoads.first() + (it - fileLoads.first()) * (target - fileLoads.first()) / (fileTop - fileLoads.first()) }
        val scale = fileLoads.indices.map { if (fileLoads[it] == 0.0) 1.0 else newRow[it] / fileLoads[it] }
        val preview = values.map { row -> row.mapIndexed { column, value -> value * scale[column] * fileNm / newNm } }
        val overflow = (preview.maxOf { it.max() } - max) / count
        if (overflow <= 1e-6 || overflow !in peakCounts) continue
        val cells = preview.flatMapIndexed { row, valuesAtSpeed ->
            valuesAtSpeed.mapIndexedNotNull { column, value ->
                if (value <= max + 1e-9) null else TorqueBoundaryCell(row, column,
                    String.format(Locale.ROOT, "(%.0f rpm, %.1f %% load) = %.3f %%", speeds[row], newRow[column], value),
                )
            }
        }
        if (cells.isNotEmpty()) return TorqueBoundary(target, cells)
    }
    error("No encodable Max Load gives a KFMIOP peak in $peakCounts counts above the torque maximum")
}

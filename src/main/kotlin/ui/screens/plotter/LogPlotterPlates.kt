package ui.screens.plotter
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowDropDown
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import data.project.Car
import data.project.revLabel
import di.rememberLogPlotterViewModel
import domain.model.logplotter.*
import domain.model.optimizer.PullSegmenter.PullQuality
import ui.components.InteractiveMultiPaneChart
import ui.components.KnockRailSample
import ui.components.LocalFileChooser
import ui.components.PaneKeySpec
import ui.components.PlotBand
import ui.components.PlotPaneSpec
import ui.components.PlotTrace
import ui.components.tq.Kicker
import ui.components.tq.Plate
import ui.components.tq.PlateVariant
import ui.theme.TqColors
import ui.theme.TqFonts
import ui.theme.TqTheme
import java.util.Locale
import kotlin.math.abs

// ─────────────────────────────────────────────────────────────────────────────
// Compact Chamfered Summary Plates (PlotterPulls.dc.html & PlotterSets.dc.html)
// ─────────────────────────────────────────────────────────────────────────────

@Composable
internal fun SinglePullSummaryPlate(
    pull: PlotterWotPull,
    knockCylCount: Int,
    profile: VehicleDynoProfile,
    etRanges: List<EtRangeSpec>,
    units: PlotterUnits,
    channelPalette: List<Color>,
    tq: TqColors,
) {
    val isImp = units == PlotterUnits.IMPERIAL
    val showCrank = profile.showCrankEstimate
    val primaryPwrRaw = if (showCrank) pull.dyno.peakCrankHp else pull.dyno.peakWhp
    val primaryPwr = if (isImp) primaryPwrRaw else primaryPwrRaw * VehicleDynoProfile.HP_TO_KW
    val primaryPwrUnit = if (showCrank) units.crankPowerLabel.lowercase(Locale.ROOT) else units.wheelPowerLabel.lowercase(Locale.ROOT)

    val primaryTq = if (isImp) {
        if (showCrank) pull.dyno.peakCrankTqLbFt else pull.dyno.peakWtqLbFt
    } else {
        if (showCrank) pull.dyno.peakCrankTqNm else pull.dyno.peakWtqNm
    }
    val primaryTqUnit = units.torqueLabel.lowercase(Locale.ROOT)

    val otherPwrRaw = if (showCrank) pull.dyno.peakWhp else pull.dyno.peakCrankHp
    val otherPwr = if (isImp) otherPwrRaw else otherPwrRaw * VehicleDynoProfile.HP_TO_KW
    val otherTitle = if (showCrank) "At the wheels" else "Crank est."
    val otherUnit = if (showCrank) units.wheelPowerLabel.lowercase(Locale.ROOT) else units.crankPowerLabel.lowercase(Locale.ROOT)

    val saeTag = when {
        profile.correctionStandard == DynoCorrectionStandard.UNCORRECTED -> null
        pull.dyno.correctionApplied -> "${profile.correctionStandard.label} ${fmt2(pull.dyno.correctionFactor)}×"
        else -> "${profile.correctionStandard.label} skipped"
    }
    val peakPsi = pull.metrics.peakBoostPsi
    val peakMbar = pull.metrics.peakBoostMbar
    val boostVal = when {
        isImp && peakPsi != null -> fmt1(peakPsi) to "psi"
        !isImp && peakMbar != null -> fmt0(peakMbar) to "mbar"
        else -> "—" to ""
    }
    val knockVal = pull.metrics.maxKnockRetardDeg
    val knockDisp = when {
        knockVal == null -> "—"
        knockVal < 0.05 -> "0.0°"
        else -> "${fmt1(knockVal)}°"
    }
    val knockSub = when {
        knockVal == null -> "No knock ch"
        knockVal < 0.05 -> "Clean"
        knockCylCount > 0 -> "$knockCylCount ${if (knockCylCount == 1) "cyl" else "cyls"}"
        else -> "Active"
    }
    val knockDotColor = when {
        knockVal == null -> null
        knockVal < 0.05 -> tq.lime
        knockVal < 3.0 -> tq.amber
        else -> tq.coral
    }
    val measuredEts = etRanges.mapNotNull { spec ->
        pull.metrics.customEtsSec[spec.id]?.let { spec to it }
    }

    Plate(
        variant = PlateVariant.Normal,
        contentPadding = PaddingValues(0.dp),
        modifier = Modifier.fillMaxWidth().testTag("plotter-kpi-strip"),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().height(IntrinsicSize.Min),
            verticalAlignment = Alignment.Top,
        ) {
            // Col 1: Peak power
            KpiPlateCell(
                kicker = "Peak power",
                value = fmt1(primaryPwr),
                unit = primaryPwrUnit,
                sub = buildString {
                    append("@ ${fmtComma(pull.dyno.peakWhpRpm)} rpm")
                    if (saeTag != null) append(" · $saeTag")
                },
                swatchColor = channelPalette[0],
                swatchDashed = false,
                dotColor = null,
                showLeftBorder = false,
                tq = tq,
                modifier = Modifier.weight(1f).fillMaxHeight().testTag("plotter-kpi-power"),
            )
            // Col 2: Peak torque
            KpiPlateCell(
                kicker = "Peak torque",
                value = fmt1(primaryTq),
                unit = primaryTqUnit,
                sub = "@ ${fmtComma(pull.dyno.peakWtqRpm)} rpm",
                swatchColor = channelPalette[1],
                swatchDashed = true,
                dotColor = null,
                showLeftBorder = true,
                tq = tq,
                modifier = Modifier.weight(1f).fillMaxHeight(),
            )
            // Col 3: Crank est. / At the wheels
            KpiPlateCell(
                kicker = otherTitle,
                value = fmt0(otherPwr),
                unit = otherUnit,
                sub = buildString {
                    append("${fmt0(profile.drivetrainLossPct)}% loss")
                    pull.dyno.peakAirflowHp?.let { af ->
                        val afDisp = if (isImp) af else af * VehicleDynoProfile.HP_TO_KW
                        append(" · MAF ${fmt0(afDisp)}")
                    }
                },
                swatchColor = null,
                swatchDashed = false,
                dotColor = null,
                showLeftBorder = true,
                tq = tq,
                modifier = Modifier.weight(1f).fillMaxHeight(),
            )
            // Col 4: Peak boost
            KpiPlateCell(
                kicker = "Peak boost",
                value = boostVal.first,
                unit = boostVal.second,
                sub = "${ordinalGear(pull.gear)} gear",
                swatchColor = channelPalette[0],
                swatchDashed = false,
                dotColor = null,
                showLeftBorder = true,
                tq = tq,
                modifier = Modifier.weight(0.95f).fillMaxHeight(),
            )
            // Col 5: Knock retard
            KpiPlateCell(
                kicker = "Knock retard",
                value = knockDisp,
                unit = "",
                sub = knockSub,
                swatchColor = tq.coral,
                swatchDashed = false,
                dotColor = knockDotColor,
                showLeftBorder = true,
                tq = tq,
                modifier = Modifier.weight(0.95f).fillMaxHeight(),
            )
            // Col 6: Times (stacked custom ET readouts)
            Column(
                modifier = Modifier
                    .weight(1.45f)
                    .fillMaxHeight()
                    .drawBehind {
                        drawLine(tq.line, Offset(0f, 0f), Offset(0f, size.height), strokeWidth = 1f)
                    }
                    .padding(horizontal = 14.dp, vertical = 9.dp)
                    .testTag("plotter-et-results-bar"),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Kicker("Times")
                if (measuredEts.isEmpty()) {
                    Text("No ET window crossed", fontSize = 11.5.sp, color = tq.text3)
                } else {
                    measuredEts.forEach { (spec, sec) ->
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                text = spec.label.substringBefore(" ("),
                                fontSize = 11.5.sp,
                                fontFamily = TqFonts.Mono,
                                color = tq.text2,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Text(
                                text = "${fmt2(sec)} s",
                                fontSize = 11.5.sp,
                                fontFamily = TqFonts.Mono,
                                fontWeight = FontWeight.SemiBold,
                                color = tq.text,
                                maxLines = 1,
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun KpiPlateCell(
    kicker: String,
    value: String,
    unit: String,
    sub: String,
    swatchColor: Color?,
    swatchDashed: Boolean,
    dotColor: Color?,
    showLeftBorder: Boolean,
    tq: TqColors,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier
            .then(
                if (showLeftBorder) {
                    Modifier.drawBehind {
                        drawLine(tq.line, Offset(0f, 0f), Offset(0f, size.height), strokeWidth = 1f)
                    }
                } else Modifier
            )
            .padding(horizontal = 11.dp, vertical = 9.dp),
        verticalArrangement = Arrangement.spacedBy(3.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
            if (swatchColor != null) {
                Canvas(modifier = Modifier.width(12.dp).height(8.dp)) {
                    val y = size.height / 2f
                    drawLine(
                        color = swatchColor,
                        start = Offset(0f, y),
                        end = Offset(size.width, y),
                        strokeWidth = 2.dp.toPx(),
                        pathEffect = if (swatchDashed) PathEffect.dashPathEffect(floatArrayOf(5f, 3f)) else null,
                    )
                }
            }
            Text(
                text = kicker.uppercase(Locale.ROOT),
                fontSize = 9.5.sp,
                fontFamily = TqFonts.Mono,
                fontWeight = FontWeight.Bold,
                letterSpacing = 1.1.sp,
                color = tq.text3,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Row(verticalAlignment = Alignment.Bottom, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
            Text(
                text = value,
                fontFamily = TqFonts.Display,
                fontWeight = FontWeight.Bold,
                fontSize = 20.sp,
                lineHeight = 22.sp,
                color = tq.text,
                maxLines = 1,
            )
            if (unit.isNotBlank()) {
                Text(
                    text = unit,
                    fontFamily = TqFonts.Mono,
                    fontSize = 11.5.sp,
                    color = tq.text3,
                    maxLines = 1,
                    modifier = Modifier.padding(bottom = 1.dp),
                )
            }
        }
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            if (dotColor != null) {
                Box(Modifier.size(6.dp).clip(CircleShape).background(dotColor))
            }
            Text(
                text = sub,
                fontSize = 11.5.sp,
                color = tq.text2,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
internal fun MultiPullComparisonPlate(
    pulls: List<PlotterWotPull>,
    etRanges: List<EtRangeSpec>,
    showCrank: Boolean,
    units: PlotterUnits,
    entityPalette: List<Color>,
    tq: TqColors,
) {
    val isImp = units == PlotterUnits.IMPERIAL
    val base = pulls.first()
    val pwrUnit = if (showCrank) units.crankPowerLabel.lowercase(Locale.ROOT) else units.wheelPowerLabel.lowercase(Locale.ROOT)
    val tqUnit = units.torqueLabel.lowercase(Locale.ROOT)
    val boostUnit = if (isImp) "psi" else "mbar"
    val firstEtSpec = etRanges.firstOrNull { spec -> pulls.any { it.metrics.customEtsSec[spec.id] != null } }

    Plate(
        variant = PlateVariant.Normal,
        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
        modifier = Modifier.fillMaxWidth().testTag("plotter-comparison-table"),
    ) {
        // Header
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 6.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            TableHeaderCell("PULL (${pulls.size})", TextAlign.Start, tq, Modifier.weight(1.9f))
            TableHeaderCell("POWER $pwrUnit", TextAlign.End, tq, Modifier.weight(1.0f))
            TableHeaderCell("TORQUE $tqUnit", TextAlign.End, tq, Modifier.weight(1.0f))
            TableHeaderCell("Δ POWER", TextAlign.End, tq, Modifier.weight(0.95f))
            TableHeaderCell("BOOST $boostUnit", TextAlign.End, tq, Modifier.weight(0.85f))
            if (firstEtSpec != null) {
                TableHeaderCell("${firstEtSpec.label.substringBefore(" (")} s", TextAlign.End, tq, Modifier.weight(1.0f))
            }
            TableHeaderCell("KNOCK", TextAlign.End, tq, Modifier.weight(0.65f))
        }

        pulls.forEachIndexed { idx, p ->
            val col = entityPalette[idx % entityPalette.size]
            val pwrRaw = if (showCrank) p.dyno.peakCrankHp else p.dyno.peakWhp
            val baseRaw = if (showCrank) base.dyno.peakCrankHp else base.dyno.peakWhp
            val pwr = if (isImp) pwrRaw else pwrRaw * VehicleDynoProfile.HP_TO_KW
            val deltaPwr = if (idx == 0) null else (if (isImp) (pwrRaw - baseRaw) else (pwrRaw - baseRaw) * VehicleDynoProfile.HP_TO_KW)
            val tqVal = if (isImp) {
                if (showCrank) p.dyno.peakCrankTqLbFt else p.dyno.peakWtqLbFt
            } else {
                if (showCrank) p.dyno.peakCrankTqNm else p.dyno.peakWtqNm
            }
            val rowPeakPsi = p.metrics.peakBoostPsi
            val rowPeakMbar = p.metrics.peakBoostMbar
            val boostStr = when {
                isImp && rowPeakPsi != null -> fmt1(rowPeakPsi)
                !isImp && rowPeakMbar != null -> fmt0(rowPeakMbar)
                else -> "—"
            }
            val knockStr = p.metrics.maxKnockRetardDeg?.let { if (it < 0.05) "0.0°" else "${fmt1(it)}°" } ?: "—"

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .drawBehind { drawLine(tq.rowLine, Offset(0f, 0f), Offset(size.width, 0f), strokeWidth = 1f) }
                    .padding(horizontal = 6.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Row(
                    modifier = Modifier.weight(1.9f),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Box(Modifier.size(9.dp).background(col))
                    Text(
                        text = "${p.runSide ?: ((p.revision?.let { "${revLabel(it)} · " } ?: "") + "Pull ${p.pullNumber}")} · ${ordinalGear(p.gear)}",
                        fontSize = 12.sp,
                        fontFamily = TqFonts.Mono,
                        fontWeight = FontWeight.SemiBold,
                        color = tq.text,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                TableMonoCell(fmt1(pwr), tq.text, TextAlign.End, Modifier.weight(1.0f))
                TableMonoCell(fmt1(tqVal), tq.text, TextAlign.End, Modifier.weight(1.0f))
                TableMonoCell(
                    text = if (deltaPwr == null) "Baseline" else "${if (deltaPwr >= 0) "+" else ""}${fmt1(deltaPwr)}",
                    color = when {
                        deltaPwr == null -> tq.text3
                        deltaPwr >= 0 -> tq.lime
                        else -> tq.coral
                    },
                    align = TextAlign.End,
                    modifier = Modifier.weight(0.95f),
                )
                TableMonoCell(boostStr, tq.text, TextAlign.End, Modifier.weight(0.85f))
                if (firstEtSpec != null) {
                    val v = p.metrics.customEtsSec[firstEtSpec.id]
                    TableMonoCell(v?.let { fmt2(it) } ?: "—", tq.text, TextAlign.End, Modifier.weight(1.0f))
                }
                TableMonoCell(
                    text = knockStr,
                    color = if ((p.metrics.maxKnockRetardDeg ?: 0.0) >= 3.0) tq.coral else tq.text2,
                    align = TextAlign.End,
                    modifier = Modifier.weight(0.65f),
                )
            }
        }
    }
}

@Composable
internal fun AggregateComparisonPlate(
    cohorts: List<AggregatedCohortResult>,
    deltas: List<CohortDeltaSummary>,
    etRanges: List<EtRangeSpec>,
    profile: VehicleDynoProfile,
    units: PlotterUnits,
    entityPalette: List<Color>,
    tq: TqColors,
) {
    val isImp = units == PlotterUnits.IMPERIAL
    val showCrank = profile.showCrankEstimate
    val pScale = if (isImp) 1.0 else VehicleDynoProfile.HP_TO_KW
    val pwrUnit = if (showCrank) units.crankPowerLabel.lowercase(Locale.ROOT) else units.wheelPowerLabel.lowercase(Locale.ROOT)
    val tqUnit = units.torqueLabel.lowercase(Locale.ROOT)
    val deltasById = remember(deltas) { deltas.associateBy { it.compareCohortId } }
    val primaryEtSpec = etRanges.firstOrNull { spec -> cohorts.any { it.etStats[spec.id] != null } }

    Plate(
        variant = PlateVariant.Normal,
        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
        modifier = Modifier.fillMaxWidth().testTag("plotter-aggregate-table"),
    ) {
        // Header row matching PlotterSets.dc.html
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 6.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            TableHeaderCell("SET", TextAlign.Start, tq, Modifier.weight(1.55f))
            TableHeaderCell("POWER $pwrUnit", TextAlign.End, tq, Modifier.weight(1.0f))
            TableHeaderCell("TORQUE $tqUnit", TextAlign.End, tq, Modifier.weight(1.0f))
            TableHeaderCell("Δ POWER", TextAlign.End, tq, Modifier.weight(1.5f))
            if (primaryEtSpec != null) {
                TableHeaderCell("${primaryEtSpec.label.substringBefore(" (")} s", TextAlign.End, tq, Modifier.weight(1.0f))
                TableHeaderCell("Δ TIME", TextAlign.End, tq, Modifier.weight(1.5f))
            }
        }

        cohorts.forEachIndexed { idx, cohort ->
            val color = entityPalette[cohort.colorIndex % entityPalette.size]
            val pwrStats = if (showCrank) cohort.peakCrankHp else cohort.peakWhp
            val tqStats = if (isImp) {
                if (showCrank) cohort.peakCrankTqLbFt else cohort.peakWtqLbFt
            } else {
                if (showCrank) cohort.peakCrankTqNm else cohort.peakWtqNm
            }
            val delta = deltasById[cohort.cohortId]
            val pwrDelta = delta?.let { d ->
                (if (showCrank) d.peakCrankHpMeanDelta else d.peakWhpMeanDelta)?.times(pScale)
            }
            val saeSub = when {
                profile.correctionStandard == DynoCorrectionStandard.UNCORRECTED -> "${cohort.pullCount} pulls"
                else -> "${cohort.pullCount} pulls · SAE data ${cohort.saeAppliedCount}/${cohort.pullCount}"
            }

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .drawBehind { drawLine(tq.rowLine, Offset(0f, 0f), Offset(size.width, 0f), strokeWidth = 1f) }
                    .padding(horizontal = 6.dp, vertical = 7.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                // Set name + swatch + pulls/SAE sub
                Column(modifier = Modifier.weight(1.55f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Box(Modifier.size(10.dp).background(color))
                        Text(
                            text = cohort.name,
                            fontSize = 13.5.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = tq.text,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    Text(
                        text = saeSub,
                        fontSize = 11.sp,
                        color = if (profile.correctionStandard != DynoCorrectionStandard.UNCORRECTED && cohort.saeSkippedMissingDataCount > 0) tq.amber else tq.text3,
                        modifier = Modifier.padding(start = 18.dp),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }

                // Power mean ± σ
                Column(modifier = Modifier.weight(1.0f), horizontalAlignment = Alignment.End) {
                    Text(
                        text = pwrStats?.let { fmt1(it.mean * pScale) } ?: "—",
                        fontSize = 12.5.sp,
                        fontFamily = TqFonts.Mono,
                        fontWeight = FontWeight.Medium,
                        color = tq.text,
                    )
                    Text(
                        text = pwrStats?.let { "±${fmt1(it.stdDev * pScale)}" } ?: "",
                        fontSize = 11.sp,
                        color = tq.text3,
                    )
                }

                // Torque mean ± σ
                Column(modifier = Modifier.weight(1.0f), horizontalAlignment = Alignment.End) {
                    Text(
                        text = tqStats?.let { fmt1(it.mean) } ?: "—",
                        fontSize = 12.5.sp,
                        fontFamily = TqFonts.Mono,
                        fontWeight = FontWeight.Medium,
                        color = tq.text,
                    )
                    Text(
                        text = tqStats?.let { "±${fmt1(it.stdDev)}" } ?: "",
                        fontSize = 11.sp,
                        color = tq.text3,
                    )
                }

                // Δ power + Welch p-value
                Column(modifier = Modifier.weight(1.5f), horizontalAlignment = Alignment.End) {
                    if (idx == 0) {
                        Text("Baseline", fontSize = 12.5.sp, fontFamily = TqFonts.Mono, color = tq.text3)
                        Text(" ", fontSize = 11.sp)
                    } else if (pwrDelta != null) {
                        val sign = if (pwrDelta >= 0) "+" else ""
                        Text(
                            text = "$sign${fmt1(pwrDelta)} $pwrUnit",
                            fontSize = 12.5.sp,
                            fontFamily = TqFonts.Mono,
                            fontWeight = FontWeight.SemiBold,
                            color = if (pwrDelta >= 0.0) tq.lime else tq.coral,
                        )
                        val pStr = delta?.whpWelchPValue?.let { p ->
                            when {
                                p < 0.001 -> "p < 0.001 · significant"
                                p < 0.05 -> "p = ${fmt3(p)} · significant"
                                else -> "p = ${fmt2(p)} · not significant"
                            }
                        } ?: ""
                        Text(pStr, fontSize = 11.sp, color = tq.text3, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    } else {
                        Text("—", fontSize = 12.5.sp, fontFamily = TqFonts.Mono, color = tq.text3)
                    }
                }

                // Primary ET + Δ time
                if (primaryEtSpec != null) {
                    val st = cohort.etStats[primaryEtSpec.id]
                    val etD = delta?.etDeltas?.get(primaryEtSpec.id)
                    Column(modifier = Modifier.weight(1.0f), horizontalAlignment = Alignment.End) {
                        Text(
                            text = st?.let { fmt2(it.mean) } ?: "—",
                            fontSize = 12.5.sp,
                            fontFamily = TqFonts.Mono,
                            fontWeight = FontWeight.Medium,
                            color = tq.text,
                        )
                        Text(
                            text = st?.let { "±${fmt2(it.stdDev)}" } ?: "",
                            fontSize = 11.sp,
                            color = tq.text3,
                        )
                    }
                    Column(modifier = Modifier.weight(1.5f), horizontalAlignment = Alignment.End) {
                        if (idx == 0) {
                            Text("Baseline", fontSize = 12.5.sp, fontFamily = TqFonts.Mono, color = tq.text3)
                            Text(" ", fontSize = 11.sp)
                        } else if (etD != null) {
                            val faster = etD.deltaSec < 0.0
                            val sign = if (etD.deltaSec >= 0) "+" else ""
                            Text(
                                text = "$sign${fmt2(etD.deltaSec)} s ${if (faster) "faster" else "slower"}",
                                fontSize = 12.5.sp,
                                fontFamily = TqFonts.Mono,
                                fontWeight = FontWeight.SemiBold,
                                color = if (faster) tq.lime else tq.coral,
                            )
                            val pStr = etD.welchPValue?.let { p ->
                                when {
                                    p < 0.001 -> "p < 0.001 · significant"
                                    p < 0.05 -> "p = ${fmt3(p)} · significant"
                                    else -> "p = ${fmt2(p)} · not significant"
                                }
                            } ?: ""
                            Text(pStr, fontSize = 11.sp, color = tq.text3, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        } else {
                            Text("—", fontSize = 12.5.sp, fontFamily = TqFonts.Mono, color = tq.text3)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun TableHeaderCell(text: String, align: TextAlign, tq: TqColors, modifier: Modifier) {
    Text(
        text = text.uppercase(Locale.ROOT),
        fontSize = 10.sp,
        fontFamily = TqFonts.Mono,
        fontWeight = FontWeight.Bold,
        letterSpacing = 1.4.sp,
        color = tq.text3,
        textAlign = align,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
        modifier = modifier,
    )
}

@Composable
private fun TableMonoCell(text: String, color: Color, align: TextAlign, modifier: Modifier) {
    Text(
        text = text,
        fontSize = 12.sp,
        fontFamily = TqFonts.Mono,
        fontWeight = FontWeight.Medium,
        color = color,
        textAlign = align,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
        modifier = modifier,
    )
}

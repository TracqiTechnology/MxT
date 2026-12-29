package ui.screens.plotter

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowDropDown
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import data.logs.RevisionLogStore
import data.logs.StoredLog
import data.project.Car
import domain.model.logplotter.*
import domain.model.optimizer.PullSegmenter.PullQuality
import ui.components.parseDecimalOrNull
import ui.components.tq.Kicker
import ui.components.tq.Plate
import ui.components.tq.PlateVariant
import ui.theme.TqColors
import ui.theme.TqFonts
import ui.theme.TqTheme
import java.io.File
import java.text.NumberFormat
import java.util.Locale

// ─────────────────────────────────────────────────────────────────────────────
// Right-Side 380dp Dyno Setup Slide-Over Drawer (PlotterSetup.dc.html)
// ─────────────────────────────────────────────────────────────────────────────

@Composable
internal fun BoxScope.DynoSetupDrawer(
    profile: VehicleDynoProfile,
    /** A change being typed or dragged; [onProfileSettled] says it is finished. */
    onProfileChange: (VehicleDynoProfile) -> Unit,
    onProfileSettled: () -> Unit,
    onPresetChosen: (VehicleDynoProfile) -> Unit,
    units: PlotterUnits,
    onUnitsChange: (PlotterUnits) -> Unit,
    etRanges: List<EtRangeSpec>,
    onAddEtRange: (EtRangeSpec) -> Unit,
    onRemoveEtRange: (String) -> Unit,
    pullFilter: PullFilterConfig,
    onPullFilterChange: (PullFilterConfig) -> Unit,
    onDismiss: () -> Unit,
) {
    val tq = TqTheme.colors
    val isImp = units == PlotterUnits.IMPERIAL
    var gearsExpanded by remember { mutableStateOf(false) }
    var addingEt by remember { mutableStateOf(false) }
    var presetMenuOpen by remember { mutableStateOf(false) }
    val focus = LocalFocusManager.current
    val settled by rememberUpdatedState(onProfileSettled)
    // Closing the drawer finishes whatever is still being typed.
    DisposableEffect(Unit) { onDispose { settled() } }

    /** A click is a finished change, and leaves whatever field was being typed in. */
    fun choose(next: VehicleDynoProfile) {
        focus.clearFocus()
        onProfileChange(next)
        onProfileSettled()
    }

    // Click-outside subtle scrim
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black.copy(alpha = 0.22f))
            .clickable(onClick = onDismiss),
    )

    Box(
        modifier = Modifier
            .align(Alignment.CenterEnd)
            .padding(top = 14.dp, bottom = 14.dp, end = 20.dp)
            .width(380.dp)
            .fillMaxHeight()
            .shadow(28.dp, RoundedCornerShape(14.dp))
            .pointerInput(Unit) {
                awaitPointerEventScope {
                    while (true) {
                        val event = awaitPointerEvent()
                        event.changes.forEach { it.consume() }
                    }
                }
            }
            .testTag("plotter-setup-drawer"),
    ) {
        Plate(
            variant = PlateVariant.Highlighted,
            contentPadding = PaddingValues(0.dp),
            modifier = Modifier.fillMaxSize(),
        ) {
            // Drawer Header
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .drawBehind {
                        drawLine(tq.line, Offset(0f, size.height - 0.5f), Offset(size.width, size.height - 0.5f), strokeWidth = 1f)
                    }
                    .padding(start = 20.dp, end = 18.dp, top = 14.dp, bottom = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "Dyno setup",
                        fontFamily = TqFonts.Display,
                        fontWeight = FontWeight.SemiBold,
                        fontSize = 18.sp,
                        color = tq.text,
                    )
                    Text(
                        text = "Saved with this car",
                        fontSize = 12.sp,
                        color = tq.text3,
                    )
                }
                Box(
                    modifier = Modifier
                        .height(36.dp)
                        .clip(RoundedCornerShape(999.dp))
                        .border(1.dp, tq.outlineBorder, RoundedCornerShape(999.dp))
                        .clickable(onClick = onDismiss)
                        .padding(horizontal = 16.dp)
                        .testTag("plotter-setup-done"),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = "DONE",
                        fontSize = 11.5.sp,
                        fontFamily = TqFonts.Mono,
                        fontWeight = FontWeight.Bold,
                        letterSpacing = 1.3.sp,
                        color = tq.text,
                    )
                }
            }

            // Drawer Scrollable Form Body
            Column(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 20.dp, vertical = 14.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                // ── READOUT ──────────────────────────────────────────────
                Kicker("Readout")

                SetupFormRow("Power at", tq) {
                    PlotterSegmentedPill(
                        options = listOf(false, true),
                        selected = profile.showCrankEstimate,
                        label = { if (it) "Crank" else "Wheel" },
                        testTagFor = { if (it) "plotter-basis-crank" else "plotter-basis-wheel" },
                        onSelect = { choose(profile.copy(showCrankEstimate = it)) },
                        tq = tq,
                    )
                }

                SetupFormRow("Drivetrain loss", tq) {
                    PillNumericField(
                        value = fmt0(profile.drivetrainLossPct),
                        suffix = "%",
                        testTag = "plotter-drivetrain-loss",
                        tq = tq,
                        commitUnreadable = true,
                        onEditingDone = onProfileSettled,
                        onCommit = { v -> onProfileChange(profile.copy(drivetrainLossPct = v)) },
                    )
                }

                SetupFormRow("Correction", tq) {
                    PlotterSegmentedPill(
                        options = listOf(
                            DynoCorrectionStandard.UNCORRECTED,
                            DynoCorrectionStandard.SAE_J1349,
                            DynoCorrectionStandard.STD_J607,
                        ),
                        selected = profile.correctionStandard,
                        label = {
                            when (it) {
                                DynoCorrectionStandard.UNCORRECTED -> "Off"
                                DynoCorrectionStandard.SAE_J1349 -> "SAE"
                                DynoCorrectionStandard.STD_J607 -> "STD"
                            }
                        },
                        testTagFor = { "plotter-corr-${it.name}" },
                        onSelect = { choose(profile.copy(correctionStandard = it)) },
                        tq = tq,
                    )
                }

                SetupFormRow("Units", tq) {
                    PlotterSegmentedPill(
                        options = listOf(PlotterUnits.IMPERIAL, PlotterUnits.METRIC),
                        selected = units,
                        label = { if (it == PlotterUnits.IMPERIAL) "Imperial" else "Metric" },
                        testTagFor = { if (it == PlotterUnits.IMPERIAL) "plotter-units-imperial" else "plotter-units-metric" },
                        onSelect = { focus.clearFocus(); onUnitsChange(it) },
                        tq = tq,
                    )
                }

                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 4.dp)
                        .clickable { choose(profile.copy(requireLoggedDataForSae = !profile.requireLoggedDataForSae)) }
                        .testTag("plotter-sae-require-logged"),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Checkbox(
                        checked = profile.requireLoggedDataForSae,
                        onCheckedChange = { choose(profile.copy(requireLoggedDataForSae = it)) },
                        colors = CheckboxDefaults.colors(checkedColor = tq.violet, checkmarkColor = tq.onAccent),
                        modifier = Modifier.size(16.dp),
                    )
                    Text("Only apply SAE when log carries baro data", fontSize = 12.sp, color = tq.text2)
                }

                if (profile.correctionStandard != DynoCorrectionStandard.UNCORRECTED || !profile.requireLoggedDataForSae) {
                    val tempDisp = if (isImp) profile.ambientTempC * 9.0 / 5.0 + 32.0 else profile.ambientTempC
                    SetupFormRow("Fallback temp", tq) {
                        PillNumericField(
                            value = fmt0(tempDisp),
                            suffix = units.tempLabel,
                            testTag = "plotter-fallback-temp",
                            tq = tq,
                            commitUnreadable = true,
                            onEditingDone = onProfileSettled,
                            onCommit = { v ->
                                onProfileChange(profile.copy(ambientTempC = if (isImp) (v - 32.0) * 5.0 / 9.0 else v))
                            },
                        )
                    }
                    SetupFormRow("Fallback baro", tq) {
                        PillNumericField(
                            value = fmt0(profile.baroMbar),
                            suffix = "mbar",
                            testTag = "plotter-fallback-baro",
                            tq = tq,
                            commitUnreadable = true,
                            onEditingDone = onProfileSettled,
                            onCommit = { v -> onProfileChange(profile.copy(baroMbar = v)) },
                        )
                    }
                }

                // ── VEHICLE ──────────────────────────────────────────────
                DrawerSectionKicker("Vehicle", tq)

                SetupFormRow("Preset", tq) {
                    Box(modifier = Modifier.fillMaxWidth()) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(36.dp)
                                .clip(RoundedCornerShape(999.dp))
                                .border(1.dp, tq.outlineBorder, RoundedCornerShape(999.dp))
                                .clickable { presetMenuOpen = true }
                                .padding(horizontal = 14.dp)
                                .testTag("plotter-vehicle-preset"),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Text(
                                text = profile.name,
                                fontSize = 13.sp,
                                color = tq.text,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f),
                            )
                            Icon(Icons.Default.ArrowDropDown, contentDescription = "Preset", tint = tq.text2, modifier = Modifier.size(16.dp))
                        }
                        DropdownMenu(expanded = presetMenuOpen, onDismissRequest = { presetMenuOpen = false }) {
                            VehicleDynoProfile.ALL_PRESETS.forEach { preset ->
                                DropdownMenuItem(
                                    text = { Text(preset.name, fontSize = 12.5.sp) },
                                    onClick = {
                                        focus.clearFocus()
                                        onPresetChosen(
                                            preset.copy(
                                                correctionStandard = profile.correctionStandard,
                                                speedSource = profile.speedSource,
                                                smoothingLevel = profile.smoothingLevel,
                                                showCrankEstimate = profile.showCrankEstimate,
                                                requireLoggedDataForSae = profile.requireLoggedDataForSae,
                                                useLoggedAtmosphere = profile.useLoggedAtmosphere,
                                            )
                                        )
                                        presetMenuOpen = false
                                    },
                                )
                            }
                        }
                    }
                }

                val curbDisp = if (isImp) profile.curbWeightLb else profile.curbWeightKg
                val occDisp = if (isImp) profile.occupantCargoLb else profile.occupantCargoKg
                val areaDisp = if (isImp) profile.frontalAreaM2 * VehicleDynoProfile.M2_TO_FT2 else profile.frontalAreaM2

                SetupFormRow("Curb weight", tq) {
                    PillNumericField(
                        value = fmt0(curbDisp),
                        suffix = units.weightLabel,
                        testTag = "plotter-curb-weight",
                        tq = tq,
                        commitUnreadable = true,
                        onEditingDone = onProfileSettled,
                        onCommit = { v ->
                            onProfileChange(profile.copy(curbWeightKg = if (isImp) v * VehicleDynoProfile.LB_TO_KG else v))
                        },
                    )
                }

                SetupFormRow("Driver and fuel", tq) {
                    PillNumericField(
                        value = fmt0(occDisp),
                        suffix = units.weightLabel,
                        testTag = "plotter-driver-weight",
                        tq = tq,
                        commitUnreadable = true,
                        onEditingDone = onProfileSettled,
                        onCommit = { v ->
                            onProfileChange(profile.copy(occupantCargoKg = if (isImp) v * VehicleDynoProfile.LB_TO_KG else v))
                        },
                    )
                }

                SetupFormRow("Drag Cd", tq) {
                    PillNumericField(
                        value = fmt2(profile.dragCoefficientCd),
                        suffix = "",
                        testTag = "plotter-drag-cd",
                        tq = tq,
                        commitUnreadable = true,
                        onEditingDone = onProfileSettled,
                        onCommit = { v -> onProfileChange(profile.copy(dragCoefficientCd = v)) },
                    )
                }

                SetupFormRow("Frontal area", tq) {
                    PillNumericField(
                        value = fmt1(areaDisp),
                        suffix = if (isImp) "ft²" else "m²",
                        testTag = "plotter-frontal-area",
                        tq = tq,
                        commitUnreadable = true,
                        onEditingDone = onProfileSettled,
                        onCommit = { v ->
                            onProfileChange(profile.copy(frontalAreaM2 = if (isImp) v * VehicleDynoProfile.FT2_TO_M2 else v))
                        },
                    )
                }

                SetupFormRow("Rolling Crr", tq) {
                    PillNumericField(
                        value = fmt3(profile.rollingResistanceCrr),
                        suffix = "",
                        testTag = "plotter-rolling-crr",
                        tq = tq,
                        commitUnreadable = true,
                        onEditingDone = onProfileSettled,
                        onCommit = { v -> onProfileChange(profile.copy(rollingResistanceCrr = v)) },
                    )
                }

                SetupFormRow("Road grade", tq) {
                    PillNumericField(
                        value = fmt1(profile.roadGradePct),
                        suffix = "%",
                        testTag = "plotter-road-grade",
                        tq = tq,
                        commitUnreadable = true,
                        onEditingDone = onProfileSettled,
                        onCommit = { v -> onProfileChange(profile.copy(roadGradePct = v)) },
                    )
                }

                // ── TYRES AND GEARING ────────────────────────────────────
                DrawerSectionKicker("Tyres and gearing", tq)

                var tireText by remember { mutableStateOf<String?>(null) }
                SetupFormRow("Tyre", tq) {
                    Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                        PillTextInput(
                            value = tireText ?: profile.tireSizeSpec,
                            onValueChange = { raw ->
                                tireText = raw
                                val mm = VehicleDynoProfile.parseTireDiameterMm(raw) ?: Double.NaN
                                onProfileChange(profile.copy(tireSizeSpec = raw.trim(), tireDiameterMm = mm))
                            },
                            onEditingDone = { tireText = null; onProfileSettled() },
                            testTag = "plotter-tire-size",
                            tq = tq,
                        )
                        Text(
                            text = "OD ${fmt1(profile.tireDiameterMm / 25.4)} in (${fmt0(profile.tireDiameterMm)} mm)",
                            fontSize = 10.5.sp,
                            fontFamily = TqFonts.Mono,
                            color = tq.text3,
                            modifier = Modifier.padding(start = 12.dp),
                        )
                    }
                }

                SetupFormRow("Speed from", tq) {
                    PlotterSegmentedPill(
                        options = listOf(
                            DynoSpeedSource.AUTO_GEAR_OR_VSS,
                            DynoSpeedSource.RPM_AND_GEARING,
                            DynoSpeedSource.LOGGED_SPEED,
                        ),
                        selected = profile.speedSource,
                        label = {
                            when (it) {
                                DynoSpeedSource.AUTO_GEAR_OR_VSS -> "Auto"
                                DynoSpeedSource.RPM_AND_GEARING -> "Gears"
                                DynoSpeedSource.LOGGED_SPEED -> "VSS"
                            }
                        },
                        testTagFor = { "plotter-speed-${it.name}" },
                        onSelect = { choose(profile.copy(speedSource = it)) },
                        tq = tq,
                    )
                }

                val gearCount = maxOf(6, profile.gearRatios.keys.maxOrNull() ?: 6)
                SetupFormRow("Gear ratios", tq) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text("$gearCount gears and final drive", fontSize = 13.sp, color = tq.text)
                        AmberLink(
                            label = if (gearsExpanded) "Done" else "Edit",
                            testTag = "plotter-gears-edit",
                            onClick = { focus.clearFocus(); onProfileSettled(); gearsExpanded = !gearsExpanded },
                            tq = tq,
                        )
                    }
                }

                if (gearsExpanded) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .background(tq.ink.copy(alpha = 0.025f))
                            .border(1.dp, tq.line)
                            .padding(10.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            CompactLabeledPillNumber(
                                label = if (profile.secondaryFinalDriveRatio != null) "FD1" else "Final drive",
                                value = fmt3(profile.finalDriveRatio),
                                testTag = "plotter-final-drive",
                                modifier = Modifier.weight(1f),
                                tq = tq,
                                onEditingDone = onProfileSettled,
                                onCommit = { v -> onProfileChange(profile.copy(finalDriveRatio = v)) },
                            )
                            profile.secondaryFinalDriveRatio?.let { fd2 ->
                                CompactLabeledPillNumber(
                                    label = "FD2",
                                    value = fmt3(fd2),
                                    testTag = "plotter-final-drive-2",
                                    modifier = Modifier.weight(1f),
                                    tq = tq,
                                    onEditingDone = onProfileSettled,
                                    onCommit = { v -> onProfileChange(profile.copy(secondaryFinalDriveRatio = v)) },
                                )
                            }
                            CompactLabeledPillNumber(
                                label = "Default G",
                                value = profile.defaultGear.toString(),
                                testTag = "plotter-default-gear",
                                modifier = Modifier.width(74.dp),
                                tq = tq,
                                onEditingDone = onProfileSettled,
                                // Gear 0 has no ratio, so a number that is no gear is refused.
                                onCommit = { v -> onProfileChange(profile.copy(defaultGear = if (v % 1.0 == 0.0) v.toInt() else 0)) },
                            )
                        }

                        (1..gearCount).toList().chunked(3).forEach { rowGears ->
                            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                rowGears.forEach { g ->
                                    CompactLabeledPillNumber(
                                        label = "G$g",
                                        value = fmt3(profile.gearRatios[g] ?: 1.0),
                                        testTag = "plotter-gear-ratio-$g",
                                        modifier = Modifier.weight(1f),
                                        tq = tq,
                                        onEditingDone = onProfileSettled,
                                        onCommit = { v -> onProfileChange(profile.copy(gearRatios = profile.gearRatios + (g to v))) },
                                    )
                                }
                            }
                        }

                        profile.totalRatioForGear(profile.defaultGear)?.let { total ->
                            Text(
                                text = "G${profile.defaultGear} overall ratio: ${fmt3(profile.gearRatios[profile.defaultGear] ?: 1.0)} × ${fmt3(profile.finalDriveForGear(profile.defaultGear))} = ${fmt3(total)}:1",
                                fontSize = 10.5.sp,
                                fontFamily = TqFonts.Mono,
                                color = tq.text3,
                            )
                        }
                    }
                }

                // ── SMOOTHING ────────────────────────────────────────────
                DrawerSectionKicker("Smoothing", tq)
                Row(
                    modifier = Modifier.fillMaxWidth().heightIn(min = 42.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Row(modifier = Modifier.width(118.dp), horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text("Strength", fontSize = 13.sp, color = tq.text2)
                        Text(
                            text = profile.smoothingLevel.toString(),
                            fontSize = 13.sp,
                            fontFamily = TqFonts.Mono,
                            fontWeight = FontWeight.SemiBold,
                            color = tq.text,
                        )
                    }
                    Slider(
                        value = profile.smoothingLevel.toFloat(),
                        onValueChange = { onProfileChange(profile.copy(smoothingLevel = it.toInt().coerceIn(0, 7))) },
                        onValueChangeFinished = onProfileSettled,
                        valueRange = 0f..7f,
                        steps = 6,
                        colors = SliderDefaults.colors(
                            thumbColor = tq.violet,
                            activeTrackColor = tq.violet,
                            inactiveTrackColor = tq.line,
                        ),
                        modifier = Modifier.weight(1f).testTag("plotter-smoothing-slider"),
                    )
                }

                // ── TIMES (Custom ET Ranges) ─────────────────────────────
                DrawerSectionKicker("Times", tq)
                Column(modifier = Modifier.fillMaxWidth()) {
                    etRanges.forEach { spec ->
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = 38.dp)
                                .drawBehind {
                                    drawLine(tq.rowLine, Offset(0f, size.height - 0.5f), Offset(size.width, size.height - 0.5f), strokeWidth = 1f)
                                }
                                .testTag("plotter-et-chip-${spec.id}"),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                text = spec.label,
                                fontSize = 12.5.sp,
                                fontFamily = TqFonts.Mono,
                                color = tq.text,
                                modifier = Modifier.weight(1f),
                            )
                            Box(
                                modifier = Modifier
                                    .size(24.dp)
                                    .clip(CircleShape)
                                    .clickable { onRemoveEtRange(spec.id) }
                                    .testTag("plotter-et-remove-${spec.id}"),
                                contentAlignment = Alignment.Center,
                            ) {
                                Text("×", fontSize = 14.sp, fontFamily = TqFonts.Mono, color = tq.text3)
                            }
                        }
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth().height(38.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        AmberLink(
                            label = if (addingEt) "Hide range builder" else "+ Add a speed or rpm range",
                            testTag = "plotter-et-add-toggle",
                            onClick = { addingEt = !addingEt },
                            tq = tq,
                        )
                    }

                    if (addingEt) {
                        var newKind by remember { mutableStateOf(EtRangeKind.SPEED_MPH) }
                        var newStart by remember { mutableStateOf("60") }
                        var newEnd by remember { mutableStateOf("90") }

                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .background(tq.ink.copy(alpha = 0.025f))
                                .border(1.dp, tq.line)
                                .padding(10.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            PlotterSegmentedPill(
                                options = EtRangeKind.entries,
                                selected = newKind,
                                label = { it.unitLabel },
                                testTagFor = { "plotter-et-kind-${it.name}" },
                                onSelect = { newKind = it },
                                tq = tq,
                            )
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                PillTextInput(
                                    value = newStart,
                                    onValueChange = { newStart = it },
                                    placeholder = "From",
                                    testTag = "plotter-et-start",
                                    tq = tq,
                                    modifier = Modifier.weight(1f),
                                )
                                Text("–", fontSize = 13.sp, color = tq.text3)
                                PillTextInput(
                                    value = newEnd,
                                    onValueChange = { newEnd = it },
                                    placeholder = "To",
                                    testTag = "plotter-et-end",
                                    tq = tq,
                                    modifier = Modifier.weight(1f),
                                )
                                val canAdd = run {
                                    val a = newStart.parseDecimalOrNull()
                                    val b = newEnd.parseDecimalOrNull()
                                    a != null && b != null && b > a && a >= 0.0
                                }
                                Box(
                                    modifier = Modifier
                                        .height(34.dp)
                                        .clip(RoundedCornerShape(999.dp))
                                        .background(if (canAdd) tq.violetFill else Color.Transparent)
                                        .border(1.dp, if (canAdd) tq.violet else tq.line, RoundedCornerShape(999.dp))
                                        .clickable(enabled = canAdd) {
                                            val a = newStart.parseDecimalOrNull() ?: return@clickable
                                            val b = newEnd.parseDecimalOrNull() ?: return@clickable
                                            if (b > a && a >= 0.0) {
                                                onAddEtRange(EtRangeSpec.create(newKind, a, b))
                                            }
                                        }
                                        .padding(horizontal = 12.dp)
                                        .testTag("plotter-et-add"),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Text(
                                        text = "Add",
                                        fontSize = 11.5.sp,
                                        fontFamily = TqFonts.Mono,
                                        fontWeight = FontWeight.SemiBold,
                                        color = if (canAdd) tq.text else tq.text3,
                                    )
                                }
                            }
                        }
                    }
                }

                // ── PULL DETECTION ───────────────────────────────────────
                DrawerSectionKicker("Pull detection", tq)

                SetupFormRow("Min throttle", tq) {
                    PillNumericField(
                        value = fmt0(pullFilter.minThrottlePct),
                        suffix = "%",
                        testTag = "plotter-min-throttle",
                        tq = tq,
                        onCommit = { v -> if (v in 20.0..100.0) onPullFilterChange(pullFilter.copy(minThrottlePct = v)) },
                    )
                }

                SetupFormRow("Min rpm span", tq) {
                    PillNumericField(
                        value = fmt0(pullFilter.minRpmSpan),
                        suffix = "rpm",
                        testTag = "plotter-min-rpm-span",
                        tq = tq,
                        onCommit = { v -> if (v in 200.0..6000.0) onPullFilterChange(pullFilter.copy(minRpmSpan = v)) },
                    )
                }

                SetupFormRow("Clip rpm", tq) {
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                        PillNumericField(
                            value = pullFilter.rpmMinClip?.let { fmt0(it) } ?: "",
                            placeholder = "Min",
                            suffix = "",
                            allowBlank = true,
                            testTag = "plotter-clip-rpm-min",
                            tq = tq,
                            modifier = Modifier.weight(1f),
                            onClear = { onPullFilterChange(pullFilter.copy(rpmMinClip = null)) },
                            onCommit = { v -> onPullFilterChange(pullFilter.copy(rpmMinClip = v.takeIf { it > 0.0 })) },
                        )
                        PillNumericField(
                            value = pullFilter.rpmMaxClip?.let { fmt0(it) } ?: "",
                            placeholder = "Max",
                            suffix = "",
                            allowBlank = true,
                            testTag = "plotter-clip-rpm-max",
                            tq = tq,
                            modifier = Modifier.weight(1f),
                            onClear = { onPullFilterChange(pullFilter.copy(rpmMaxClip = null)) },
                            onCommit = { v -> onPullFilterChange(pullFilter.copy(rpmMaxClip = v.takeIf { it > 0.0 })) },
                        )
                    }
                }

                Spacer(Modifier.height(10.dp))
            }
        }
    }
}

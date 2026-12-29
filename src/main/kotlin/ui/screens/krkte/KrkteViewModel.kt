package ui.screens.krkte

import data.model.EcuPlatform
import data.parser.xdf.TableDefinition
import data.project.revLabel
import data.project.draft.WriteTarget
import domain.math.map.Map3d
import domain.model.displacement.DisplacementCalculation
import domain.model.krkte.InjectorConsumption
import domain.model.krkte.KrkteCalculator
import domain.model.presets.FuelPreset
import domain.model.presets.FuelPresets
import domain.port.BinWriteOutcome
import domain.port.CalibrationMapSlot
import domain.port.PrimaryFuelingSettings
import domain.session.CarSession
import ecu.api.MapWriteTargetPolicy
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import ui.components.parseDecimalOrNull
import ui.components.writeQuestion
import ui.screens.configuration.saveHardware
import java.io.Closeable
import java.text.DecimalFormat
import java.text.DecimalFormatSymbols
import java.util.Locale
import kotlin.math.sqrt

/** Prepared confirmation dialog payload for either a single KRKTE write or a DS1 flex-slot batch write. */
sealed interface KrktePendingWrite {
    val target: WriteTarget
    val title: String
    val message: String

    data class Single(
        override val target: WriteTarget,
        override val title: String,
        override val message: String,
        val definition: TableDefinition,
        val value: Double,
        val batch: List<Pair<TableDefinition, Map3d>>,
    ) : KrktePendingWrite

    data class Ds1Slots(
        override val target: WriteTarget,
        override val title: String,
        override val message: String,
        val gasolineSlots: List<TableDefinition>,
        val ethanolSlots: List<TableDefinition>,
        val e0Value: Double,
        val e100Value: Double
    ) : KrktePendingWrite
}

/**
 * Immutable UI state rendered by [KrkteScreen].
 *
 * Mapped cleanly from [CarSession] domain ports so the Composable never touches
 * `BinParser`, `BinWriter`, `BinFilePreferences`, `PrimaryFuelingPreferences`,
 * `KrktePreferences`, `KrktePfiPreferences`, `KrkteGdiPreferences`, `ProfileManager`,
 * `EcuPlatformPreference`, or `EcuModules`.
 */
data class KrkteUiState(
    val label: String = "KRKTE",
    /** What the descriptor calls the calculator's view; the write band is headed with it. */
    val title: String = "KRKTE",
    val activeLabel: String = "KRKTE",
    /** MED17: a port and a direct injector, each with its own constant. */
    val hasDualInjection: Boolean = false,
    /** Gasoline and ethanol values side by side, for the Dyno Spectrum map switch. */
    val supportsDualFuelFlex: Boolean = false,
    val usesFgat0: Boolean = false,
    val airDensity: String = "1.2929",
    val displacement: String = "2.6976",
    val numCylinders: String = "6",
    val gasolineDensity: String = "0.7",
    val stoichiometricAfr: String = "14.7",
    val fuelInjectorSize: String = "349.0",
    val usePressureAdjustment: Boolean = false,
    val ratedPressureBar: String = "3.0",
    val operatingPressureBar: String = "3.0",
    val offsetPercent: Float = 0f,
    val dualFuelMode: Boolean = false,
    val writeE100InDualMode: Boolean = false,
    val targetGdiOnMed17: Boolean = false,
    val e0Density: String = "0.755",
    val e0Afr: String = "14.7",
    val e100Density: String = "0.789",
    val e100Afr: String = "9.0",
    // Derived physics
    val effectiveInjectorSize: Double = Double.NaN,
    val cylinderDisplacement: Double = 0.0,
    val inputsValid: Boolean = false,
    val krkteResult: Double = Double.NaN,
    val adjustedKrkte: Double = Double.NaN,
    val e0Krkte: Double = Double.NaN,
    val e100Krkte: Double = Double.NaN,
    val valueToWrite: Double = Double.NaN,
    // BIN & write state
    val binLoaded: Boolean = false,
    val binFileName: String? = null,
    val activeRevisionLabel: String = "BIN",
    val krkteMapPair: Pair<TableDefinition, Map3d>? = null,
    val binValue: Double? = null,
    val ds1Slots: KrkteCalculator.Ds1KrkteSlots = KrkteCalculator.Ds1KrkteSlots(emptyList(), emptyList()),
    val canWrite: Boolean = false,
    val writeReason: String? = null,
    val singleWrites: List<Pair<TableDefinition, Map3d>> = emptyList(),
    val consumption: InjectorConsumption.Proposal? = null,
    val consumptionMax: Double? = null,
    val canWriteDs1Slots: Boolean = false,
    val pendingWrite: KrktePendingWrite? = null,
    val writeOutcome: BinWriteOutcome? = null,
    /** Set when the injector size could not be saved to the car. */
    val hardwareError: String? = null
) {
    val singleWriteTitle: String
        get() = singleWrites.joinToString(" · ") { if (it.first.tableName.equals("KVB", true)) "KVB" else activeLabel }
            .ifEmpty { title }
    val singleWriteLabel: String get() = if (singleWrites.size > 1) "${singleWrites.size} maps"
        else if (singleWrites.size == 1) singleWriteTitle else activeLabel

    val krkteMapConfigured: Boolean get() = krkteMapPair != null
    val krkteMapName: String? get() = krkteMapPair?.first?.tableName
}

/**
 * Presentation ViewModel for Primary Fueling (KRKTE/KRKATE) calculation, flex-fuel E0/E100
 * blending, pressure compensation, and single/DS1-batch BIN writing — scoped to [CarSession].
 */
class KrkteViewModel(
    private val session: CarSession
) : Closeable {
    private val viewModelScope = CoroutineScope(
        SupervisorJob(session.scope.coroutineContext[Job]) + session.dispatchers.default
    )

    private val stateLock = Any()
    private val decimalFormat = DecimalFormat("#.####", DecimalFormatSymbols(Locale.ROOT))

    private val workflow = session.ecuModule.workflow
    private val baseLabel = workflow.nomenclature.krkteLabel
    private val hasDualInjection = workflow.capabilities.hasDualInjection
    private val supportsDualFuelFlex = workflow.capabilities.hasDs1FlexMapSwitch
    private val usesFgat0 = workflow.capabilities.usesFgat0InsteadOfKrkte

    private var lastProfileVersion: Int = session.settings.profileVersion.value
    private var lastInjectorCcMin: Double? = session.settings.hardware.value.injectorCcMin

    private val _uiState: MutableStateFlow<KrkteUiState>
    val uiState: StateFlow<KrkteUiState>

    init {
        val prefs = session.settings.loadPrimaryFuelingSettings()
        val seeded = projectDerived(
            KrkteUiState(
                label = baseLabel,
                title = workflow.nomenclature.fuelingPrimaryTabLabel,
                hasDualInjection = hasDualInjection,
                supportsDualFuelFlex = supportsDualFuelFlex,
                usesFgat0 = usesFgat0,
                airDensity = prefs.airDensity.toString(),
                displacement = prefs.displacement.toString(),
                numCylinders = prefs.numCylinders.toString(),
                gasolineDensity = prefs.gasolineGramsPerCubicCentimeter.toString(),
                stoichiometricAfr = prefs.stoichiometricAfr.toString(),
                fuelInjectorSize = prefs.fuelInjectorSize.toString(),
                e0Density = prefs.e0Density.toString(),
                e0Afr = prefs.e0Afr.toString(),
                e100Density = prefs.e100Density.toString(),
                e100Afr = prefs.e100Afr.toString()
            )
        )
        _uiState = MutableStateFlow(seeded)
        uiState = _uiState.asStateFlow()

        viewModelScope.launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
            session.calibration.state.collect {
                updateState { current -> projectDerived(current) }
            }
        }
        viewModelScope.launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
            session.workspace.state.collect {
                updateState { current -> projectDerived(current) }
            }
        }
        viewModelScope.launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
            session.settings.hardware.collect { hardware ->
                if (hardware.injectorCcMin == lastInjectorCcMin) return@collect
                lastInjectorCcMin = hardware.injectorCcMin
                val size = hardware.injectorCcMin ?: session.settings.loadPrimaryFuelingSettings().fuelInjectorSize
                updateState { current ->
                    // The same value as typed here stays as typed.
                    if (current.fuelInjectorSize.parseDecimalOrNull() == size) current
                    else projectDerived(current.copy(fuelInjectorSize = size.toString()))
                }
            }
        }
        viewModelScope.launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
            session.settings.profileVersion.collect { ver ->
                if (ver != lastProfileVersion) {
                    lastProfileVersion = ver
                    val reloaded = session.settings.loadPrimaryFuelingSettings()
                    updateState { current ->
                        projectDerived(
                            current.copy(
                                airDensity = reloaded.airDensity.toString(),
                                displacement = reloaded.displacement.toString(),
                                numCylinders = reloaded.numCylinders.toString(),
                                gasolineDensity = reloaded.gasolineGramsPerCubicCentimeter.toString(),
                                stoichiometricAfr = reloaded.stoichiometricAfr.toString(),
                                fuelInjectorSize = reloaded.fuelInjectorSize.toString(),
                                usePressureAdjustment = false,
                                ratedPressureBar = "3.0",
                                operatingPressureBar = "3.0",
                                e0Density = reloaded.e0Density.toString(),
                                e0Afr = reloaded.e0Afr.toString(),
                                e100Density = reloaded.e100Density.toString(),
                                e100Afr = reloaded.e100Afr.toString()
                            )
                        )
                    }
                }
            }
        }
    }

    fun hasChangeToWrite(state: KrkteUiState): Boolean {
        if (!state.canWrite) return false
        if (!state.hasDualInjection) return state.singleWrites.isNotEmpty()
        val definition = state.krkteMapPair?.first ?: return false
        return session.binWriter.storedValue(definition.zAxis, state.valueToWrite) != state.binValue
    }

    // ── Field Mutations ───────────────────────────────────────────────────

    fun updateDisplacement(value: String) {
        value.parseDecimalOrNull()?.takeIf { it > 0.0 }?.let { v ->
            if (session.context.family == EcuPlatform.ME7) {
                DisplacementCalculation.rememberBeforeChange(session.calibration.state.value, session.settings, v, session.binWriter)
            }
            savePrefs { it.copy(displacement = v) }
        }
        mutateAndProject { it.copy(displacement = value) }
    }

    fun updateNumCylinders(value: String) {
        value.toIntOrNull()?.takeIf { it > 0 }?.let { v ->
            savePrefs { it.copy(numCylinders = v) }
        }
        mutateAndProject { it.copy(numCylinders = value) }
    }

    fun updateGasolineDensity(value: String) {
        value.parseDecimalOrNull()?.takeIf { it > 0.0 }?.let { v ->
            savePrefs { it.copy(gasolineGramsPerCubicCentimeter = v) }
        }
        mutateAndProject { it.copy(gasolineDensity = value) }
    }

    fun updateStoichiometricAfr(value: String) {
        value.parseDecimalOrNull()?.takeIf { it > 0.0 }?.let { v ->
            savePrefs { it.copy(stoichiometricAfr = v) }
        }
        mutateAndProject { it.copy(stoichiometricAfr = value) }
    }

    fun updateFuelInjectorSize(value: String) {
        value.parseDecimalOrNull()?.takeIf { it.isFinite() && it > 0.0 }?.let { v ->
            if (hasDualInjection) {
                // A MED17 car's injectors are its port and direct ones.
                savePrefs { it.copy(fuelInjectorSize = v) }
            } else {
                val error = session.settings.saveHardware { it.copy(injectorCcMin = v, legacyInjectorConflict = null) }
                updateState { it.copy(hardwareError = error) }
            }
        }
        mutateAndProject { it.copy(fuelInjectorSize = value) }
    }

    fun updateE0Density(value: String) {
        value.parseDecimalOrNull()?.takeIf { it > 0.0 }?.let { v ->
            savePrefs { it.copy(e0Density = v) }
        }
        mutateAndProject { it.copy(e0Density = value) }
    }

    fun updateE0Afr(value: String) {
        value.parseDecimalOrNull()?.takeIf { it > 0.0 }?.let { v ->
            savePrefs { it.copy(e0Afr = v) }
        }
        mutateAndProject { it.copy(e0Afr = value) }
    }

    fun updateE100Density(value: String) {
        value.parseDecimalOrNull()?.takeIf { it > 0.0 }?.let { v ->
            savePrefs { it.copy(e100Density = v) }
        }
        mutateAndProject { it.copy(e100Density = value) }
    }

    fun updateE100Afr(value: String) {
        value.parseDecimalOrNull()?.takeIf { it > 0.0 }?.let { v ->
            savePrefs { it.copy(e100Afr = v) }
        }
        mutateAndProject { it.copy(e100Afr = value) }
    }

    fun setUsePressureAdjustment(enabled: Boolean) {
        mutateAndProject { it.copy(usePressureAdjustment = enabled) }
    }

    fun updateRatedPressureBar(value: String) {
        mutateAndProject { it.copy(ratedPressureBar = value) }
    }

    fun updateOperatingPressureBar(value: String) {
        mutateAndProject { it.copy(operatingPressureBar = value) }
    }

    fun updateOffsetPercent(offset: Float) {
        mutateAndProject { it.copy(offsetPercent = offset) }
    }

    fun setDualFuelMode(enabled: Boolean) {
        mutateAndProject { it.copy(dualFuelMode = enabled) }
    }

    fun setWriteE100InDualMode(writeE100: Boolean) {
        mutateAndProject { it.copy(writeE100InDualMode = writeE100) }
    }

    fun setTargetGdiOnMed17(targetGdi: Boolean) {
        mutateAndProject { it.copy(targetGdiOnMed17 = targetGdi) }
    }

    fun applyFuelBlend(ethPct: Float, expertMode: Boolean) {
        val state = _uiState.value
        val e0 = if (expertMode) FuelPreset(
            "E0",
            state.e0Density.parseDecimalOrNull()?.takeIf { it > 0.0 } ?: 0.755,
            state.e0Afr.parseDecimalOrNull()?.takeIf { it > 0.0 } ?: 14.7
        ) else FuelPresets.E0
        val e100 = if (expertMode) FuelPreset(
            "E100",
            state.e100Density.parseDecimalOrNull()?.takeIf { it > 0.0 } ?: 0.789,
            state.e100Afr.parseDecimalOrNull()?.takeIf { it > 0.0 } ?: 9.0
        ) else FuelPresets.E100
        val blended = FuelPresets.blend(ethPct.toDouble(), e0, e100)
        savePrefs {
            it.copy(
                gasolineGramsPerCubicCentimeter = blended.densityGPerCc,
                stoichiometricAfr = blended.stoichAfr
            )
        }
        mutateAndProject {
            it.copy(
                gasolineDensity = blended.densityGPerCc.toString(),
                stoichiometricAfr = blended.stoichAfr.toString()
            )
        }
    }

    // ── Writes ────────────────────────────────────────────────────────────

    fun requestSingleWrite(writeTarget: WriteTarget = session.binWriter.resolveWriteTarget()) {
        updateState { state ->
            val def = state.krkteMapPair?.first ?: return@updateState state
            if (!state.canWrite || (!state.hasDualInjection && state.singleWrites.isEmpty())) return@updateState state
            val writeFuelSuffix = if (state.supportsDualFuelFlex && state.dualFuelMode) {
                if (state.writeE100InDualMode) " (E100 = ${decimalFormat.format(state.valueToWrite)} ms/%)"
                else " (E0 = ${decimalFormat.format(state.valueToWrite)} ms/%)"
            } else ""

            state.copy(
                pendingWrite = KrktePendingWrite.Single(
                    target = writeTarget,
                    title = writeTarget.writeQuestion(state.singleWriteLabel),
                    message = "Are you sure you want to write ${state.singleWriteTitle}$writeFuelSuffix to the binary?",
                    definition = def,
                    value = state.valueToWrite,
                    batch = state.singleWrites,
                )
            )
        }
    }

    fun requestDs1SlotsWrite(writeTarget: WriteTarget = session.binWriter.resolveWriteTarget()) {
        val state = _uiState.value
        if (!state.ds1Slots.hasSlots) return
        val injectorKind = if (state.targetGdiOnMed17) "GDI (KRKATE)" else "PFI (KRKATEPFI)"
        updateState {
            it.copy(
                pendingWrite = KrktePendingWrite.Ds1Slots(
                    target = writeTarget,
                    title = writeTarget.writeQuestion("All DS1 $injectorKind Slots"),
                    message = "Write ${state.ds1Slots.gasolineSlots.size} Gasoline slots " +
                        "(E0 = ${decimalFormat.format(state.e0Krkte)} ms/%) and " +
                        "${state.ds1Slots.ethanolSlots.size} Ethanol slots " +
                        "(E100 = ${decimalFormat.format(state.e100Krkte)} ms/%) for $injectorKind to the binary?",
                    gasolineSlots = state.ds1Slots.gasolineSlots,
                    ethanolSlots = state.ds1Slots.ethanolSlots,
                    e0Value = state.e0Krkte,
                    e100Value = state.e100Krkte
                )
            )
        }
    }

    fun dismissWrite() {
        updateState { it.copy(pendingWrite = null) }
    }

    fun clearSuccessWriteOutcome() {
        updateState { if (it.writeOutcome is BinWriteOutcome.Success) it.copy(writeOutcome = null) else it }
    }

    fun confirmWrite(): BinWriteOutcome? {
        val pending = synchronized(stateLock) {
            val state = _uiState.value
            _uiState.value = state.copy(pendingWrite = null)
            state.pendingWrite
        } ?: return null

        val outcome = when (pending) {
            is KrktePendingWrite.Single -> {
                if (hasDualInjection) {
                    val map = Map3d().apply { zAxis = arrayOf(arrayOf(pending.value)) }
                    session.binWriter.writeToDraft(pending.definition, map, asked = pending.target)
                } else {
                    session.binWriter.writeBatchToDraft(pending.batch, asked = pending.target)
                }
            }
            is KrktePendingWrite.Ds1Slots -> {
                val e0Map = Map3d().apply { zAxis = arrayOf(arrayOf(pending.e0Value)) }
                val e100Map = Map3d().apply { zAxis = arrayOf(arrayOf(pending.e100Value)) }
                val batch = pending.gasolineSlots.map { it to e0Map } +
                    pending.ethanolSlots.map { it to e100Map }
                session.binWriter.writeBatchToDraft(batch, asked = pending.target)
            }
        }
        updateState { it.copy(writeOutcome = outcome) }
        return outcome
    }

    override fun close() {
        viewModelScope.cancel()
    }

    // ── Internal Projection ───────────────────────────────────────────────

    private fun savePrefs(transform: (PrimaryFuelingSettings) -> PrimaryFuelingSettings) {
        val next = transform(session.settings.primaryFuelingSettings.value)
        session.settings.savePrimaryFuelingSettings(next)
    }

    private fun updateState(transform: (KrkteUiState) -> KrkteUiState) {
        synchronized(stateLock) {
            _uiState.value = transform(_uiState.value)
        }
    }

    private fun mutateAndProject(mutate: (KrkteUiState) -> KrkteUiState) {
        updateState { prev -> projectDerived(mutate(prev)) }
    }

    private fun projectDerived(state: KrkteUiState): KrkteUiState {
        val cal = session.calibration.state.value

        val effectiveInjectorSize = run {
            val base = state.fuelInjectorSize.parseDecimalOrNull()?.takeIf { it > 0.0 } ?: return@run Double.NaN
            if (!state.usePressureAdjustment) return@run base
            val rated = state.ratedPressureBar.parseDecimalOrNull()?.takeIf { it > 0.0 } ?: return@run Double.NaN
            val operating = state.operatingPressureBar.parseDecimalOrNull()?.takeIf { it > 0.0 } ?: return@run Double.NaN
            base * sqrt(operating / rated)
        }

        val cylinderDisplacement = run {
            val disp = state.displacement.parseDecimalOrNull()?.takeIf { it > 0.0 } ?: 0.0
            val cyl = state.numCylinders.toIntOrNull() ?: 1
            if (cyl > 0) disp / cyl else 0.0
        }

        val airDensityVal = state.airDensity.parseDecimalOrNull()
        val dispVal = state.displacement.parseDecimalOrNull()
        val cylVal = state.numCylinders.toIntOrNull()
        val fuelDensityVal = state.gasolineDensity.parseDecimalOrNull()
        val afrVal = state.stoichiometricAfr.parseDecimalOrNull()

        val inputsValid = airDensityVal != null && airDensityVal > 0.0 &&
            dispVal != null && dispVal > 0.0 &&
            cylVal != null && cylVal > 0 &&
            fuelDensityVal != null && fuelDensityVal > 0.0 &&
            afrVal != null && afrVal > 0.0 &&
            effectiveInjectorSize.isFinite() && effectiveInjectorSize > 0.0

        val krkteResult = if (inputsValid) {
            val cylDisp = dispVal!! / cylVal!!
            KrkteCalculator.calculateKrkte(airDensityVal!!, cylDisp, effectiveInjectorSize, fuelDensityVal!!, afrVal!!)
        } else Double.NaN

        val adjustedKrkte = if (state.offsetPercent == 0f) krkteResult
        else krkteResult * (1.0 + state.offsetPercent / 100.0)

        val e0Krkte = run {
            val a = airDensityVal?.takeIf { it > 0.0 } ?: return@run Double.NaN
            val d = dispVal?.takeIf { it > 0.0 } ?: return@run Double.NaN
            val c = cylVal?.takeIf { it > 0 } ?: return@run Double.NaN
            if (!effectiveInjectorSize.isFinite() || effectiveInjectorSize <= 0.0) return@run Double.NaN
            val cylDisp = d / c
            val manualAfr = afrVal?.takeIf { it > 0.0 }
            val manualDensity = fuelDensityVal?.takeIf { it > 0.0 }
            val activeE0Density = if (manualDensity != null && (manualAfr == null || manualAfr >= 13.0)) {
                manualDensity
            } else {
                state.e0Density.parseDecimalOrNull()?.takeIf { it > 0.0 } ?: FuelPresets.E0.densityGPerCc
            }
            val activeE0Afr = if (manualAfr != null && manualAfr >= 13.0) {
                manualAfr
            } else {
                state.e0Afr.parseDecimalOrNull()?.takeIf { it > 0.0 } ?: FuelPresets.E0.stoichAfr
            }
            val base = KrkteCalculator.calculateKrkte(a, cylDisp, effectiveInjectorSize, activeE0Density, activeE0Afr)
            if (state.offsetPercent == 0f) base else base * (1.0 + state.offsetPercent / 100.0)
        }

        val e100Krkte = run {
            val a = airDensityVal?.takeIf { it > 0.0 } ?: return@run Double.NaN
            val d = dispVal?.takeIf { it > 0.0 } ?: return@run Double.NaN
            val c = cylVal?.takeIf { it > 0 } ?: return@run Double.NaN
            if (!effectiveInjectorSize.isFinite() || effectiveInjectorSize <= 0.0) return@run Double.NaN
            val cylDisp = d / c
            val activeE100Density = state.e100Density.parseDecimalOrNull()?.takeIf { it > 0.0 } ?: FuelPresets.E100.densityGPerCc
            val activeE100Afr = state.e100Afr.parseDecimalOrNull()?.takeIf { it > 0.0 } ?: FuelPresets.E100.stoichAfr
            val base = KrkteCalculator.calculateKrkte(a, cylDisp, effectiveInjectorSize, activeE100Density, activeE100Afr)
            if (state.offsetPercent == 0f) base else base * (1.0 + state.offsetPercent / 100.0)
        }

        val activeSlot = if (hasDualInjection) {
            if (state.targetGdiOnMed17) CalibrationMapSlot.KRKTE_GDI else CalibrationMapSlot.KRKTE_PFI
        } else CalibrationMapSlot.KRKTE

        val activeLabel = if (hasDualInjection) {
            if (state.targetGdiOnMed17) "KRKATE_GDI" else baseLabel
        } else baseLabel

        val krkteMap = session.calibration.findMapByStorageKey(activeSlot.storageKey, cal.tables)
        val binValue = krkteMap?.second?.zAxis?.firstOrNull()?.firstOrNull()
        val valueToWrite = if (supportsDualFuelFlex && state.dualFuelMode) {
            if (state.writeE100InDualMode) e100Krkte else e0Krkte
        } else adjustedKrkte

        val krkteValid = inputsValid && valueToWrite.isFinite() && valueToWrite > 0.0
        val definition = krkteMap?.first
        val range = if (!hasDualInjection && definition != null) session.binWriter.encodableRange(definition.zAxis) else null
        val writeReason = when {
            usesFgat0 -> "FGAT0 requires a Motronic calculation."
            !cal.binLoaded -> "Load a BIN file to write."
            definition == null -> cal.withheldDefinitions.firstOrNull { it.name.equals(activeLabel, true) }?.reason
                ?: "$activeLabel is not in this definition"
            !krkteValid -> "Enter positive values for the injector calculation."
            range != null && valueToWrite !in range -> "$activeLabel is outside the storable range."
            else -> null
        }
        val canWrite = writeReason == null
        val kvb = if (!hasDualInjection && canWrite) InjectorConsumption.find(cal.tables) else null
        val consumption = kvb?.let { InjectorConsumption.propose(it, effectiveInjectorSize, session.binWriter) }
        val consumptionMax = kvb?.takeIf { consumption == null }?.let {
            session.binWriter.encodableRange(it.first.zAxis)?.endInclusive
        }
        val singleWrites = buildList {
            if (!hasDualInjection && canWrite && definition != null) {
                if (session.binWriter.storedValue(definition.zAxis, valueToWrite) != binValue) {
                    add(definition to Map3d(emptyArray(), emptyArray(), arrayOf(arrayOf(valueToWrite))))
                }
                consumption?.takeIf { it.changed }?.let { add(it.write()) }
            }
        }

        val ds1Slots = if (session.ecuModule.writeTargetPolicy.supportsMapSwitching) {
            val family = if (state.targetGdiOnMed17) {
                MapWriteTargetPolicy.CalibrationMapFamily.KRKATE_GDI
            } else {
                MapWriteTargetPolicy.CalibrationMapFamily.KRKATE_PFI
            }
            val catalog = session.ecuModule.writeTargetPolicy.discoverTargets(family, cal.tables)
            KrkteCalculator.Ds1KrkteSlots(
                gasolineSlots = catalog.gasolineSlots.map { it.definition },
                ethanolSlots = catalog.ethanolSlots.map { it.definition }
            )
        } else KrkteCalculator.Ds1KrkteSlots(emptyList(), emptyList())

        val canWriteDs1Slots = supportsDualFuelFlex && cal.binLoaded && ds1Slots.hasSlots && inputsValid &&
            e0Krkte.isFinite() && e0Krkte > 0.0 && e100Krkte.isFinite() && e100Krkte > 0.0

        val activeRevisionLabel = session.workspace.state.value.openDraft?.number?.let(::revLabel)
            ?: session.workspace.openBinRevision()?.let(::revLabel)
            ?: "BIN"

        return state.copy(
            label = baseLabel,
            activeLabel = activeLabel,
            hasDualInjection = hasDualInjection,
            supportsDualFuelFlex = supportsDualFuelFlex,
            usesFgat0 = usesFgat0,
            effectiveInjectorSize = effectiveInjectorSize,
            cylinderDisplacement = cylinderDisplacement,
            inputsValid = inputsValid,
            krkteResult = krkteResult,
            adjustedKrkte = adjustedKrkte,
            e0Krkte = e0Krkte,
            e100Krkte = e100Krkte,
            valueToWrite = valueToWrite,
            binLoaded = cal.binLoaded,
            binFileName = if (cal.binLoaded) cal.binFile?.name else null,
            activeRevisionLabel = activeRevisionLabel,
            krkteMapPair = krkteMap,
            binValue = binValue,
            ds1Slots = ds1Slots,
            canWrite = canWrite,
            writeReason = writeReason,
            consumption = consumption,
            consumptionMax = consumptionMax,
            singleWrites = singleWrites,
            canWriteDs1Slots = canWriteDs1Slots
        )
    }
}

package data.repository

import data.model.EcuPlatform

import data.contract.Me7LogFileContract
import data.profile.ClosedLoopFuelingConfig
import data.profile.ConfigurationProfile
import data.profile.DualInjectionConfig
import data.profile.ProfileCatalog
import data.profile.FuelTrimConfig
import data.profile.KfmiopConfig
import data.profile.OpenLoopFuelingConfig
import data.profile.OptimizerConfig
import data.profile.PrimaryFuelingConfig
import data.project.Car
import data.project.draft.DraftCar
import data.project.CarHardware
import data.project.dynoProfileInForce
import data.project.withHardware
import data.project.withoutCleared
import domain.model.fueltrim.FuelTrimSettings
import domain.model.logplotter.VehicleDynoProfile
import domain.port.CalibrationState
import domain.port.CarSettingsRepository
import domain.port.ClosedLoopFilterSettings
import domain.port.DualInjectionSettings
import domain.port.KfmiopSettings
import domain.port.OpenLoopFilterSettings
import domain.port.OptimizerSettings
import domain.port.PlsolModelSettings
import domain.port.PlsolSettings
import domain.port.PrimaryFuelingSettings
import domain.port.WdkugdnLogHeaders
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import java.io.Closeable

/**
 * Pure store-backed [CarSettingsRepository] persisting every per-car calibration setting
 * synchronously into `Car.setup.settings` and the open BIN's 5120-hack mode in [ProjectStore] (`car.json`).
 *
 * Zero `java.util.prefs` access — two cars can never leak numeric calibration settings across
 * car switches or restarts.
 */
class StoreCarSettingsRepository(
    private val controller: AppProjectController,
    private val pinnedCarId: String? = null,
    private val calibrationState: StateFlow<CalibrationState>? = null,
) : CarSettingsRepository, Closeable {

    val isCarPinned: Boolean get() = pinnedCarId != null

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)

    private fun currentCar(): Car? = if (pinnedCarId != null) {
        controller.cars.value.firstOrNull { it.id == pinnedCarId }
    } else {
        controller.openCar.value
    }

    private fun resolvedHack5120(car: Car?): Boolean {
        if (car?.family != EcuPlatform.ME7) return false
        val state = calibrationState ?: return controller.store.platformOfOpenBin(car).hack5120
        return state.value.platformAnswer?.takeIf { it.carId == car.id }?.platform?.hack5120 ?: car.hack5120
    }

    private fun currentProfile(): ConfigurationProfile = profileOf(currentCar())

    private fun profileOf(car: Car?): ConfigurationProfile =
        (car?.let(controller::effectiveSettingsFor) ?: ConfigurationProfile())
            .withHardware(car?.setup?.hardware ?: CarHardware())

    private val _profileVersion = MutableStateFlow(controller.profileVersion.value)
    override val profileVersion: StateFlow<Int> = _profileVersion.asStateFlow()

    private val _hack5120 = MutableStateFlow(resolvedHack5120(currentCar()))
    override val hack5120: StateFlow<Boolean> = _hack5120.asStateFlow()

    private val _feedForward = MutableStateFlow(currentCar()?.setup?.feedForward == true)
    override val feedForward: StateFlow<Boolean> = _feedForward.asStateFlow()

    private val _hardware = MutableStateFlow(currentCar()?.setup?.hardware ?: CarHardware())
    override val hardware: StateFlow<CarHardware> = _hardware.asStateFlow()

    private val _dynoProfile = MutableStateFlow(currentCar()?.dynoProfileInForce)
    override val dynoProfile: StateFlow<VehicleDynoProfile?> = _dynoProfile.asStateFlow()

    private val _mlhfmHousingByCurve = MutableStateFlow(currentCar()?.setup?.mlhfmHousingByCurve.orEmpty())
    override val mlhfmHousingByCurve: StateFlow<Map<String, Double>> = _mlhfmHousingByCurve.asStateFlow()

    private val _wdkugdnLogHeaders = MutableStateFlow(readWdkugdnHeaders(currentProfile()))
    override val wdkugdnLogHeaders: StateFlow<WdkugdnLogHeaders> = _wdkugdnLogHeaders.asStateFlow()

    private val _closedLoopSettings = MutableStateFlow(readClosedLoop(currentProfile()))
    override val closedLoopSettings: StateFlow<ClosedLoopFilterSettings> = _closedLoopSettings.asStateFlow()

    private val _openLoopSettings = MutableStateFlow(readOpenLoop(currentProfile()))
    override val openLoopSettings: StateFlow<OpenLoopFilterSettings> = _openLoopSettings.asStateFlow()

    private val _fuelTrimSettings = MutableStateFlow(readFuelTrim(currentProfile()))
    override val fuelTrimSettings: StateFlow<FuelTrimSettings> = _fuelTrimSettings.asStateFlow()

    private val _kfmiopSettings = MutableStateFlow(readKfmiop(currentProfile()))
    override val kfmiopSettings: StateFlow<KfmiopSettings> = _kfmiopSettings.asStateFlow()

    private val _plsolModelSettings = MutableStateFlow(readPlsolModel(currentProfile()))
    override val plsolModelSettings: StateFlow<PlsolModelSettings> = _plsolModelSettings.asStateFlow()

    private val _plsolSettings = MutableStateFlow(loadPlsolSettings())
    override val plsolSettings: StateFlow<PlsolSettings> = _plsolSettings.asStateFlow()

    private val _primaryFuelingSettings = MutableStateFlow(readPrimaryFueling(currentProfile()))
    override val primaryFuelingSettings: StateFlow<PrimaryFuelingSettings> = _primaryFuelingSettings.asStateFlow()

    private val _dualInjectionSettings = MutableStateFlow(readDualInjection(currentProfile()))
    override val dualInjectionSettings: StateFlow<DualInjectionSettings> = _dualInjectionSettings.asStateFlow()

    private val _optimizerSettings = MutableStateFlow(readOptimizer(currentProfile()))
    override val optimizerSettings: StateFlow<OptimizerSettings> = _optimizerSettings.asStateFlow()

    init {
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            combine(
                controller.openCar,
                controller.cars,
                controller.profileVersion,
                controller.userProfiles,
            ) { openCar, allCars, pVer, _ ->
                val target = if (pinnedCarId != null) allCars.firstOrNull { it.id == pinnedCarId } else openCar
                target to pVer
            }.collect { (car, pVer) ->
                _profileVersion.value = pVer
                refreshFromCar(car)
            }
        }
        calibrationState?.let { state ->
            scope.launch {
                state.collect { _hack5120.value = resolvedHack5120(currentCar()) }
            }
        }
    }

    private fun refreshFromCar(car: Car?) {
        val profile = profileOf(car)
        _hack5120.value = resolvedHack5120(car)
        _feedForward.value = car?.setup?.feedForward == true
        _wdkugdnLogHeaders.value = readWdkugdnHeaders(profile)
        _closedLoopSettings.value = readClosedLoop(profile)
        _openLoopSettings.value = readOpenLoop(profile)
        _fuelTrimSettings.value = readFuelTrim(profile)
        _kfmiopSettings.value = readKfmiop(profile)
        _plsolModelSettings.value = readPlsolModel(profile)
        _plsolSettings.value = readPlsol(profile, sharedDisplacement = car?.family != EcuPlatform.MED17)
        _primaryFuelingSettings.value = readPrimaryFueling(profile)
        _dualInjectionSettings.value = readDualInjection(profile)
        _optimizerSettings.value = readOptimizer(profile)
        _dynoProfile.value = car?.dynoProfileInForce
        // Last: whoever hears of new hardware finds the settings above already carrying it.
        _mlhfmHousingByCurve.value = car?.setup?.mlhfmHousingByCurve.orEmpty()
        _hardware.value = car?.setup?.hardware ?: CarHardware()
    }

    /** The car as saved; null when there is none to save to. */
    private fun mutateSettings(transform: (ConfigurationProfile) -> ConfigurationProfile): Car? {
        val car = currentCar() ?: return null
        return controller.updateCarSetup(car.id) { setup ->
            val base = setup.settings ?: ConfigurationProfile(name = car.name, ecuPlatform = car.family.name)
            setup.copy(settings = transform(base))
        }
    }

    override fun updateHardware(change: (CarHardware) -> CarHardware) {
        val car = checkNotNull(currentCar()) { "No car is open" }
        refreshFromCar(
            controller.updateCarSetup(car.id) { setup ->
                val next = change(setup.hardware).validated()
                if (next == setup.hardware) return@updateCarSetup setup
                val base = setup.settings ?: ProfileCatalog.normalizeSettingsFromProfile(
                    ConfigurationProfile(name = car.name, ecuPlatform = car.family.name),
                )
                setup.copy(hardware = next, settings = base.withoutCleared(setup.hardware, next).withHardware(next))
            }
        )
    }

    override fun saveDynoProfile(profile: VehicleDynoProfile) {
        profile.unusableReason()?.let { throw IllegalArgumentException(it) }
        val car = checkNotNull(currentCar()) { "No car is open" }
        refreshFromCar(controller.updateCarSetup(car.id) { it.copy(dynoProfile = profile) })
    }

    override fun recordMlhfmHousing(curveKey: String, diameterMm: Double) {
        require(diameterMm.isFinite() && diameterMm > 0.0) { "A housing diameter is a number above 0" }
        val car = checkNotNull(currentCar()) { "No car is open" }
        refreshFromCar(
            controller.updateCarSetup(car.id) { it.copy(mlhfmHousingByCurve = it.mlhfmHousingByCurve + (curveKey to diameterMm)) }
        )
    }

    override fun loadClosedLoopSettings(): ClosedLoopFilterSettings = readClosedLoop(currentProfile())
    override fun saveClosedLoopSettings(settings: ClosedLoopFilterSettings) {
        mutateSettings { p ->
            p.copy(
                closedLoopFueling = ClosedLoopFuelingConfig(
                    minThrottleAngle = settings.minThrottleAngle,
                    minRpm = settings.minRpm,
                    maxDerivative = settings.maxDerivative,
                    mlofsKgH = settings.mlofsKgH,
                    useRobustEstimator = settings.useRobustEstimator,
                )
            )
        }
        _closedLoopSettings.value = settings
    }

    override fun loadOpenLoopSettings(): OpenLoopFilterSettings = readOpenLoop(currentProfile())
    override fun saveOpenLoopSettings(settings: OpenLoopFilterSettings, hardwareChange: (CarHardware) -> CarHardware) {
        val openLoopFueling = OpenLoopFuelingConfig(
            minThrottleAngle = settings.minThrottleAngle,
            minRpm = settings.minRpm,
            minMe7Points = settings.minMe7Points,
            minAfrPoints = settings.minAfrPoints,
            maxAfr = settings.maxAfr,
            fuelInjectorSize = settings.fuelInjectorSize,
            gasolineGramsPerCcm = settings.gasolineGramsPerCubicCentimeter,
            numFuelInjectors = settings.numFuelInjectors,
            stoichAfr = settings.stoichAfr,
            transportLagMs = settings.transportLagMs,
            mlofsKgH = settings.mlofsKgH,
            widebandMe75Mode = settings.widebandMe75Mode,
            cleanBinning = settings.cleanBinning,
            tvubDeadTimeMs = settings.tvubDeadTimeMs,
        )
        val saved = currentCar()?.let { car ->
            controller.updateCarSetup(car.id) { setup ->
                val next = hardwareChange(setup.hardware).validated()
                val base = setup.settings ?: ProfileCatalog.normalizeSettingsFromProfile(
                    ConfigurationProfile(name = car.name, ecuPlatform = car.family.name),
                )
                val filtered = base.copy(openLoopFueling = openLoopFueling)
                setup.copy(
                    hardware = next,
                    settings = if (next == setup.hardware) filtered
                    else filtered.withoutCleared(setup.hardware, next).withHardware(next),
                )
            }.also(::refreshFromCar)
        }
        // The car's hardware decides the injector size, whatever was passed.
        _openLoopSettings.value = saved?.let { settings.copy(fuelInjectorSize = profileOf(it).openLoopFueling.fuelInjectorSize) } ?: settings
    }

    override fun loadFuelTrimSettings(): FuelTrimSettings = readFuelTrim(currentProfile())
    override fun saveFuelTrimSettings(settings: FuelTrimSettings) {
        mutateSettings { p ->
            p.copy(
                fuelTrim = FuelTrimConfig(
                    trimThresholdPercent = settings.trimThresholdPercent,
                    minimumSamples = settings.minimumSamples,
                    outlierTolerancePercent = settings.outlierTolerancePercent,
                    maximumRpmChangePerSecond = settings.maximumRpmChangePerSecond,
                    requireClosedLoopWhenAvailable = settings.requireClosedLoopWhenAvailable,
                    maximumLambdaDeviation = settings.maximumLambdaDeviation,
                    includeWotWideband = settings.includeWotWideband,
                )
            )
        }
        _fuelTrimSettings.value = settings
    }

    override fun loadKfmiopSettings(): KfmiopSettings = readKfmiop(currentProfile())
    override fun saveKfmiopSettings(settings: KfmiopSettings) {
        mutateSettings { p ->
            p.copy(
                kfmiop = KfmiopConfig(
                    maxMapPressure = settings.maxMapPressure,
                    maxBoostPressure = settings.maxBoostPressure,
                )
            )
        }
        _kfmiopSettings.value = settings
    }

    override fun loadPlsolModelSettings(): PlsolModelSettings = readPlsolModel(currentProfile())
    override fun savePlsolModelSettings(settings: PlsolModelSettings) {
        val saved = mutateSettings { p ->
            val keptTyped = p.plsol.typedPbrints?.takeIf { it == settings.pbrints }
            p.copy(plsol = p.plsol.copy(kfurl = settings.kfurl, pbrints = settings.pbrints, typedPbrints = keptTyped))
        }
        _plsolModelSettings.value = settings
        val typed = saved?.let { profileOf(it).plsol.typedPbrints }
            ?: _plsolSettings.value.typedPbrints?.takeIf { it == settings.pbrints }
        _plsolSettings.value = _plsolSettings.value.copy(
            kfurl = settings.kfurl,
            pbrints = settings.pbrints,
            typedPbrints = typed,
        )
    }

    override fun loadPlsolSettings(): PlsolSettings {
        val car = currentCar()
        return readPlsol(profileOf(car), sharedDisplacement = car?.family != EcuPlatform.MED17)
    }

    override fun savePlsolSettings(settings: PlsolSettings) {
        val effectiveTyped = settings.typedPbrints?.takeIf { it == settings.pbrints }
        val sharedDisplacement = currentCar()?.family != EcuPlatform.MED17
        val saved = mutateSettings { p ->
            val current = readPlsol(p, sharedDisplacement).displacement
            val requested = settings.displacement
            val changed = requested.isFinite() && requested > 0.0 && requested != current
            p.copy(
                primaryFueling = if (sharedDisplacement && changed) p.primaryFueling.copy(displacement = requested)
                else p.primaryFueling,
                plsol = p.plsol.copy(
                    barometricPressure = settings.barometricPressure,
                    intakeAirTemperature = settings.intakeAirTemperature,
                    kfurl = settings.kfurl,
                    pbrints = settings.pbrints,
                    typedPbrints = effectiveTyped,
                    displacement = if (changed) requested else p.plsol.displacement,
                    rpm = settings.rpm,
                )
            )
        }
        val profile = saved?.let(::profileOf)
        _plsolSettings.value = profile?.let { readPlsol(it, sharedDisplacement) } ?: settings.copy(typedPbrints = effectiveTyped)
        if (profile != null && sharedDisplacement) _primaryFuelingSettings.value = readPrimaryFueling(profile)
        _plsolModelSettings.value = PlsolModelSettings(kfurl = settings.kfurl, pbrints = settings.pbrints)
    }

    override fun loadManualPspvdkug(): String = currentProfile().kfvpdksd.manualPspvdkug
    override fun saveManualPspvdkug(value: String) {
        mutateSettings { p ->
            p.copy(kfvpdksd = p.kfvpdksd.copy(manualPspvdkug = value))
        }
    }

    override fun loadPrimaryFuelingSettings(): PrimaryFuelingSettings = readPrimaryFueling(currentProfile())
    override fun savePrimaryFuelingSettings(settings: PrimaryFuelingSettings) {
        val sharedDisplacement = currentCar()?.family != EcuPlatform.MED17
        val litres = ProfileCatalog.totalDisplacement(settings.displacement, settings.numCylinders)
        val saved = mutateSettings { p ->
            p.copy(
                plsol = if (sharedDisplacement) p.plsol.copy(displacement = litres) else p.plsol,
                primaryFueling = PrimaryFuelingConfig(
                    airDensity = settings.airDensity,
                    displacement = settings.displacement,
                    numCylinders = settings.numCylinders,
                    stoichiometricAfr = settings.stoichiometricAfr,
                    gasolineGramsPerCcm = settings.gasolineGramsPerCubicCentimeter,
                    fuelInjectorSize = settings.fuelInjectorSize,
                    e0Density = settings.e0Density,
                    e0Afr = settings.e0Afr,
                    e100Density = settings.e100Density,
                    e100Afr = settings.e100Afr,
                )
            )
        }
        val profile = saved?.let(::profileOf)
        _primaryFuelingSettings.value = profile?.let(::readPrimaryFueling) ?: settings
        if (profile != null && sharedDisplacement) _plsolSettings.value = readPlsol(profile, sharedDisplacement)
    }

    override fun loadDualInjectionSettings(): DualInjectionSettings = readDualInjection(currentProfile())
    override fun saveDualInjectionSettings(settings: DualInjectionSettings) {
        val saved = mutateSettings { p ->
            p.copy(
                dualInjection = DualInjectionConfig(
                    portInjectorFlowRateCcMin = settings.portInjectorFlowRateCcMin,
                    portInjectorFuelPressureBar = settings.portInjectorFuelPressureBar,
                    portInjectorDeadTimeMs = settings.portInjectorDeadTimeMs,
                    directInjectorFlowRateCcMin = settings.directInjectorFlowRateCcMin,
                    directInjectorFuelPressureBar = settings.directInjectorFuelPressureBar,
                    directInjectorDeadTimeMs = settings.directInjectorDeadTimeMs,
                    portSharePercentDefault = settings.portSharePercentDefault,
                    krkateAlreadyPressureCompensated = settings.krkateAlreadyPressureCompensated,
                    referencePortDifferentialPressureBar = settings.referencePortDifferentialPressureBar,
                    operatingManifoldPressureBarGauge = settings.operatingManifoldPressureBarGauge,
                    referenceDirectPressureBarAbsolute = settings.referenceDirectPressureBarAbsolute,
                    numPortInjectors = settings.numPortInjectors,
                    numDirectInjectors = settings.numDirectInjectors,
                )
            )
        }
        _dualInjectionSettings.value = saved?.let {
            val dual = profileOf(it).dualInjection
            settings.copy(
                portInjectorFlowRateCcMin = dual.portInjectorFlowRateCcMin,
                directInjectorFlowRateCcMin = dual.directInjectorFlowRateCcMin,
            )
        } ?: settings
    }

    override fun loadOptimizerSettings(): OptimizerSettings = readOptimizer(currentProfile())
    override fun saveOptimizerSettings(settings: OptimizerSettings) {
        mutateSettings { p ->
            p.copy(
                optimizer = OptimizerConfig(
                    mapToleranceMbar = settings.mapToleranceMbar,
                    ldrxnTarget = settings.ldrxnTarget,
                    kfldimxOverheadPercent = settings.kfldimxOverheadPercent,
                    minThrottleAngle = settings.minThrottleAngle,
                    kfurl = settings.kfurl,
                )
            )
        }
        _optimizerSettings.value = settings
    }

    override fun setFeedForward(enabled: Boolean) {
        val car = currentCar() ?: return
        _feedForward.value = controller.updateCarSetup(car.id) { it.copy(feedForward = enabled) }.setup.feedForward == true
    }

    override fun setHack5120(enabled: Boolean) {
        val car = currentCar() ?: return
        controller.store.setHack5120(car.id, enabled)
        _hack5120.value = enabled
    }

    private fun isDraftOf(car: Car, bin: File): Boolean =
        DraftCar(car.id, controller.store.carDir(car.id)).isDraftBin(bin)

    override fun loadHandoffWindowSeconds(): Double? {
        val car = currentCar() ?: return null
        val bin = car.workingBin?.takeIf { it.isNotEmpty() }?.let(::File) ?: return null
        return if (isDraftOf(car, bin)) car.draftHandoffWindowSeconds
        else controller.store.revisionOpenAs(car, bin)?.handoffWindowSeconds
    }

    override fun keepsHandoffWindow(): Boolean {
        val car = currentCar() ?: return false
        val bin = car.workingBin?.takeIf { it.isNotEmpty() }?.let(::File) ?: return false
        return isDraftOf(car, bin)
    }

    override fun saveHandoffWindowSeconds(seconds: Double) {
        val id = currentCar()?.id ?: return
        controller.store.updateCar(id) { car ->
            val bin = car.workingBin?.takeIf { it.isNotEmpty() }?.let(::File) ?: return@updateCar car
            if (isDraftOf(car, bin)) car.copy(draftHandoffWindowSeconds = seconds) else car
        }
    }

    override fun loadWdkugdnLogHeaders(): WdkugdnLogHeaders = readWdkugdnHeaders(currentProfile())

    override fun close() {
        scope.cancel()
    }

    private companion object {
        fun readClosedLoop(p: ConfigurationProfile) = p.closedLoopFueling.let {
            ClosedLoopFilterSettings(
                minThrottleAngle = it.minThrottleAngle,
                minRpm = it.minRpm,
                maxDerivative = it.maxDerivative,
                mlofsKgH = it.mlofsKgH,
                useRobustEstimator = it.useRobustEstimator,
            )
        }

        fun readOpenLoop(p: ConfigurationProfile) = p.openLoopFueling.let {
            OpenLoopFilterSettings(
                minThrottleAngle = it.minThrottleAngle,
                minRpm = it.minRpm,
                minMe7Points = it.minMe7Points,
                minAfrPoints = it.minAfrPoints,
                maxAfr = it.maxAfr,
                fuelInjectorSize = it.fuelInjectorSize,
                gasolineGramsPerCubicCentimeter = it.gasolineGramsPerCcm,
                numFuelInjectors = it.numFuelInjectors,
                stoichAfr = it.stoichAfr,
                transportLagMs = it.transportLagMs,
                mlofsKgH = it.mlofsKgH,
                widebandMe75Mode = it.widebandMe75Mode,
                cleanBinning = it.cleanBinning,
                tvubDeadTimeMs = it.tvubDeadTimeMs,
            )
        }

        fun readFuelTrim(p: ConfigurationProfile) = p.fuelTrim.let {
            FuelTrimSettings(
                trimThresholdPercent = it.trimThresholdPercent,
                minimumSamples = it.minimumSamples,
                outlierTolerancePercent = it.outlierTolerancePercent,
                maximumRpmChangePerSecond = it.maximumRpmChangePerSecond,
                requireClosedLoopWhenAvailable = it.requireClosedLoopWhenAvailable,
                maximumLambdaDeviation = it.maximumLambdaDeviation,
                includeWotWideband = it.includeWotWideband,
            )
        }

        fun readKfmiop(p: ConfigurationProfile) = p.kfmiop.let {
            KfmiopSettings(maxMapPressure = it.maxMapPressure, maxBoostPressure = it.maxBoostPressure)
        }

        fun readPlsolModel(p: ConfigurationProfile) = p.plsol.let {
            PlsolModelSettings(kfurl = it.kfurl, pbrints = it.pbrints)
        }

        fun readPlsol(p: ConfigurationProfile, sharedDisplacement: Boolean) = p.plsol.let {
            PlsolSettings(
                barometricPressure = it.barometricPressure,
                intakeAirTemperature = it.intakeAirTemperature,
                kfurl = it.kfurl,
                pbrints = it.pbrints,
                typedPbrints = it.typedPbrints,
                displacement = if (sharedDisplacement) readPrimaryFueling(p).displacement else it.displacement,
                rpm = it.rpm,
            )
        }

        fun readPrimaryFueling(p: ConfigurationProfile) = p.primaryFueling.let {
            PrimaryFuelingSettings(
                airDensity = it.airDensity,
                displacement = ProfileCatalog.totalDisplacement(it.displacement, it.numCylinders),
                numCylinders = it.numCylinders,
                stoichiometricAfr = it.stoichiometricAfr,
                gasolineGramsPerCubicCentimeter = it.gasolineGramsPerCcm,
                fuelInjectorSize = it.fuelInjectorSize,
                e0Density = it.e0Density,
                e0Afr = it.e0Afr,
                e100Density = it.e100Density,
                e100Afr = it.e100Afr,
            )
        }

        fun readDualInjection(p: ConfigurationProfile) = p.dualInjection.let {
            DualInjectionSettings(
                portInjectorFlowRateCcMin = it.portInjectorFlowRateCcMin,
                portInjectorFuelPressureBar = it.portInjectorFuelPressureBar,
                portInjectorDeadTimeMs = it.portInjectorDeadTimeMs,
                directInjectorFlowRateCcMin = it.directInjectorFlowRateCcMin,
                directInjectorFuelPressureBar = it.directInjectorFuelPressureBar,
                directInjectorDeadTimeMs = it.directInjectorDeadTimeMs,
                portSharePercentDefault = it.portSharePercentDefault,
                krkateAlreadyPressureCompensated = it.krkateAlreadyPressureCompensated,
                referencePortDifferentialPressureBar = it.referencePortDifferentialPressureBar,
                operatingManifoldPressureBarGauge = it.operatingManifoldPressureBarGauge,
                referenceDirectPressureBarAbsolute = it.referenceDirectPressureBarAbsolute,
                numPortInjectors = it.numPortInjectors,
                numDirectInjectors = it.numDirectInjectors,
            )
        }

        fun readOptimizer(p: ConfigurationProfile) = p.optimizer.let {
            OptimizerSettings(
                mapToleranceMbar = it.mapToleranceMbar,
                ldrxnTarget = it.ldrxnTarget,
                kfldimxOverheadPercent = it.kfldimxOverheadPercent,
                minThrottleAngle = it.minThrottleAngle,
                kfurl = it.kfurl,
            )
        }

        fun readWdkugdnHeaders(p: ConfigurationProfile) = WdkugdnLogHeaders(
            intakeCamAngle = p.logHeaders[Me7LogFileContract.Header.INTAKE_CAM_ANGLE_HEADER.name]
                ?: Me7LogFileContract.Header.INTAKE_CAM_ANGLE_HEADER.defaultHeader,
            rpm = p.logHeaders[Me7LogFileContract.Header.RPM_COLUMN_HEADER.name]
                ?: Me7LogFileContract.Header.RPM_COLUMN_HEADER.defaultHeader,
            throttleAngle = p.logHeaders[Me7LogFileContract.Header.THROTTLE_PLATE_ANGLE_HEADER.name]
                ?: Me7LogFileContract.Header.THROTTLE_PLATE_ANGLE_HEADER.defaultHeader,
        )
    }
}

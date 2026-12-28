package data.repository

import data.model.EcuPlatform
import data.parser.a2l.A2lParser
import data.parser.bin.BinParser
import data.parser.bin.InlineLayout
import data.parser.csv.WinOlsCsvMapDefinition
import data.parser.csv.WithheldCsvMap
import data.parser.csv.WinOlsCsvParser
import data.parser.kp.KpHintParser
import data.parser.kp.KpMapDefinition
import data.parser.kp.KpMapHint
import data.parser.xdf.TableDefinition
import data.parser.xdf.XdfParser
import data.profile.MapDefinitionRef
import data.project.Car
import data.project.CarDefinitions
import data.project.MapAssignment
import data.project.ResolvedProjectPlatform
import data.project.draft.FirstDraftWrite
import data.project.ProjectPlatforms
import domain.model.platform.CalibrationPlatform
import domain.model.platform.CalibrationPlatformService
import domain.math.map.Map3d
import domain.model.calibration.MapSlotResolver
import domain.model.sharedaxis.AxisFamilies
import domain.model.sharedaxis.CarAxisFamilies
import domain.port.BinWriteGateway
import domain.port.CalibrationMapSlot
import domain.port.CalibrationPlatformAnswer
import domain.port.CalibrationRepository
import domain.port.CalibrationState
import domain.port.DispatcherProvider
import ecu.api.CalibrationStrategy
import ecu.registry.EcuModules
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.ByteArrayInputStream
import java.io.Closeable
import java.io.File
import java.io.FileInputStream
import java.util.concurrent.atomic.AtomicInteger

/**
 * Pure store-backed [CalibrationRepository] scoped to one open car (or tracking the active car
 * from [AppProjectController]).
 *
 * Parses XDF, WinOLS CSV, WinOLS KP, A2L, and BIN files strictly through stateless parser methods
 * on a cancellable scope (zero background `XdfParser.init()` / `BinParser.init()` collectors),
 * caches definition parses across BIN edits, and persists map selections + KFZW switch slots
 * synchronously into `Car.setup` in [ProjectStore].
 */
class StoreCalibrationRepository(
    private val controller: AppProjectController,
    private val binWriteGateway: BinWriteGateway,
    private val dispatchers: DispatcherProvider,
    private val pinnedCarId: String? = null,
) : CalibrationRepository, Closeable {

    private data class DefKey(
        val xdfPath: String?,
        val xdfMod: Long,
        val csvPath: String?,
        val csvMod: Long,
        val kpPath: String?,
        val kpMod: Long,
        val a2lPath: String?,
        val a2lMod: Long,
        val ds1LibraryFiles: List<Pair<String, Long>>,
    )

    private data class ParsedDefs(
        val xdfDefs: List<TableDefinition> = emptyList(),
        val xdfError: String? = null,
        val csvDefs: List<WinOlsCsvMapDefinition> = emptyList(),
        val kpHints: List<KpMapHint> = emptyList(),
        val kpDefs: List<KpMapDefinition> = emptyList(),
        val a2lDefs: List<TableDefinition> = emptyList(),
        val a2lCharCount: Int = 0,
        val a2lSourceFile: File? = null,
        val a2lError: String? = null,
        val merged: List<TableDefinition> = emptyList(),
        val withheld: List<WithheldCsvMap> = emptyList(),
    )

    private data class BinKey(
        val path: String?,
        val lastModified: Long,
        val writeCommit: Long,
        val selectVersion: Long,
        /** The other definitions of the car, which the axis families are built from. */
        val library: List<CarAxisFamilies.EntryStamp>,
    )

    private val scope = CoroutineScope(SupervisorJob() + dispatchers.io)
    private val observeScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
    private val selectionTick = AtomicInteger(0)
    private val switchTick = AtomicInteger(0)

    internal data class AttributedCalibrationState(
        val carId: String?,
        val state: CalibrationState,
    )

    private val _state = MutableStateFlow(CalibrationState())
    override val state: StateFlow<CalibrationState> = _state.asStateFlow()

    private val _attributedState = MutableStateFlow(AttributedCalibrationState(null, CalibrationState()))
    internal val attributedState: StateFlow<AttributedCalibrationState> = _attributedState.asStateFlow()

    private val _mapSource = MutableStateFlow<File?>(null)
    val mapSourceFlow: StateFlow<File?> = _mapSource.asStateFlow()

    private val _xdfSource = MutableStateFlow<File?>(null)
    val xdfSourceFlow: StateFlow<File?> = _xdfSource.asStateFlow()

    private val _parseError = MutableStateFlow<String?>(null)
    val parseErrorFlow: StateFlow<String?> = _parseError.asStateFlow()

    @Volatile
    private var closed: Boolean = false
    private val parseLock = Any()
    private val emitLock = Any()
    val parseMutex: Mutex = Mutex()
    private val parseGeneration = AtomicInteger(0)
    private val emitSequence = java.util.concurrent.atomic.AtomicLong(0L)
    private var lastEmittedSequence: Long = 0L
    private var lastCarId: String? = null
    private var publishedPlatform: PlatformSnapshot? = null
    private var lastPlatformInputs: PlatformInputs? = null
    private var visiblePlatformTables: VisiblePlatformTables? = null
    private var lastDefKey: DefKey? = null
    private var inFlightDefKey: DefKey? = null
    private var cachedDefs: ParsedDefs = ParsedDefs()
    /** [cachedDefs] on the axes the ECU reads in the BIN of [cachedTables]; null while no BIN is read. */
    private var cachedOnEcuAxes: List<TableDefinition>? = null
    private var lastBinKey: BinKey? = null
    private var inFlightBinKey: BinKey? = null
    private var cachedTables: List<Pair<TableDefinition, Map3d>> = emptyList()
    private val carFamilies = CarAxisFamilies()
    private var cachedLibrary: CarAxisFamilies.Library? = null
    private var builtFamilies: BuiltFamilies? = null
    private var cachedMapSource: File? = null
    private var cachedXdfSource: File? = null
    private var cachedBinParseError: String? = null
    private var cachedReadCommit: Long = 0L
    private var parseJob: Job? = null
    private var seenFirstDraftWrite: FirstDraftWrite? = null
    private var activeFirstDraftWrite: FirstDraftWrite? = null

    private var lastMapsSnapshot: Map<String, MapAssignment>? = null
    private var lastSwitchSnapshot: List<MapDefinitionRef>? = null

    private data class Trigger(val car: Car?, val writeCommit: Long, val binSelectVersion: Long)

    private data class PlatformInputs(
        val family: EcuPlatform,
        val hack5120: Boolean,
        val draftHack5120: Boolean?,
        val strategy: CalibrationStrategy?,
        val library: List<PlatformDefinitionInput>,
        val mapAssignments: Map<String, MapAssignment>,
        val revisions: List<PlatformRevisionInput>,
    )

    private data class PlatformDefinitionInput(val id: String, val files: CarDefinitions, val maps: Map<String, MapAssignment>)
    private data class PlatformRevisionInput(val number: Int, val definitionId: String?, val hack5120: Boolean?)

    private data class VisiblePlatformTables(
        val source: List<Pair<TableDefinition, Map3d>>,
        val removed: Set<TableDefinition>,
        val visible: List<Pair<TableDefinition, Map3d>>,
    )

    /** What was read from the files, before the platform decides which tables show. */
    private data class ReadState(val state: CalibrationState, val library: CarAxisFamilies.Library? = null)

    /** The families of the tables that show, kept while nothing they are built from changes: an unchanged state compares equal. */
    private class BuiltFamilies(
        val library: CarAxisFamilies.Library,
        val tables: List<Pair<TableDefinition, Map3d>>,
        val platform: ResolvedProjectPlatform,
        val families: AxisFamilies,
    )

    private data class PlatformSnapshot(
        val carId: String,
        val binFile: File?,
        val resolved: ResolvedProjectPlatform,
        val definitionPlatforms: Map<String, CalibrationPlatform>? = null,
        val revisionHack5120: Map<Int, Boolean>? = null,
    )

    init {
        observeScope.launch(start = CoroutineStart.UNDISPATCHED) {
            combine(
                controller.openCar,
                controller.cars,
                binWriteGateway.commitCount,
                controller.binSelectVersion,
            ) { openCar, allCars, writeCommit, selectVersion ->
                val targetCar = if (pinnedCarId != null) {
                    allCars.firstOrNull { it.id == pinnedCarId }
                } else {
                    openCar
                }
                Trigger(targetCar, writeCommit, selectVersion)
            }.collect { (car, writeCommit, selectVersion) ->
                onCarOrCommitChanged(car, writeCommit, selectVersion)
            }
        }
    }

    private fun currentCar(): Car? = if (pinnedCarId != null) {
        controller.cars.value.firstOrNull { it.id == pinnedCarId }
    } else {
        controller.openCar.value
    }

    private fun onCarOrCommitChanged(car: Car?, writeCommit: Long, binSelectVersion: Long) {
        if (closed) return
        if (car == null) {
            val (gen, seq) = synchronized(parseLock) {
                val nextGen = parseGeneration.incrementAndGet()
                val nextSeq = emitSequence.incrementAndGet()
                parseJob?.cancel()
                parseJob = null
                lastCarId = null
                lastPlatformInputs = null
                lastDefKey = null
                inFlightDefKey = null
                cachedDefs = ParsedDefs()
                lastBinKey = null
                inFlightBinKey = null
                cachedTables = emptyList()
                cachedOnEcuAxes = null
                cachedLibrary = null
                cachedMapSource = null
                cachedXdfSource = null
                cachedBinParseError = null
                activeFirstDraftWrite = null
                cachedReadCommit = writeCommit
                lastMapsSnapshot = null
                lastSwitchSnapshot = null
                nextGen to nextSeq
            }
            emitIfCurrent(gen, seq, null, ReadState(CalibrationState(writeCommit = writeCommit, readCommit = writeCommit)))
            return
        }

        val activeCarId = car.id
        fun pressureAssignments(maps: Map<String, MapAssignment>) = maps.filterKeys {
            it == CalibrationMapSlot.KFURL.storageKey || it == CalibrationMapSlot.KFPRG.storageKey
        }
        val platformInputs = PlatformInputs(
            car.family, car.hack5120, car.draftHack5120, car.setup.calibrationStrategy,
            car.effectiveLibrary().map { PlatformDefinitionInput(it.id, it.definitions, pressureAssignments(it.maps)) },
            pressureAssignments(car.setup.maps),
            car.revisions.map { PlatformRevisionInput(it.number, it.definitionId, it.hack5120) },
        )

        val mapsChanged = car.setup.maps != lastMapsSnapshot
        val switchChanged = car.setup.kfzwSwitchMaps != lastSwitchSnapshot
        if (mapsChanged) {
            lastMapsSnapshot = car.setup.maps
            selectionTick.incrementAndGet()
        }
        if (switchChanged) {
            lastSwitchSnapshot = car.setup.kfzwSwitchMaps
            switchTick.incrementAndGet()
        }

        val xdfFile = car.definitions.xdf?.takeIf { it.isNotEmpty() }?.let(::File)?.takeIf { it.isFile }
        val csvFile = car.definitions.winOlsCsv?.takeIf { it.isNotEmpty() }?.let(::File)?.takeIf { it.isFile }
        val kpFile = car.definitions.kp?.takeIf { it.isNotEmpty() }?.let(::File)?.takeIf { it.isFile }
        val a2lFile = car.definitions.a2l?.takeIf { it.isNotEmpty() }?.let(::File)?.takeIf { it.isFile }
        val binFile = car.workingBin?.takeIf { it.isNotEmpty() }?.let(::File)

        val defKey = DefKey(
            xdfPath = xdfFile?.absolutePath,
            xdfMod = xdfFile?.lastModified() ?: 0L,
            csvPath = csvFile?.absolutePath,
            csvMod = csvFile?.lastModified() ?: 0L,
            kpPath = kpFile?.absolutePath,
            kpMod = kpFile?.lastModified() ?: 0L,
            a2lPath = a2lFile?.absolutePath,
            a2lMod = a2lFile?.lastModified() ?: 0L,
            ds1LibraryFiles = if (car.family == EcuPlatform.MED17) car.effectiveLibrary().flatMap { entry ->
                with(entry.definitions) { listOfNotNull(xdf, kp, a2l, winOlsCsv) }
            }.map { it to File(it).lastModified() } else emptyList(),
        )
        val binKey = BinKey(
            path = binFile?.takeIf { it.isFile }?.absolutePath,
            lastModified = binFile?.takeIf { it.isFile }?.lastModified() ?: 0L,
            writeCommit = writeCommit,
            selectVersion = binSelectVersion,
            library = carFamilies.stamps(car),
        )

        data class TransitionPlan(
            val needsReparse: Boolean,
            val needsPlatform: Boolean,
            val defChanged: Boolean,
            val firstWrite: Boolean,
            val generation: Int,
            val sequence: Long,
            val immediateSnapshot: ReadState,
        )

        val plan = synchronized(parseLock) {
            val carChanged = activeCarId != lastCarId
            val effectiveDefKey = if (carChanged) null else (inFlightDefKey ?: lastDefKey)
            val effectiveBinKey = if (carChanged) null else (inFlightBinKey ?: lastBinKey)
            val dChanged = defKey != effectiveDefKey
            val bPathChanged = binKey.path != effectiveBinKey?.path
            if (carChanged || dChanged || (bPathChanged && activeFirstDraftWrite?.draft?.binFile?.absoluteFile != binFile?.absoluteFile)) {
                activeFirstDraftWrite = null
            }
            val firstWrite = binWriteGateway.lastFirstDraftWrite
            if (bPathChanged && firstWrite != null && firstWrite != seenFirstDraftWrite &&
                firstWrite.draft.carId == activeCarId && firstWrite.draft.binFile.absoluteFile == binFile?.absoluteFile
            ) {
                seenFirstDraftWrite = firstWrite
                if (!carChanged && !dChanged && firstWrite.moves(cachedMapSource, binFile)) {
                    activeFirstDraftWrite = firstWrite
                }
            }
            val platformChanged = platformInputs != lastPlatformInputs
            val reparse = carChanged || dChanged || binKey != effectiveBinKey ||
                (platformChanged && (car.family == EcuPlatform.MED17 || inFlightDefKey != null || inFlightBinKey != null))
            val needsPlatform = reparse || platformChanged
            val gen = if (needsPlatform) parseGeneration.incrementAndGet() else parseGeneration.get()
            lastCarId = activeCarId
            lastPlatformInputs = platformInputs
            if (reparse) {
                if (carChanged || dChanged) {
                    // Invalidate cached definition key/results so A->B->A switches never reuse wiped empty defs or skip reparsing.
                    lastDefKey = null
                    cachedDefs = ParsedDefs()
                }
                if (carChanged || dChanged || (bPathChanged && activeFirstDraftWrite == null)) {
                    // #160 / #200: a real BIN or definition change clears the previously parsed maps.
                    lastBinKey = null
                    cachedTables = emptyList()
                    cachedOnEcuAxes = null
                    cachedLibrary = null
                    cachedMapSource = null
                    cachedXdfSource = null
                    cachedBinParseError = null
                }
                inFlightDefKey = defKey
                inFlightBinKey = binKey
            }
            TransitionPlan(
                needsReparse = reparse,
                needsPlatform = needsPlatform,
                defChanged = carChanged || dChanged,
                firstWrite = activeFirstDraftWrite != null,
                generation = gen,
                sequence = emitSequence.incrementAndGet(),
                immediateSnapshot = buildSnapshotLocked(binFile, a2lFile, writeCommit),
            )
        }

        // Publish immediate transition state (or updated metadata/selection state) strictly ordered by generation & sequence.
        emitIfCurrent(plan.generation, plan.sequence, activeCarId, plan.immediateSnapshot)
        if (!plan.needsPlatform) return

        val generation = plan.generation
        val defChanged = plan.defChanged
        val runParse: () -> Unit = parse@{
            if (!closed && generation == parseGeneration.get()) {
                val platform = controller.store.platformOfOpenBin(car)
                val platformSnapshot = PlatformSnapshot(activeCarId, binFile, platform)
                val platformReady = synchronized(parseLock) {
                    if (closed || generation != parseGeneration.get()) null
                    else emitSequence.incrementAndGet() to buildSnapshotLocked(binFile, a2lFile, writeCommit)
                } ?: return@parse
                emitIfCurrent(generation, platformReady.first, activeCarId, platformReady.second, platformSnapshot)

                fun completePlatform(): PlatformSnapshot = platformSnapshot.copy(
                    definitionPlatforms = car.effectiveLibrary().associate { it.id to ProjectPlatforms.definition(car.family, it) },
                    revisionHack5120 = if (car.family == EcuPlatform.ME7) {
                        car.revisions.associate { it.number to controller.store.platformOfRevision(car, it).hack5120 }
                    } else emptyMap(),
                )
                if (!plan.needsReparse) {
                    val ready = completePlatform()
                    val metadata = synchronized(parseLock) {
                        if (closed || generation != parseGeneration.get()) null
                        else emitSequence.incrementAndGet() to buildSnapshotLocked(binFile, a2lFile, writeCommit)
                    } ?: return@parse
                    emitIfCurrent(generation, metadata.first, activeCarId, metadata.second, ready)
                    return@parse
                }

                val defs = synchronized(parseLock) {
                    if (!defChanged && defKey == lastDefKey) cachedDefs else null
                } ?: parseDefinitions(xdfFile, csvFile, kpFile, a2lFile)

                var binErr: String? = null
                var onEcuAxes: List<TableDefinition>? = null
                var library: CarAxisFamilies.Library? = null
                val parsedTables = if (!closed && generation == parseGeneration.get() && binFile != null &&
                    (binFile.isFile || plan.firstWrite) && defs.merged.isNotEmpty()
                ) {
                    try {
                        val bytes = binFile.readBytes()
                        val merged = when (car.family) {
                            EcuPlatform.ME7 -> ProjectPlatforms.withPressureViews(defs.merged, defs.xdfDefs)
                            EcuPlatform.MED17 -> if (platform.effectiveMed17Binary == CalibrationPlatform.MED17_DS1) {
                                (defs.merged + ProjectPlatforms.librarySwitchDefinitions(car, binFile)).distinct()
                            } else defs.merged
                            else -> defs.merged
                        }
                        onEcuAxes = InlineLayout.onEcuAxes(bytes, merged)
                        BinParser.parseToList(ByteArrayInputStream(bytes), merged).also { tables ->
                            // The tables a library definition adds come after the ones the definition in use lists.
                            val joined = if (platform.effectiveMed17Binary != CalibrationPlatform.MED17_DS1) emptySet()
                                else tables.drop(defs.merged.distinct().size).mapTo(HashSet()) { it.first }
                            val foreign = if (platform.effectiveMed17Binary != CalibrationPlatform.MED17_DS1) emptySet()
                                else ProjectPlatforms.foreignSwitchDefinitions(car, binFile)
                            val unjudged = if (platform.effectiveMed17Binary != CalibrationPlatform.MED17_DS1) emptySet()
                                else ProjectPlatforms.unjudgedSwitchDefinitions(car, bytes)
                            library = carFamilies.read(car, bytes, joined = joined, foreign = foreign, unjudged = unjudged)
                        }
                    } catch (e: Throwable) {
                        if (e is kotlinx.coroutines.CancellationException) throw e
                        binErr = e.message ?: e.javaClass.simpleName
                        emptyList()
                    }
                } else {
                    emptyList()
                }

                if (closed || generation != parseGeneration.get()) return@parse
                val ready = completePlatform()

                val built = synchronized(parseLock) {
                    if (closed || generation != parseGeneration.get()) {
                        null
                    } else {
                        lastDefKey = defKey
                        inFlightDefKey = null
                        cachedDefs = defs
                        lastBinKey = binKey
                        inFlightBinKey = null
                        cachedTables = parsedTables
                        cachedOnEcuAxes = onEcuAxes
                        cachedLibrary = library
                        cachedMapSource = if (binErr == null && binFile != null && binFile.isFile && parsedTables.isNotEmpty()) binFile else null
                        if (cachedMapSource == null) activeFirstDraftWrite = null
                        cachedXdfSource = if (defs.xdfError == null && defs.xdfDefs.isNotEmpty()) xdfFile else null
                        cachedBinParseError = binErr
                        cachedReadCommit = writeCommit
                        emitSequence.incrementAndGet() to buildSnapshotLocked(binFile, a2lFile, writeCommit)
                    }
                }
                if (built != null) {
                    emitIfCurrent(generation, built.first, activeCarId, built.second, ready)
                }
            }
        }

        if (dispatchers.io === Dispatchers.Unconfined) {
            runParse()
        } else {
            val prevJob: Job?
            val launched = scope.launch {
                parseMutex.withLock { runParse() }
            }
            prevJob = synchronized(parseLock) {
                if (closed) {
                    launched.cancel()
                    null
                } else {
                    val prev = parseJob
                    parseJob = launched
                    prev
                }
            }
            prevJob?.cancel()
        }
    }

    override fun supportsCalibrationStrategies(family: EcuPlatform): Boolean =
        EcuModules.forPlatform(family).calibrationStrategies != null

    override suspend fun recommendStrategy(family: EcuPlatform, definitions: CarDefinitions): CalibrationStrategy? {
        val strategies = EcuModules.forPlatform(family).calibrationStrategies ?: return null
        // Use the same source priority as an open car. Never publish this preview to live editors.
        val preview = scope.async {
            val parsed = parseDefinitions(
                definitions.xdf?.let(::File), definitions.winOlsCsv?.let(::File),
                definitions.kp?.let(::File), definitions.a2l?.let(::File),
            )
            strategies.recommend(parsed.merged)
        }
        return try {
            preview.await()
        } finally {
            preview.cancel()
        }
    }

    override suspend fun previewPortInjection(
        family: EcuPlatform,
        definitions: CarDefinitions,
        bin: File,
        strategy: CalibrationStrategy?,
        hasPortInjection: (List<Pair<TableDefinition, Map3d>>) -> Boolean,
    ): Boolean? {
        val preview = scope.async {
            runCatching {
                val parsed = parseDefinitions(
                    definitions.xdf?.let(::File), definitions.winOlsCsv?.let(::File),
                    definitions.kp?.let(::File), definitions.a2l?.let(::File),
                )
                val tables = readTablesFromBin(bin, parsed.merged).getOrThrow()
                val pair = domain.model.platform.PlatformPair(
                    CalibrationPlatformService.definition(family, parsed.merged),
                    CalibrationPlatformService.binary(family, bin, parsed.merged),
                )
                val excluded = if (family == EcuPlatform.MED17 &&
                    CalibrationPlatformService.effectiveMed17Binary(pair, strategy) == CalibrationPlatform.STOCK
                ) tables.map { it.first }.filter(CalibrationPlatformService::isMed17SwitchDefinition).toSet()
                else emptySet()
                if (tables.isEmpty()) null else hasPortInjection(tables.filterNot { it.first in excluded })
            }.getOrNull()
        }
        return try {
            preview.await()
        } finally {
            preview.cancel()
        }
    }

    private fun parseDefinitions(
        xdfFile: File?,
        csvFile: File?,
        kpFile: File?,
        a2lFile: File?,
    ): ParsedDefs {
        var xdfDefs: List<TableDefinition> = emptyList()
        var xdfErr: String? = null
        if (xdfFile != null) {
            runCatching { FileInputStream(xdfFile).use { XdfParser.parseToList(it).second } }
                .onSuccess { xdfDefs = it }
                .onFailure { xdfErr = it.message ?: it.javaClass.simpleName }
        }

        val csvDefs = if (csvFile != null) {
            runCatching { WinOlsCsvParser.parseFile(csvFile) }.getOrDefault(emptyList())
        } else emptyList()

        val (kpHints, kpDefs) = if (kpFile != null) {
            runCatching { KpHintParser.parseFileFull(kpFile) }.getOrDefault(emptyList<KpMapHint>() to emptyList())
        } else emptyList<KpMapHint>() to emptyList()

        var a2lDefs: List<TableDefinition> = emptyList()
        var a2lCount = 0
        var a2lErr: String? = null
        var a2lSrc: File? = null
        if (a2lFile != null) {
            runCatching { A2lParser.parse(a2lFile) }
                .onSuccess { parsed ->
                    a2lDefs = parsed.toTableDefinitions()
                    a2lCount = parsed.characteristics.size
                    a2lSrc = a2lFile
                }
                .onFailure { a2lErr = it.message ?: it.javaClass.simpleName }
        }

        val merged = BinParser.mergeDefinitionsWithReasons(xdfDefs, csvDefs, kpDefs, a2lDefs)
        return ParsedDefs(
            xdfDefs = xdfDefs,
            xdfError = xdfErr,
            csvDefs = csvDefs,
            kpHints = kpHints,
            kpDefs = kpDefs,
            a2lDefs = a2lDefs,
            a2lCharCount = a2lCount,
            a2lSourceFile = a2lSrc,
            a2lError = a2lErr,
            merged = merged.tables,
            withheld = merged.withheld,
        )
    }

    private fun buildSnapshotLocked(binFile: File?, a2lFile: File?, writeCommit: Long): ReadState =
        CalibrationState(
            tables = cachedTables,
            tableDefinitions = cachedOnEcuAxes ?: cachedDefs.merged,
            binFile = binFile,
            mapSource = cachedMapSource,
            readCommit = cachedReadCommit,
            writeCommit = writeCommit,
            mapSelectionVersion = selectionTick.get(),
            switchMapsVersion = switchTick.get(),
            kpHints = cachedDefs.kpHints,
            kpDefinitions = cachedDefs.kpDefs,
            csvDefinitions = cachedDefs.csvDefs,
            withheldDefinitions = cachedDefs.withheld,
            a2lDefinitions = cachedDefs.a2lDefs,
            a2lCharacteristicCount = cachedDefs.a2lCharCount,
            a2lFile = a2lFile,
            a2lDefinitionsSourceFile = cachedDefs.a2lSourceFile,
            a2lParseError = cachedDefs.a2lError,
            xdfDefinitions = cachedDefs.xdfDefs,
            xdfSource = cachedXdfSource,
            xdfParseError = cachedDefs.xdfError,
            binParseError = cachedBinParseError,
            firstDraftWrite = activeFirstDraftWrite,
        ).let { ReadState(it, cachedLibrary) }

    private fun emitIfCurrent(
        generation: Int,
        sequence: Long,
        carId: String?,
        read: ReadState,
        newPlatform: PlatformSnapshot? = null,
    ) {
        val snapshot = read.state
        synchronized(emitLock) {
            if (closed || generation != parseGeneration.get() || sequence < lastEmittedSequence) return
            lastEmittedSequence = sequence
            _mapSource.value = snapshot.mapSource
            _xdfSource.value = snapshot.xdfSource
            _parseError.value = snapshot.binParseError
            val car = currentCar()?.takeIf { it.id == carId }
            val previousPlatform = publishedPlatform?.takeIf { it.carId == car?.id }
            val platform = if (newPlatform == null) previousPlatform
            else newPlatform.copy(
                definitionPlatforms = newPlatform.definitionPlatforms ?: previousPlatform?.definitionPlatforms,
                revisionHack5120 = newPlatform.revisionHack5120 ?: previousPlatform?.revisionHack5120,
            )
            publishedPlatform = platform
            if (car == null) visiblePlatformTables = null
            if (car == null || read.library == null) builtFamilies = null
            val visible = if (car != null && platform != null) {
                withPlatform(car, snapshot, platform).let { it.copy(axisFamilies = familiesOf(car, it, read.library, platform)) }
            } else snapshot
            _state.value = visible
            _attributedState.value = AttributedCalibrationState(carId, visible)
        }
    }

    private fun familiesOf(
        car: Car,
        visible: CalibrationState,
        library: CarAxisFamilies.Library?,
        data: PlatformSnapshot,
    ): AxisFamilies {
        if (library == null) return AxisFamilies.NONE
        builtFamilies?.takeIf { it.library === library && it.tables === visible.tables && it.platform == data.resolved }
            ?.let { return it.families }
        return carFamilies.families(car, visible.tables, library, data.resolved)
            .also { builtFamilies = BuiltFamilies(library, visible.tables, data.resolved, it) }
    }

    private fun withPlatform(car: Car, snapshot: CalibrationState, data: PlatformSnapshot): CalibrationState {
        val platform = data.resolved
        val definitions = snapshot.definitionsInBin
        val hidden = definitions.filterTo(hashSetOf()) { table ->
            platform.effectiveMed17Binary == CalibrationPlatform.STOCK &&
                CalibrationPlatformService.isMed17SwitchDefinition(table)
        }
        val redundant = if (car.family == EcuPlatform.ME7) {
            val supported = if (platform.hack5120) CalibrationPlatform.ME7_5120 else CalibrationPlatform.STOCK
            val groups = definitions.filter { CalibrationPlatformService.me7Symbol(it) != null }
                .groupBy { CalibrationPlatformService.me7Symbol(it) to it.zAxis.address }
            groups.values.flatMap { group ->
                val symbol = CalibrationPlatformService.me7Symbol(group.first())
                val slot = if (symbol == "KFURL") CalibrationMapSlot.KFURL else CalibrationMapSlot.KFPRG
                val assignment = car.setup.maps[slot.storageKey]
                if (assignment?.assigned == true) {
                    val assigned = group.filter {
                        it.tableName == assignment.title.orEmpty() && it.tableDescription == assignment.description.orEmpty() &&
                            it.zAxis.unit == assignment.unit.orEmpty()
                    }
                    if (assigned.size == 1) return@flatMap group - assigned.toSet()
                }
                val scales = group.groupBy(CalibrationPlatformService::me7View)
                if (scales.containsKey(CalibrationPlatform.STOCK) && scales.containsKey(CalibrationPlatform.ME7_5120)) {
                    group - scales.getValue(supported).toSet()
                } else emptyList()
            }.toSet()
        } else emptySet()
        val removed = hidden + redundant
        val previousTables = visiblePlatformTables
        val tables = when {
            removed.isEmpty() -> snapshot.tables
            previousTables != null && previousTables.source === snapshot.tables && previousTables.removed == removed -> previousTables.visible
            else -> snapshot.tables.filterNot { it.first in removed }
        }
        visiblePlatformTables = VisiblePlatformTables(snapshot.tables, removed, tables)
        return snapshot.copy(
            tables = tables,
            tableDefinitions = if (removed.isEmpty()) snapshot.tableDefinitions else snapshot.tableDefinitions.filterNot { it in removed },
            platformPair = platform.pair,
            definitionPlatforms = data.definitionPlatforms.orEmpty(),
            hiddenDs1Tables = hidden.isNotEmpty(),
            hasMed17Switches = car.family != EcuPlatform.MED17 || platform.module(car.family).workflow.capabilities.hasMultiSwitchKfzw,
            platformAnswer = CalibrationPlatformAnswer(data.carId, platform, data.binFile),
            revisionHack5120 = data.revisionHack5120.orEmpty(),
        )
    }

    override fun findMap(slot: CalibrationMapSlot): Pair<TableDefinition, Map3d>? =
        findMapByStorageKey(slot.storageKey)

    override fun findMapByStorageKey(storageKey: String, tables: List<Pair<TableDefinition, Map3d>>): Pair<TableDefinition, Map3d>? {
        val car = currentCar() ?: return null
        return MapSlotResolver.resolve(car.setup.maps[storageKey], tables)
    }

    override fun selectMap(slot: CalibrationMapSlot, definition: TableDefinition) {
        selectMapByStorageKey(slot.storageKey, definition)
    }

    override fun selectMapByStorageKey(storageKey: String, definition: TableDefinition) {
        val car = currentCar() ?: return
        val assignment = MapAssignment(
            title = definition.tableName,
            description = definition.tableDescription,
            unit = definition.zAxis.unit,
        )
        controller.updateCarSetup(car.id) { setup ->
            setup.copy(maps = setup.maps + (storageKey to assignment))
        }
    }

    override fun selectedMapAssignments(): Map<String, MapAssignment> =
        currentCar()?.setup?.maps.orEmpty()

    override fun kfzwSwitchMapCount(): Int =
        currentCar()?.setup?.kfzwSwitchMaps?.size?.takeIf { _state.value.hasMed17Switches } ?: 0

    override fun kfzwSwitchMaps(): List<Pair<Int, Pair<TableDefinition, Map3d>?>> {
        val car = currentCar() ?: return emptyList()
        val tables = _state.value.tables
        if (!_state.value.hasMed17Switches) return emptyList()
        return car.setup.kfzwSwitchMaps.mapIndexed { idx, ref ->
            idx to MapSlotResolver.resolve(MapAssignment(ref.tableName, ref.tableDescription, ref.unit), tables)
        }
    }

    override fun addKfzwSwitchMap(definition: TableDefinition) {
        val car = currentCar() ?: return
        val ref = MapDefinitionRef(definition.tableName, definition.tableDescription, definition.zAxis.unit)
        controller.updateCarSetup(car.id) { setup ->
            setup.copy(kfzwSwitchMaps = setup.kfzwSwitchMaps + ref)
        }
    }

    override fun removeKfzwSwitchMap(index: Int) {
        val car = currentCar() ?: return
        controller.updateCarSetup(car.id) { setup ->
            if (index !in setup.kfzwSwitchMaps.indices) setup
            else setup.copy(kfzwSwitchMaps = setup.kfzwSwitchMaps.filterIndexed { i, _ -> i != index })
        }
    }

    override fun replaceAllKfzwSwitchMaps(definitions: List<TableDefinition>) {
        val car = currentCar() ?: return
        val refs = definitions.map { MapDefinitionRef(it.tableName, it.tableDescription, it.zAxis.unit) }
        controller.updateCarSetup(car.id) { setup ->
            setup.copy(kfzwSwitchMaps = refs)
        }
    }

    override fun readTablesFromBin(
        binFile: File,
        definitions: List<TableDefinition>
    ): Result<List<Pair<TableDefinition, Map3d>>> = runCatching {
        if (!binFile.isFile) error("BIN file not found: ${binFile.path}")
        BinParser.parseToList(ByteArrayInputStream(binFile.readBytes()), definitions)
    }

    override fun findRevisionBin(carId: String, revisionNumber: Int): File? =
        controller.revisionBin(carId, revisionNumber)

    override fun close() {
        synchronized(emitLock) {
            closed = true
            parseGeneration.incrementAndGet()
        }
        observeScope.cancel()
        synchronized(parseLock) { parseJob = null }
        val scopeJob = scope.coroutineContext[Job]
        scope.cancel()
        if (scopeJob != null) {
            runBlocking { runCatching { scopeJob.cancelAndJoin() } }
        }
    }
}

/**
 * Per-`CarScope` [CalibrationRepository] view over a shared [StoreCalibrationRepository] pinned to
 * [carId].
 *
 * Avoids duplicating XDF/BIN disk parses while guaranteeing that a car's ViewModels and
 * [domain.session.CarSession] never observe another car's [CalibrationState] or write map
 * assignments into a different car during car switches. Closing this view cancels its collector
 * immediately without blocking the Swing EDT.
 */
class PinnedCalibrationRepositoryView(
    private val delegate: StoreCalibrationRepository,
    private val controller: AppProjectController,
    private val carId: String,
) : CalibrationRepository, Closeable {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
    private val _state = MutableStateFlow(stateForPinnedCar(delegate.attributedState.value))
    override val state: StateFlow<CalibrationState> = _state.asStateFlow()

    @Volatile
    var isClosed: Boolean = false
        private set

    init {
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            delegate.attributedState.collect { attributed ->
                _state.value = stateForPinnedCar(attributed)
            }
        }
    }

    private fun stateForPinnedCar(attributed: StoreCalibrationRepository.AttributedCalibrationState): CalibrationState =
        if (attributed.carId == carId) attributed.state else CalibrationState()

    override fun supportsCalibrationStrategies(family: EcuPlatform) = delegate.supportsCalibrationStrategies(family)
    override suspend fun recommendStrategy(family: EcuPlatform, definitions: CarDefinitions) =
        delegate.recommendStrategy(family, definitions)

    override suspend fun previewPortInjection(
        family: EcuPlatform,
        definitions: CarDefinitions,
        bin: File,
        strategy: CalibrationStrategy?,
        hasPortInjection: (List<Pair<TableDefinition, Map3d>>) -> Boolean,
    ) = delegate.previewPortInjection(family, definitions, bin, strategy, hasPortInjection)

    private fun pinnedCar(): Car? = controller.cars.value.firstOrNull { it.id == carId }

    override fun findMap(slot: CalibrationMapSlot): Pair<TableDefinition, Map3d>? =
        findMapByStorageKey(slot.storageKey, _state.value.tables)

    override fun findMapByStorageKey(
        storageKey: String,
        tables: List<Pair<TableDefinition, Map3d>>,
    ): Pair<TableDefinition, Map3d>? {
        val car = pinnedCar() ?: return null
        return MapSlotResolver.resolve(car.setup.maps[storageKey], tables)
    }

    override fun selectMap(slot: CalibrationMapSlot, definition: TableDefinition) {
        selectMapByStorageKey(slot.storageKey, definition)
    }

    override fun selectMapByStorageKey(storageKey: String, definition: TableDefinition) {
        val car = pinnedCar() ?: return
        val assignment = MapAssignment(
            title = definition.tableName,
            description = definition.tableDescription,
            unit = definition.zAxis.unit,
        )
        controller.updateCarSetup(car.id) { setup ->
            setup.copy(maps = setup.maps + (storageKey to assignment))
        }
    }

    override fun selectedMapAssignments(): Map<String, MapAssignment> =
        pinnedCar()?.setup?.maps.orEmpty()

    override fun kfzwSwitchMapCount(): Int =
        pinnedCar()?.setup?.kfzwSwitchMaps?.size?.takeIf { _state.value.hasMed17Switches } ?: 0

    override fun kfzwSwitchMaps(): List<Pair<Int, Pair<TableDefinition, Map3d>?>> {
        val car = pinnedCar() ?: return emptyList()
        val tables = _state.value.tables
        if (!_state.value.hasMed17Switches) return emptyList()
        return car.setup.kfzwSwitchMaps.mapIndexed { idx, ref ->
            idx to MapSlotResolver.resolve(MapAssignment(ref.tableName, ref.tableDescription, ref.unit), tables)
        }
    }

    override fun addKfzwSwitchMap(definition: TableDefinition) {
        val car = pinnedCar() ?: return
        val ref = MapDefinitionRef(definition.tableName, definition.tableDescription, definition.zAxis.unit)
        controller.updateCarSetup(car.id) { setup ->
            setup.copy(kfzwSwitchMaps = setup.kfzwSwitchMaps + ref)
        }
    }

    override fun removeKfzwSwitchMap(index: Int) {
        val car = pinnedCar() ?: return
        controller.updateCarSetup(car.id) { setup ->
            if (index !in setup.kfzwSwitchMaps.indices) setup
            else setup.copy(kfzwSwitchMaps = setup.kfzwSwitchMaps.filterIndexed { i, _ -> i != index })
        }
    }

    override fun replaceAllKfzwSwitchMaps(definitions: List<TableDefinition>) {
        val car = pinnedCar() ?: return
        val refs = definitions.map { MapDefinitionRef(it.tableName, it.tableDescription, it.zAxis.unit) }
        controller.updateCarSetup(car.id) { setup ->
            setup.copy(kfzwSwitchMaps = refs)
        }
    }

    override fun readTablesFromBin(
        binFile: File,
        definitions: List<TableDefinition>,
    ): Result<List<Pair<TableDefinition, Map3d>>> = delegate.readTablesFromBin(binFile, definitions)

    override fun findRevisionBin(carId: String, revisionNumber: Int): File? =
        delegate.findRevisionBin(carId, revisionNumber)

    override fun close() {
        isClosed = true
        scope.cancel()
    }
}

package agent

import agent.AgentJson.bool
import agent.AgentJson.errorObj
import agent.AgentJson.int
import agent.AgentJson.num
import agent.AgentJson.okObj
import agent.AgentJson.reqStr
import agent.AgentJson.str
import data.model.EcuPlatform
import data.parser.a2l.A2lParser
import data.parser.bin.BinParser
import data.parser.bin.InlineLayout
import data.parser.csv.WinOlsCsvDefinitionAdapter
import data.parser.csv.WinOlsCsvParser
import data.parser.csv.WithheldCsvMap
import data.parser.kp.KpDefinitionAdapter
import data.parser.kp.KpHintParser
import data.parser.xdf.TableDefinition
import data.parser.xdf.XdfParser
import data.project.Car
import data.project.CarDefinitions
import data.project.ProjectStore
import data.project.draft.Draft
import data.project.draft.DraftCar
import data.project.draft.DraftService
import domain.model.sharedaxis.AxisFamilies
import data.project.ProjectPlatforms
import data.project.ResolvedProjectPlatform
import domain.model.platform.CalibrationPlatform
import domain.model.platform.CalibrationPlatformService
import domain.model.platform.PlatformPair
import data.project.revLabel
import domain.math.map.Map3d
import domain.model.logplotter.VehicleDynoProfile
import domain.model.me7.Hack5120Mode
import domain.model.range.RangeMapKind
import domain.model.simulator.plant.EcuCalibrationSnapshot
import domain.port.CalibrationMapSlot
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.add
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import java.io.File
import java.io.FileInputStream
import java.util.Locale
import kotlin.math.abs

/**
 * Project store, car/revision/draft lifecycle, and multi-format ECU loading for [MxTAgentEngine].
 *
 * Uses strictly instance-scoped [MxTAgentEngine.store] and [MxTAgentEngine.draftService] —
 * never mutates process-wide singletons (`CurrentProject` or `Drafts`).
 */
internal object AgentProjectService {

    fun listCarsResource(engine: MxTAgentEngine): JsonObject = okObj {
        engine.store.reload()
        val customers = engine.store.customers.value.associateBy { it.id }
        putJsonArray("cars") {
            for (car in engine.store.cars.value) {
                val dc = DraftCar(car.id, engine.store.carDir(car.id))
                val draft = engine.draftService.draftOf(dc)
                addJsonObject {
                    put("id", car.id)
                    put("name", car.name)
                    put("customer", customers[car.customerId]?.name ?: car.customerId)
                    put("family", car.family.name)
                    put("part_number", car.partNumber)
                    put("hack_5120", engine.store.platformOfOpenBin(car).hack5120)
                    put("active_revision", car.activeRevision)
                    put("open_draft", draft?.let { "${revLabel(it.number)} (from ${revLabel(it.parent)})" })
                    putJsonArray("revisions") {
                        for (rev in car.revisions.sortedBy { it.number }) {
                            addJsonObject {
                                put("number", rev.number)
                                put("name", rev.name)
                                put("parent", rev.parent)
                                put("on_the_car", rev.onTheCar)
                                put("hack_5120", engine.store.platformOfRevision(car, rev).hack5120)
                                put("flashed_on", rev.flashedOn?.toString())
                                put("log_count", engine.logStore.count(car.id, rev.number))
                            }
                        }
                    }
                }
            }
        }
    }

    fun project(engine: MxTAgentEngine, args: JsonObject): JsonObject {
        val action = args.reqStr("action").lowercase(Locale.ROOT)
        return when (action) {
            "list_cars" -> listCarsResource(engine)

            "open_car" -> {
                engine.store.reload()
                val carId = args.str("car_id")
                val carName = args.str("car_name")
                var car = when {
                    carId != null -> engine.store.cars.value.firstOrNull { it.id == carId }
                    carName != null -> engine.store.cars.value.firstOrNull { it.name.equals(carName, ignoreCase = true) }
                        ?: engine.store.cars.value.firstOrNull { it.name.contains(carName, ignoreCase = true) }
                    else -> engine.store.cars.value.firstOrNull()
                } ?: throw IllegalArgumentException("Car not found (car_id=$carId, car_name=$carName)")

                val explicitRev = args.int("revision")
                val revNum = explicitRev
                    ?: car.activeRevision
                    ?: car.revisions.firstOrNull { it.onTheCar }?.number
                    ?: car.revisions.maxOfOrNull { it.number }
                val dc = DraftCar(car.id, engine.store.carDir(car.id))
                val existingDraft = engine.draftService.draftOf(dc)

                val openDraftRequested = args.bool("open_draft", default = (explicitRev == null))
                val draft = existingDraft?.takeIf { openDraftRequested }
                if (draft != null) car = openDraft(engine, car, dc, draft)
                // An open draft is read with the definition in use, the one finish_draft records.
                val entry = if (draft != null) null else car.definitionFor(revNum)
                val carDefs = entry?.definitions ?: car.definitions
                val defFile = primaryFile(carDefs)
                val binToLoad = when {
                    openDraftRequested && existingDraft != null -> existingDraft.binFile
                    revNum != null -> engine.store.revisionBin(car.id, revNum)
                    car.workingBin != null -> File(car.workingBin)
                    else -> null
                }
                val baseBin = revNum?.let { engine.store.revisionBin(car.id, it) }?.takeIf { it.isFile }
                    ?: existingDraft?.let { engine.store.revisionBin(car.id, it.parent) }?.takeIf { it.isFile }
                    ?: binToLoad

                engine.resetSessionState()
                engine.activeCarId = car.id
                engine.activeRevisionNumber = revNum
                engine.activeDraft = if (binToLoad == existingDraft?.binFile) existingDraft else null
                engine.platform = car.family
                val hack5120 = ProjectPlatforms.resolve(
                    car, binToLoad, car.revisions.firstOrNull { draft == null && it.number == revNum }, entry,
                ).hack5120
                engine.hack5120 = hack5120

                if (defFile != null && binToLoad != null && binToLoad.isFile) {
                    loadMergedCarDefinitionsAndBin(engine, carDefs, defFile, binToLoad, baseBin, car.family, hack5120)
                }

                // Auto-attach logs from the target revision (or all revisions if none on target)
                val revLogs = if (revNum != null) engine.logStore.list(car.id, revNum).map { it.file } else emptyList()
                val initialLogs = revLogs.ifEmpty { engine.logStore.listCar(car).values.flatten().map { it.file } }
                val loadLogs = args.bool("load_logs", default = true)
                if (initialLogs.isNotEmpty() && loadLogs) {
                    AgentLogAndDynoService.setLogFiles(engine, initialLogs, replace = true)
                }
                engine.logsPicked = !loadLogs

                okObj {
                    put("action", "open_car")
                    put("car_id", car.id)
                    put("car_name", car.name)
                    put("family", car.family.name)
                    put("revision", revNum)
                    put("open_draft", engine.activeDraft?.let { revLabel(it.number) })
                    put("existing_draft", existingDraft?.let { revLabel(it.number) })
                    put("definition", defFile?.name)
                    put("maps_loaded", engine.mapList.size)
                    put("logs_loaded", engine.loadedLogFiles.size)
                }
            }

            "create_draft" -> {
                val carId = args.str("car_id") ?: engine.activeCarId
                if (carId != null) {
                    var car = engine.store.cars.value.firstOrNull { it.id == carId }
                        ?: throw IllegalArgumentException("Car not found: $carId")
                    val switchingCar = car.id != engine.activeCarId
                    val fromParent = args.int("from_revision")
                        ?: if (switchingCar) {
                            car.activeRevision
                                ?: car.revisions.firstOrNull { it.onTheCar }?.number
                                ?: car.revisions.maxOfOrNull { it.number }
                        } else {
                            engine.activeRevisionNumber
                        }
                    val dc = DraftCar(car.id, engine.store.carDir(car.id))
                    val existing = engine.draftService.draftOf(dc)
                    if (existing != null) car = openDraft(engine, car, dc, existing)
                    val draft = existing ?: engine.draftService.create(dc, fromParent = fromParent)
                    val hack5120 = storedHack5120(engine, car.id, draft.binFile)
                    if (switchingCar) {
                        engine.resetSessionState()
                        engine.activeCarId = car.id
                        engine.platform = car.family
                        engine.hack5120 = hack5120
                    }
                    engine.activeRevisionNumber = draft.parent
                    engine.standaloneDraftBin = null
                    // A draft just made reads with its own entry: [car] is from before it put that one in use.
                    val entry = if (existing != null) null
                        else car.effectiveLibrary().firstOrNull { it.id == draft.definitionId }
                            ?: car.definitionFor(draft.parent)
                    openCarBin(
                        engine, car, entry?.definitions ?: car.definitions,
                        draft.binFile, engine.store.revisionBin(car.id, draft.parent), hack5120,
                    )
                    engine.activeDraft = draft
                    okObj {
                        put("action", "create_draft")
                        put("mode", "project")
                        put("draft_number", draft.number)
                        put("parent_revision", draft.parent)
                        put("draft_bin", draft.binFile.absolutePath)
                        put("maps_loaded", engine.mapList.size)
                    }
                } else {
                    // Standalone draft copy so standalone BINs are never mutated in place.
                    val base = engine.baseBinFile ?: engine.activeBinFile
                        ?: throw IllegalArgumentException("Load an ECU BIN first via mxt_load_ecu or open a project car.")
                    val outFile = args.str("draft_path")?.let { File(it) }
                        ?: File(base.parentFile, "${base.nameWithoutExtension}.draft.bin")
                    require(outFile.canonicalFile != base.canonicalFile) {
                        "Refusing to create standalone draft at base BIN path '${base.absolutePath}'; choose a separate draft_path."
                    }
                    ProjectStore.copyVerified(base, outFile)
                    outFile.setWritable(true)
                    engine.standaloneDraftBin = outFile
                    engine.activeBinFile = outFile
                    reparseActiveBin(engine)
                    okObj {
                        put("action", "create_draft")
                        put("mode", "standalone")
                        put("base_bin", base.absolutePath)
                        put("draft_bin", outFile.absolutePath)
                        put("maps_loaded", engine.mapList.size)
                    }
                }
            }

            "diff_draft" -> diffDraft(engine)

            "finish_draft" -> {
                val name = args.reqStr("name")
                val carId = engine.activeCarId
                    ?: throw IllegalArgumentException(
                        "finish_draft requires an open project car; standalone drafts are already saved at ${engine.standaloneDraftBin?.absolutePath}"
                    )
                if (engine.activeDraft == null) {
                    return errorObj(
                        "No active draft attached in this session. Open the draft first before calling finish_draft.",
                        code = "no_draft",
                    )
                }
                val car = engine.store.cars.value.firstOrNull { it.id == carId }
                    ?: throw IllegalArgumentException("Active car not found: $carId")
                val dc = DraftCar(car.id, engine.store.carDir(car.id))
                val finished = engine.draftService.finish(dc, name)
                engine.activeDraft = null
                engine.activeRevisionNumber = finished.number
                engine.baseBinFile = finished.binFile
                engine.activeBinFile = finished.binFile
                reparseActiveBin(engine, storedHack5120(engine, car.id, finished.binFile))
                okObj {
                    put("action", "finish_draft")
                    put("revision_number", finished.number)
                    put("name", finished.name)
                    put("bin_path", finished.binFile.absolutePath)
                }
            }

            "discard_draft" -> {
                val carId = engine.activeCarId
                if (carId != null && engine.activeDraft != null) {
                    val car = engine.store.cars.value.first { it.id == carId }
                    val dc = DraftCar(car.id, engine.store.carDir(car.id))
                    val discarded = engine.draftService.discard(dc)
                    val parentNum = discarded?.parent ?: engine.activeDraft!!.parent
                    val parentBin = engine.store.revisionBin(car.id, parentNum)
                    engine.activeDraft = null
                    engine.activeRevisionNumber = parentNum
                    openCarBin(
                        engine, car, car.definitionFor(parentNum)?.definitions ?: car.definitions,
                        parentBin, parentBin, storedHack5120(engine, car.id, parentBin),
                    )
                    okObj {
                        put("action", "discard_draft")
                        put("reverted_to_bin", parentBin.absolutePath)
                    }
                } else if (engine.standaloneDraftBin != null) {
                    val old = engine.standaloneDraftBin!!
                    old.delete()
                    engine.standaloneDraftBin = null
                    engine.activeBinFile = engine.baseBinFile
                    reparseActiveBin(engine)
                    okObj {
                        put("action", "discard_draft")
                        put("deleted_draft", old.absolutePath)
                    }
                } else {
                    errorObj("No open draft to discard", code = "no_draft")
                }
            }

            else -> errorObj(
                "Unknown project action '$action'. Use: list_cars, open_car, create_draft, diff_draft, finish_draft, discard_draft"
            )
        }
    }

    /**
     * Opens the draft a car already has as the app does, with its own definition and that one's map assignments in
     * use, so [DraftService.finish] records it. A draft from before definitions were recorded that is the working BIN
     * keeps the one in use. Returns the car as the store then has it.
     */
    private fun openDraft(engine: MxTAgentEngine, car: Car, dc: DraftCar, draft: Draft): Car {
        val isWorkingBin = car.workingBin?.let { dc.isDraftBin(File(it)) } == true
        if (draft.definitionId != null || !isWorkingBin) engine.draftService.open(dc)
        return engine.store.cars.value.first { it.id == car.id }
    }

    fun diffDraft(engine: MxTAgentEngine): JsonObject {
        val base = engine.baseBinFile ?: return errorObj("No base BIN loaded", code = "no_base_bin")
        val cand = engine.writableDraftBin() ?: engine.activeBinFile ?: return errorObj("No draft BIN open", code = "no_draft")
        if (base.canonicalFile == cand.canonicalFile) {
            return okObj {
                put("changed_bytes", 0)
                put("map_changes", JsonArray(emptyList()))
                put("note", "Active BIN is identical to base BIN (no draft modifications yet).")
            }
        }
        val bBytes = base.readBytes()
        val cBytes = cand.readBytes()
        var diffCount = 0
        val minLen = minOf(bBytes.size, cBytes.size)
        for (i in 0 until minLen) if (bBytes[i] != cBytes[i]) diffCount++
        diffCount += abs(bBytes.size - cBytes.size)

        val baseMaps = java.io.FileInputStream(base).use { BinParser.parseToList(it, engine.tableDefs) }
        val candMaps = java.io.FileInputStream(cand).use { BinParser.parseToList(it, engine.tableDefs) }

        fun isAxisHelper(d: TableDefinition): Boolean {
            val n = d.tableName.trim().lowercase(Locale.ROOT)
            val desc = d.tableDescription.trim().lowercase(Locale.ROOT)
            return desc == "x axis" || desc == "y axis" ||
                n.startsWith("axis:") || n.endsWith(" axis") || n.contains(" addr")
        }
        data class StorageKey(val zAddr: Int, val cellCount: Int)
        data class TableDiffEntry(
            val def: TableDefinition,
            val cellsChanged: Int,
            val totalCells: Int,
            val axesChanged: Boolean,
            val maxSignedDelta: Double,
            val meanSignedDelta: Double
        )

        fun computeDiffEntry(
            def: TableDefinition,
            bMap: domain.math.map.Map3d,
            cMap: domain.math.map.Map3d
        ): TableDiffEntry? {
            val rows = minOf(bMap.zAxis.size, cMap.zAxis.size)
            val cols = minOf(bMap.zAxis.firstOrNull()?.size ?: 0, cMap.zAxis.firstOrNull()?.size ?: 0)
            if (rows == 0 || cols == 0) return null
            // Base and candidate decode identical bytes through the same TableDefinition equation,
            // so unchanged cells have exact 0.0 delta; 1e-9 catches fine-LSB tables like KFURL (2.29e-6).
            val tol = 1e-9
            var changedCells = 0
            var totalCells = 0
            var maxSignedDelta = 0.0
            var sumDelta = 0.0
            for (r in 0 until rows) {
                for (c in 0 until cols) {
                    val va = bMap.zAxis[r][c]
                    val vb = cMap.zAxis[r][c]
                    if (!va.isFinite() || !vb.isFinite()) continue
                    totalCells++
                    val d = vb - va
                    if (abs(d) > tol) {
                        changedCells++
                        sumDelta += d
                        if (abs(d) > abs(maxSignedDelta)) maxSignedDelta = d
                    }
                }
            }
            val xAxisChanged = bMap.xAxis.size == cMap.xAxis.size &&
                bMap.xAxis.indices.any { abs(cMap.xAxis[it] - bMap.xAxis[it]) > 1e-6 }
            val yAxisChanged = bMap.yAxis.size == cMap.yAxis.size &&
                bMap.yAxis.indices.any { abs(cMap.yAxis[it] - bMap.yAxis[it]) > 1e-6 }
            if (changedCells == 0 && !xAxisChanged && !yAxisChanged) return null
            val meanDelta = if (changedCells > 0) sumDelta / changedCells else 0.0
            return TableDiffEntry(
                def = def,
                cellsChanged = changedCells,
                totalCells = totalCells,
                axesChanged = xAxisChanged || yAxisChanged,
                maxSignedDelta = maxSignedDelta,
                meanSignedDelta = meanDelta
            )
        }

        val byStorage = LinkedHashMap<StorageKey, MutableList<Pair<Pair<TableDefinition, domain.math.map.Map3d>, domain.math.map.Map3d>>>()
        val pairCount = minOf(baseMaps.size, candMaps.size)
        for (i in 0 until pairCount) {
            val (def, bMap) = baseMaps[i]
            val cMap = candMaps[i].second
            if (isAxisHelper(def)) continue
            val rows = bMap.zAxis.size
            val cols = bMap.zAxis.firstOrNull()?.size ?: 0
            val key = StorageKey(zAddr = def.zAxis.address, cellCount = rows * cols)
            byStorage.getOrPut(key) { mutableListOf() }.add((def to bMap) to cMap)
        }

        val allChanges = mutableListOf<TableDiffEntry>()
        for ((_, group) in byStorage) {
            val canonical = group.filterNot { MxTAgentEngine.isDisplayAlias(it.first.first) }.ifEmpty { group }
            val entries = canonical.mapNotNull { (defAndBase, cMap) ->
                computeDiffEntry(defAndBase.first, defAndBase.second, cMap)
            }
            val chosen = entries.firstOrNull { it.axesChanged } ?: entries.firstOrNull()
            if (chosen != null) allChanges += chosen
        }
        allChanges.sortBy { it.def.zAxis.address }

        return okObj {
            put("base_bin", base.absolutePath)
            put("draft_bin", cand.absolutePath)
            put("changed_bytes", diffCount)
            put("changed_maps_count", allChanges.size)
            putJsonArray("map_changes") {
                for (ch in allChanges) {
                    addJsonObject {
                        put("map", ch.def.tableName)
                        put("unit", ch.def.zAxis.unit)
                        put("address_hex", "0x${ch.def.zAxis.address.toString(16)}")
                        put("changed_cells", ch.cellsChanged)
                        put("total_cells", ch.totalCells)
                        put("axis_changed", ch.axesChanged)
                        put("max_signed_delta", num(ch.maxSignedDelta, 4))
                        put("mean_signed_delta", num(ch.meanSignedDelta, 4))
                    }
                }
            }
        }
    }

    fun loadEcu(engine: MxTAgentEngine, args: JsonObject): JsonObject {
        val defPath = args.reqStr("definition_path")
        val binPath = args.reqStr("bin_path")
        val defFile = File(defPath)
        val binFile = File(binPath)
        require(defFile.isFile) { "Definition file not found: $defPath" }
        require(binFile.isFile) { "BIN file not found: $binPath" }

        val plat = args.str("platform")?.let { parsePlatform(it) } ?: inferPlatform(defFile, binFile)
        val is5120 = args.bool("hack_5120", default = false)

        if (args.bool("create_draft", default = false)) {
            val draftPath = args.str("draft_path")?.let { File(it) }
                ?: File(binFile.parentFile, "${binFile.nameWithoutExtension}.draft.bin")
            require(draftPath.canonicalFile != binFile.canonicalFile) {
                "Refusing to create standalone draft at base BIN path '${binFile.absolutePath}'; choose a separate draft_path."
            }
        }

        engine.resetSessionState()
        engine.activeCarId = null
        engine.dynoProfile = VehicleDynoProfile.defaultFor(plat)

        val pair = loadDefinitionsAndBin(engine, defFile, binFile, binFile, plat, is5120)

        if (args.bool("create_draft", default = false)) {
            val draftPath = args.str("draft_path")?.let { File(it) }
                ?: File(binFile.parentFile, "${binFile.nameWithoutExtension}.draft.bin")
            ProjectStore.copyVerified(binFile, draftPath)
            draftPath.setWritable(true)
            engine.standaloneDraftBin = draftPath
            engine.activeBinFile = draftPath
            reparseActiveBin(engine)
        }

        val hint5120 = if (ecu.registry.EcuModules.forPlatform(engine.platform).workflow.capabilities.has5120Hack) {
            Hack5120Mode.detectHintFromBin(engine.mapList)
        } else null

        val warning = if (plat == EcuPlatform.ME7 && "hack_5120" in args) {
            when {
                is5120 && pair.binary == CalibrationPlatform.STOCK -> "The stock BIN takes precedence over hack_5120."
                !is5120 && pair.binary == CalibrationPlatform.ME7_5120 -> "The 5120 BIN takes precedence over hack_5120."
                else -> null
            }
        } else null

        return okObj {
            put("bin", binFile.absolutePath)
            put("draft_bin", engine.standaloneDraftBin?.absolutePath)
            put("definition", defFile.absolutePath)
            put("definition_format", engine.definitionFormat)
            put("platform", engine.platform.name)
            put("hack_5120", engine.hack5120)
            put("hack_5120_detected_hint", hint5120)
            warning?.let { put("warning", it) }
            put("definitions_count", engine.tableDefs.size)
            put("maps_parsed", engine.mapList.size)
            putJsonArray("key_maps_found") {
                val keys = ecu.registry.EcuModules.forPlatform(engine.platform).mapCatalog.agentKeyMapNames
                for (k in keys) {
                    if (engine.findMap(k) != null) add(k)
                }
            }
        }
    }

    fun loadDefinitionsAndBin(
        engine: MxTAgentEngine,
        defFile: File,
        binFile: File,
        baseBin: File?,
        plat: EcuPlatform,
        is5120: Boolean,
    ): PlatformPair {
        val ext = defFile.extension.lowercase(Locale.ROOT)
        var withheld = emptyList<WithheldCsvMap>()
        val defs: List<TableDefinition> = when (ext) {
            "xdf" -> FileInputStream(defFile).use { XdfParser.parseToList(it).second }
            "kp" -> KpDefinitionAdapter.toTableDefinitions(KpHintParser.parseFileDefinitions(defFile))
            "a2l" -> A2lParser.parse(defFile).toTableDefinitions()
            "csv" -> WinOlsCsvDefinitionAdapter.convert(WinOlsCsvParser.parseFile(defFile))
                .also { withheld = it.withheld }.tables
            else -> throw IllegalArgumentException("Unsupported definition extension '.$ext' (supported: .xdf, .kp, .a2l, .csv)")
        }
        return applyLoadedDefinitionsAndBin(
            engine = engine,
            defs = defs,
            primaryDefFile = defFile,
            defFormat = ext,
            binFile = binFile,
            baseBin = baseBin,
            plat = plat,
            is5120 = is5120,
            withheld = withheld,
        )
    }

    /**
     * Merges all configured [CarDefinitions] in ADR 0003 / Rule D2 priority order (`XDF > CSV > KP > A2L`)
     * via [BinParser.mergeDefinitionsWithReasons], matching [data.repository.StoreCalibrationRepository].
     */
    private fun loadMergedCarDefinitionsAndBin(
        engine: MxTAgentEngine,
        carDefs: CarDefinitions,
        primaryDefFile: File,
        binFile: File,
        baseBin: File?,
        plat: EcuPlatform,
        is5120: Boolean,
    ) {
        val xdfFile = carDefs.xdf?.let { File(it) }?.takeIf { it.isFile }
        val csvFile = carDefs.winOlsCsv?.let { File(it) }?.takeIf { it.isFile }
        val kpFile = carDefs.kp?.let { File(it) }?.takeIf { it.isFile }
        val a2lFile = carDefs.a2l?.let { File(it) }?.takeIf { it.isFile }

        var firstErr: Throwable? = null
        val xdfDefs = if (xdfFile != null) {
            runCatching { FileInputStream(xdfFile).use { XdfParser.parseToList(it).second } }
                .onFailure { if (firstErr == null) firstErr = it }
                .getOrDefault(emptyList())
        } else emptyList()
        val csvDefs = if (csvFile != null) {
            runCatching { WinOlsCsvParser.parseFile(csvFile) }
                .onFailure { if (firstErr == null) firstErr = it }
                .getOrDefault(emptyList())
        } else emptyList()
        val kpDefs = if (kpFile != null) {
            runCatching { KpHintParser.parseFileDefinitions(kpFile) }
                .onFailure { if (firstErr == null) firstErr = it }
                .getOrDefault(emptyList())
        } else emptyList()
        val a2lDefs = if (a2lFile != null) {
            runCatching { A2lParser.parse(a2lFile).toTableDefinitions() }
                .onFailure { if (firstErr == null) firstErr = it }
                .getOrDefault(emptyList())
        } else emptyList()

        val (tables, withheld) = BinParser.mergeDefinitionsWithReasons(xdfDefs, csvDefs, kpDefs, a2lDefs)
        val merged = ProjectPlatforms.withPressureViews(tables, xdfDefs)
        if (merged.isEmpty() && firstErr != null) throw firstErr!!
        val formats = listOfNotNull(
            "xdf".takeIf { xdfFile != null },
            "csv".takeIf { csvFile != null },
            "kp".takeIf { kpFile != null },
            "a2l".takeIf { a2lFile != null },
        ).joinToString("+").ifEmpty { primaryDefFile.extension.lowercase(Locale.ROOT) }
        applyLoadedDefinitionsAndBin(
            engine = engine,
            defs = merged,
            primaryDefFile = primaryDefFile,
            defFormat = formats,
            binFile = binFile,
            baseBin = baseBin,
            plat = plat,
            is5120 = is5120,
            withheld = withheld,
            carDefs = carDefs,
        )
    }

    private fun applyLoadedDefinitionsAndBin(
        engine: MxTAgentEngine,
        defs: List<TableDefinition>,
        primaryDefFile: File,
        defFormat: String,
        binFile: File,
        baseBin: File?,
        plat: EcuPlatform,
        is5120: Boolean,
        withheld: List<WithheldCsvMap>,
        carDefs: CarDefinitions? = null,
    ): PlatformPair {
        val platforms = readBin(engine, defs, carDefs, binFile, plat, is5120)
        engine.withheldMaps = withheld
        engine.definitionFile = primaryDefFile
        engine.definitionFormat = defFormat
        engine.baseBinFile = baseBin ?: binFile
        engine.pendingProposals.clear()
        return platforms
    }

    /** Puts [binFile] in use as [defs], the tables of [carDefs], read it: its platform decides which maps are shown. */
    private fun readBin(
        engine: MxTAgentEngine,
        defs: List<TableDefinition>,
        carDefs: CarDefinitions?,
        binFile: File,
        plat: EcuPlatform,
        is5120: Boolean,
    ): PlatformPair {
        val car = engine.loadedCar(carDefs)
        val med17Car = car?.takeIf { plat == EcuPlatform.MED17 }
        val library = med17Car?.let { ProjectPlatforms.librarySwitchDefinitions(it, binFile) }.orEmpty()
        val platforms = PlatformPair(
            CalibrationPlatformService.definition(plat, defs),
            CalibrationPlatformService.binary(plat, binFile, defs, med17Car?.let(ProjectPlatforms::ds1LibraryDefinitions).orEmpty()),
        )
        val binary = if (plat == EcuPlatform.MED17) {
            CalibrationPlatformService.effectiveMed17Binary(platforms, car?.setup?.calibrationStrategy)
        } else platforms.binary
        val hidden = if (plat == EcuPlatform.MED17 && binary == CalibrationPlatform.STOCK) {
            defs.filterTo(hashSetOf(), CalibrationPlatformService::isMed17SwitchDefinition)
        } else emptySet()
        val visible = when {
            plat == EcuPlatform.MED17 && binary == CalibrationPlatform.MED17_DS1 -> (defs + library).distinct()
            hidden.isNotEmpty() -> defs.filterNot { it in hidden }
            else -> defs
        }
        val bytes = binFile.readBytes()
        val parsed = BinParser.parseToList(bytes.inputStream(), visible)
        engine.activeBinFile = binFile
        engine.platform = plat
        engine.hack5120 = plat == EcuPlatform.ME7 && CalibrationPlatformService.effectiveHack5120(platforms.binary, car = is5120)
        engine.binaryPlatform = platforms.binary
        val resolved = ResolvedProjectPlatform(platforms, engine.hack5120, binary)
        engine.resolvedPlatform = resolved
        engine.resolvedModule = resolved.module(plat)
        engine.excludedDefinitions = if (hidden.isEmpty()) emptySet()
            else defs.zip(InlineLayout.resolve(bytes, defs).definitions).filter { (own, _) -> own in hidden }.map { it.second }.toSet()
        engine.definitionTables = defs
        engine.tableDefs = InlineLayout.onEcuAxes(bytes, visible)
        engine.mapList = withoutRedundantPressureViews(engine, parsed)
        engine.loadedCarDefinitions = carDefs
        // [visible] has the tables of [library] after its own.
        engine.joinedDefinitions = if (binary != CalibrationPlatform.MED17_DS1) emptySet()
            else parsed.drop(defs.distinct().size).mapTo(HashSet()) { it.first }
        readAxisFamilies(engine, bytes)
        return platforms
    }

    /** Opens [bin], the draft or a revision of [car], with [definitions], the ones it goes with. */
    private fun openCarBin(
        engine: MxTAgentEngine,
        car: Car,
        definitions: CarDefinitions,
        bin: File,
        baseBin: File,
        hack5120: Boolean,
    ) {
        val before = engine.hack5120
        val defFile = primaryFile(definitions)
        if (defFile != null && bin.isFile && definitions.normalized() != engine.loadedCarDefinitions?.normalized()) {
            loadMergedCarDefinitionsAndBin(engine, definitions, defFile, bin, baseBin, car.family, hack5120)
            followHack5120(engine, before)
        } else {
            engine.baseBinFile = baseBin
            engine.activeBinFile = bin
            reparseActiveBin(engine, hack5120)
        }
    }

    /** The maps of each axis over every definition of the open car, from the bytes the open maps were read from. */
    private fun readAxisFamilies(engine: MxTAgentEngine, bytes: ByteArray) {
        val car = engine.loadedCar()
        val platform = engine.resolvedPlatform
        if (car == null && engine.platform == EcuPlatform.MED17) {
            val module = engine.ecuModule
            val workflow = module.workflow
            val active = engine.definitionsInBin
            val binary = platform?.effectiveMed17Binary ?: engine.binaryPlatform
            engine.axisFamilies = AxisFamilies(
                inUse = engine.mapList,
                bytes = bytes,
                hasUnlistedCopies = workflow.unlistedCopiesOf ?: { false },
                isIgnition = { workflow.range?.kindOf?.invoke(it) == RangeMapKind.IGNITION },
                refusal = { definition ->
                    module.calibrationStrategies?.platformWriteRefusal(binary, active + definition, listOf(definition))
                },
            )
            return
        }
        val foreign = if (car == null || platform?.effectiveMed17Binary != CalibrationPlatform.MED17_DS1) emptySet()
            else ProjectPlatforms.foreignSwitchDefinitions(car, engine.activeBinFile)
        engine.axisFamilies = if (car == null || platform == null) AxisFamilies.NONE
            else engine.carFamilies.families(
                car, engine.mapList,
                engine.carFamilies.read(
                    car, bytes, joined = engine.joinedDefinitions, foreign = foreign,
                    unjudged = if (platform.effectiveMed17Binary != CalibrationPlatform.MED17_DS1) emptySet()
                        else ProjectPlatforms.unjudgedSwitchDefinitions(car, bytes),
                ),
                platform,
            )
    }

    /** The 5120-hack mode set on [bin], a revision or the draft of car [carId], as the store has it now. */
    private fun storedHack5120(engine: MxTAgentEngine, carId: String, bin: File): Boolean {
        val car = engine.store.cars.value.first { it.id == carId }
        return engine.store.hack5120Of(car, bin) ?: ProjectPlatforms.resolve(car, bin).hack5120
    }

    /** Reads the open BIN again. [hack5120] is the mode set for it when another BIN was opened; null keeps the mode in use. */
    fun reparseActiveBin(engine: MxTAgentEngine, hack5120: Boolean? = null) {
        val before = engine.hack5120
        if (hack5120 != null) engine.hack5120 = hack5120
        val bin = engine.activeBinFile?.takeIf { it.isFile } ?: return
        if (engine.platform == EcuPlatform.MED17 && engine.definitionFile != null) {
            // Another BIN can be of the other kind, stock or DS1, and a stock one can hide every table of its definition.
            readBin(engine, engine.definitionTables, engine.loadedCarDefinitions, bin, engine.platform, is5120 = false)
        } else {
            if (engine.tableDefs.isEmpty()) return
            val bytes = bin.readBytes()
            val parsed = BinParser.parseToList(bytes.inputStream(), engine.tableDefs)
            if (engine.platform == EcuPlatform.ME7) {
                engine.binaryPlatform = CalibrationPlatformService.binary(engine.platform, bin, engine.tableDefs)
                engine.hack5120 = CalibrationPlatformService.effectiveHack5120(engine.binaryPlatform, car = hack5120 ?: before)
            }
            engine.mapList = withoutRedundantPressureViews(engine, parsed)
            readAxisFamilies(engine, bytes)
        }
        followHack5120(engine, before)
    }

    /** The Setup pick distinguishes named views; identical picks use the open BIN's pressure scale. */
    private fun withoutRedundantPressureViews(
        engine: MxTAgentEngine,
        parsed: List<Pair<TableDefinition, Map3d>>,
    ): List<Pair<TableDefinition, Map3d>> {
        if (engine.platform != EcuPlatform.ME7 || engine.activeCar() == null) return parsed
        val assignments = engine.mapAssignments()
        val supported = if (engine.hack5120) CalibrationPlatform.ME7_5120 else CalibrationPlatform.STOCK
        val groups = parsed.mapNotNull { (definition, _) ->
            CalibrationPlatformService.me7Symbol(definition)?.let { it to definition }
        }.groupBy({ (symbol, definition) -> symbol to definition.zAxis.address }, { it.second })
        val redundant = groups.flatMap { (key, group) ->
            val slot = if (key.first == "KFURL") CalibrationMapSlot.KFURL else CalibrationMapSlot.KFPRG
            val assignment = assignments[slot.storageKey]
            val picked = group.singleOrNull {
                assignment?.assigned == true &&
                    it.tableName == assignment.title.orEmpty() &&
                    it.tableDescription == assignment.description.orEmpty() &&
                    it.zAxis.unit == assignment.unit.orEmpty()
            }
            if (picked != null) group - picked
            else {
                val scales = group.groupBy(CalibrationPlatformService::me7View)
                if (CalibrationPlatform.STOCK in scales && CalibrationPlatform.ME7_5120 in scales) {
                    group - scales.getValue(supported).toSet()
                } else emptyList()
            }
        }.toSet()
        return if (redundant.isEmpty()) parsed else parsed.filterNot { it.first in redundant }
    }

    /** Loaded logs that belong to no revision follow the open BIN. */
    private fun followHack5120(engine: MxTAgentEngine, before: Boolean) {
        if (engine.hack5120 != before) AgentLogAndDynoService.setLogFiles(engine, emptyList(), replace = false)
    }

    private fun primaryFile(definitions: CarDefinitions): File? =
        with(definitions) { listOfNotNull(xdf, winOlsCsv, kp, a2l) }.map(::File).firstOrNull { it.isFile }

    private fun parsePlatform(raw: String): EcuPlatform = when (raw.trim().uppercase(Locale.ROOT)) {
        "ME7", "ME7.1", "ME7.5" -> EcuPlatform.ME7
        "MED17", "MED17.1", "MED17.1.62", "DS1" -> EcuPlatform.MED17
        "MED9", "MED9.1" -> EcuPlatform.MED9
        "MOTRONIC", "M3.5", "M3.8" -> EcuPlatform.MOTRONIC
        else -> throw IllegalArgumentException("Unknown platform '$raw' (use ME7, MED17, MED9, MOTRONIC)")
    }

    private fun inferPlatform(defFile: File, binFile: File): EcuPlatform {
        val hint = "${defFile.name} ${binFile.name}".uppercase(Locale.ROOT)
        return when {
            hint.contains("MED17") || hint.contains("404E") || hint.contains("DAZA") || hint.contains("RS3") -> EcuPlatform.MED17
            hint.contains("MED9") -> EcuPlatform.MED9
            hint.contains("M3") || hint.contains("06A906018") -> EcuPlatform.MOTRONIC
            else -> EcuPlatform.ME7
        }
    }
}

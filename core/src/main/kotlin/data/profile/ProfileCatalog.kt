package data.profile

import data.contract.Me7LogFileContract
import data.contract.Med17LogFileContract
import data.parser.xdf.TableDefinition
import data.project.Car
import data.project.CarSetup
import data.project.MapAssignment
import domain.math.map.Map3d
import domain.model.calibration.MapSlotResolver
import domain.port.CalibrationMapSlot
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import java.io.File

/**
 * Pure, instance-scoped catalog of bundled and user-loaded [ConfigurationProfile]s plus
 * stateless map-reference resolution and profile application helpers.
 *
 * Replaces the legacy `ProfileManager` global singleton with zero `java.util.prefs` or
 * `CurrentProject` dependencies.
 */
class ProfileCatalog(
    initialDefaults: List<ConfigurationProfile> = bundledProfiles,
) {

    data class ResolvedProfileMaps(
        val resolvedMaps: Map<String, MapAssignment>,
        val resolvedKfzwSwitch: List<MapDefinitionRef>,
        val unresolvedMapsBySlotId: Map<String, MapDefinitionRef>,
        val unresolvedKfzwSwitch: List<MapDefinitionRef>,
    )

    private val _defaultProfiles = MutableStateFlow(initialDefaults)
    val defaultProfiles: StateFlow<List<ConfigurationProfile>> = _defaultProfiles.asStateFlow()

    private val _userProfiles = MutableStateFlow<List<ConfigurationProfile>>(emptyList())
    val userProfiles: StateFlow<List<ConfigurationProfile>> = _userProfiles.asStateFlow()

    val allProfiles: List<ConfigurationProfile> get() = _defaultProfiles.value + _userProfiles.value

    fun addUserProfile(profile: ConfigurationProfile) {
        _userProfiles.value = _userProfiles.value.filter { it.name != profile.name } + profile
    }

    /** The profile recorded on [car], or the family's first bundled default when `car.profileName == null`. */
    fun profileFor(car: Car): ConfigurationProfile? =
        profileFor(car, _defaultProfiles.value, _userProfiles.value)

    /** Map references of [car]'s active profile, keyed by `CalibrationMapSlot.storageKey`. */
    fun profileRefsFor(car: Car): Pair<Map<String, MapDefinitionRef>, List<MapDefinitionRef>> {
        val profile = profileFor(car) ?: return emptyMap<String, MapDefinitionRef>() to emptyList()
        val maps = linkedMapOf<String, MapDefinitionRef>()
        for ((key, ref) in profile.mapDefinitions) {
            val slot = CalibrationMapSlot.fromProfileKey(key) ?: continue
            maps[slot.storageKey] = ref
        }
        return maps to profile.multiMapDefinitions["KFZW_SWITCH"].orEmpty()
    }

    companion object {
        val bundledProfiles: List<ConfigurationProfile> by lazy { loadBundledProfiles() }

        /** Resolve the settings a car reads without materializing them in Setup. */
        fun effectiveSettingsFor(
            car: Car,
            defaults: List<ConfigurationProfile>,
            users: List<ConfigurationProfile>,
        ): ConfigurationProfile? {
            car.setup.settings?.let { return it }
            if (car.profileName == null || car.profileName == Car.NO_PROFILE) return null
            return car.profileFrom(defaults, users)?.let { normalizeSettingsFromProfile(it, existing = null) }
        }

        private val mapQualifier = Regex("""\(MAIN\)|\b(Gasoline|Ethanol)\s+\d+\b""", RegexOption.IGNORE_CASE)
        private val fuelSlotQualifier = Regex("""\b(Gasoline|Ethanol)\s+(\d+)\b""", RegexOption.IGNORE_CASE)
        private val parenthesizedBoschId = Regex("""\(([A-Z][A-Z0-9_]{2,})\)""")
        private val boschSymbolPattern = Regex("""^[A-Z][A-Z0-9_]{2,}$""")

        private val legacyPerCylinderDisplacements = setOf(0.4496, 0.45, 0.496, 0.4453)

        private val json = Json {
            prettyPrint = true
            ignoreUnknownKeys = true
            encodeDefaults = true
        }

        val recognizedMapKeys: Set<String> get() = CalibrationMapSlot.recognizedProfileKeys

        val auxiliaryMapDefinitionKeys: Set<String> = setOf(
            "PFI_SPLIT_WARM",
            "PFI_SPLIT_MID",
            "PFI_SPLIT_COLD",
            "KFZWOP_GDI",
            "KFZWOP_PFI",
            "KFZWOP_GDIPFI",
            "KFLDRPRECTL",
            "KFLDRQ0H",
            "KFLDRQ1H",
            "KFLDRQ2H",
            "KFLDRQ0LC",
            "KFLDRQ1LC",
            "KFLDRQ2LC",
        )

        fun unrecognizedMapKeys(profile: ConfigurationProfile): Set<String> =
            profile.mapDefinitions.keys - recognizedMapKeys - auxiliaryMapDefinitionKeys

        fun totalDisplacement(displacement: Double, cylinders: Int): Double =
            if (cylinders >= 1 && displacement in legacyPerCylinderDisplacements) displacement * cylinders else displacement

        fun profileFor(
            car: Car,
            defaults: List<ConfigurationProfile>,
            users: List<ConfigurationProfile>,
        ): ConfigurationProfile? = car.profileFrom(defaults, users)

        /**
         * Resolves a profile [ref] against [tableDefs] using 5-tier Bosch-aware matching.
         * Live variant disambiguation happens at read time via [MapSlotResolver.liveVariant].
         */
        fun resolveMapRef(ref: MapDefinitionRef, tableDefs: List<TableDefinition>): TableDefinition? {
            fun unitMatches(def: TableDefinition): Boolean =
                ref.unit.isNotBlank() && ref.unit.equals(def.zAxis.unit, ignoreCase = true)

            fun preferUnit(list: List<TableDefinition>): List<TableDefinition> =
                if (ref.unit.isBlank()) list else list.filter(::unitMatches) + list.filterNot(::unitMatches)

            fun isBoschSymbolToken(token: String): Boolean {
                if (token.length < 3) return false
                if (token.contains('_')) return token.all { it.isLetterOrDigit() || it == '_' || it == '.' || it == '[' || it == ']' }
                return boschSymbolPattern.matches(token)
            }

            fun qualifiersCompatible(
                refText: String,
                defText: String,
                allowSlot0UnqualifiedFallback: Boolean = false
            ): Boolean {
                val refMain = refText.contains("(MAIN)", ignoreCase = true)
                if (refMain && !defText.contains("(MAIN)", ignoreCase = true)) return false
                val refFuel = fuelSlotQualifier.find(refText)
                if (refFuel != null) {
                    val defFuel = fuelSlotQualifier.find(defText)
                    if (defFuel == null) {
                        val isGasoline0 = refFuel.groupValues[1].equals("Gasoline", ignoreCase = true) &&
                            refFuel.groupValues[2] == "0"
                        return allowSlot0UnqualifiedFallback && isGasoline0
                    }
                    if (!refFuel.groupValues[1].equals(defFuel.groupValues[1], ignoreCase = true)) return false
                    if (refFuel.groupValues[2] != defFuel.groupValues[2]) return false
                }
                return true
            }

            val refFullText = "${ref.tableName} ${ref.tableDescription}"
            val t1 = tableDefs.filter { def ->
                ref.tableName == def.tableName &&
                    ref.tableDescription == def.tableDescription &&
                    ref.unit == def.zAxis.unit
            }
            val t2 = preferUnit(tableDefs.filter { def -> ref.tableName == def.tableName })

            fun dropsQualifier(def: TableDefinition): Boolean =
                ref.tableName.startsWith(def.tableName, ignoreCase = true) &&
                    mapQualifier.containsMatchIn(ref.tableName.substring(def.tableName.length))

            fun boundaryPrefix(longer: String, shorter: String): Boolean =
                longer.startsWith(shorter, ignoreCase = true) &&
                    (longer.length == shorter.length ||
                        (!longer[shorter.length].isLetterOrDigit() && longer[shorter.length] != '_'))

            val parenIds = parenthesizedBoschId.findAll(ref.tableName).map { it.groupValues[1] }.toList()
            val t3 = preferUnit(tableDefs.filter { def ->
                val defFullText = "${def.tableName} ${def.tableDescription}"
                val prefixMatch = boundaryPrefix(def.tableName, ref.tableName) ||
                    (boundaryPrefix(ref.tableName, def.tableName) && !dropsQualifier(def))
                val parenMatch = parenIds.any { id -> def.tableName.equals(id, ignoreCase = true) }
                (prefixMatch || parenMatch) && qualifiersCompatible(refFullText, defFullText)
            })

            val refDescPrefix = ref.tableDescription.split(" ").firstOrNull()?.trim() ?: ""
            val t4 = if (isBoschSymbolToken(refDescPrefix)) {
                preferUnit(tableDefs.filter { def ->
                    val defDescPrefix = def.tableDescription.split(" ").firstOrNull()?.trim() ?: ""
                    val defFullText = "${def.tableName} ${def.tableDescription}"
                    refDescPrefix.equals(defDescPrefix, ignoreCase = true) &&
                        qualifiersCompatible(refFullText, defFullText, allowSlot0UnqualifiedFallback = true) &&
                        (ref.unit.isEmpty() || def.zAxis.unit.isEmpty() || ref.unit.equals(def.zAxis.unit, ignoreCase = true))
                })
            } else emptyList()

            val t5 = preferUnit(tableDefs.filter { def ->
                val defFullText = "${def.tableName} ${def.tableDescription}"
                (def.tableName.startsWith(ref.tableName, ignoreCase = true) ||
                    (ref.tableName.startsWith(def.tableName, ignoreCase = true) && !dropsQualifier(def))) &&
                    qualifiersCompatible(refFullText, defFullText)
            })
            (t1 + t2 + t3).firstOrNull()?.let { return it }
            t4.firstOrNull()?.let { first ->
                val ambiguous = t4.any {
                    it.tableName == first.tableName && it.zAxis.unit == first.zAxis.unit &&
                        it.zAxis.address != first.zAxis.address
                }
                return if (ambiguous) null else first
            }
            return t5.firstOrNull()
        }

        /** Pure map-slot resolution of [profile] against [tableDefs]. */
        fun resolveProfileMaps(
            profile: ConfigurationProfile,
            tableDefs: List<TableDefinition>,
            existingMaps: Map<String, MapAssignment> = emptyMap(),
            existingKfzwSwitch: List<MapDefinitionRef> = emptyList(),
        ): ResolvedProfileMaps {
            val nextMaps = existingMaps.toMutableMap()
            val unresolved = linkedMapOf<String, MapDefinitionRef>()
            val resolvedSlots = HashSet<String>()

            for ((key, ref) in profile.mapDefinitions) {
                val slot = CalibrationMapSlot.fromProfileKey(key) ?: continue
                val matched = resolveMapRef(ref, tableDefs)
                if (matched != null) {
                    nextMaps[slot.storageKey] = MapAssignment(
                        title = matched.tableName,
                        description = matched.tableDescription,
                        unit = matched.zAxis.unit,
                    )
                    resolvedSlots.add(slot.storageKey)
                    unresolved.remove(slot.storageKey)
                } else if (slot.storageKey !in resolvedSlots) {
                    nextMaps.remove(slot.storageKey)
                    unresolved[slot.storageKey] = ref
                }
            }

            val switchRefs = profile.multiMapDefinitions["KFZW_SWITCH"]
            val nextSwitch = mutableListOf<MapDefinitionRef>()
            val unresolvedSwitch = mutableListOf<MapDefinitionRef>()
            if (switchRefs != null) {
                for (ref in switchRefs) {
                    val matched = resolveMapRef(ref, tableDefs)
                    if (matched != null) {
                        nextSwitch += MapDefinitionRef(
                            tableName = matched.tableName,
                            tableDescription = matched.tableDescription,
                            unit = matched.zAxis.unit,
                        )
                    } else {
                        unresolvedSwitch += ref
                    }
                }
            } else {
                nextSwitch += existingKfzwSwitch
            }

            return ResolvedProfileMaps(
                resolvedMaps = nextMaps,
                resolvedKfzwSwitch = nextSwitch,
                unresolvedMapsBySlotId = unresolved,
                unresolvedKfzwSwitch = unresolvedSwitch,
            )
        }

        /** Merge [profile]'s numeric settings and log headers onto a normalized [ConfigurationProfile] for [CarSetup.settings]. */
        fun normalizeSettingsFromProfile(
            profile: ConfigurationProfile,
            existing: ConfigurationProfile? = null,
            bringDefaultDualInjection: Boolean = false,
        ): ConfigurationProfile {
            val baseMe7 = existing?.logHeaders?.toMutableMap()
                ?: Me7LogFileContract.Header.entries.associateTo(linkedMapOf()) { it.name to it.defaultHeader }
            for ((k, v) in profile.logHeaders) {
                if (Me7LogFileContract.Header.entries.any { it.name == k }) baseMe7[k] = v
            }
            val baseMed17 = existing?.med17LogHeaders?.toMutableMap()
                ?: Med17LogFileContract.Header.entries.associateTo(linkedMapOf()) { it.name to it.defaultHeader }
            for ((k, v) in profile.med17LogHeaders) {
                if (Med17LogFileContract.Header.entries.any { it.name == k }) baseMed17[k] = v
            }
            val defaults = ConfigurationProfile()
            val pf = profile.primaryFueling
            val mergedPrimary = pf.copy(
                displacement = totalDisplacement(pf.displacement, pf.numCylinders),
                e0Density = if (existing != null && pf.e0Density == defaults.primaryFueling.e0Density) existing.primaryFueling.e0Density else pf.e0Density,
                e0Afr = if (existing != null && pf.e0Afr == defaults.primaryFueling.e0Afr) existing.primaryFueling.e0Afr else pf.e0Afr,
                e100Density = if (existing != null && pf.e100Density == defaults.primaryFueling.e100Density) existing.primaryFueling.e100Density else pf.e100Density,
                e100Afr = if (existing != null && pf.e100Afr == defaults.primaryFueling.e100Afr) existing.primaryFueling.e100Afr else pf.e100Afr,
            )
            val pl = profile.plsol
            val mergedPlsol = pl.copy(
                pbrints = if (existing != null && pl.pbrints == defaults.plsol.pbrints) existing.plsol.pbrints else pl.pbrints,
                typedPbrints = if (existing != null && pl.pbrints == defaults.plsol.pbrints && pl.typedPbrints == null) {
                    existing.plsol.typedPbrints
                } else {
                    pl.typedPbrints
                },
            )
            val kf = profile.kfvpdksd
            val mergedKfvpdksd = kf.copy(
                manualPspvdkug = if (existing != null && kf.manualPspvdkug.isEmpty()) {
                    existing.kfvpdksd.manualPspvdkug
                } else {
                    kf.manualPspvdkug
                },
            )
            val cl = profile.closedLoopFueling
            val mergedClosedLoop = cl.copy(
                mlofsKgH = if (existing != null && cl.mlofsKgH == defaults.closedLoopFueling.mlofsKgH) existing.closedLoopFueling.mlofsKgH else cl.mlofsKgH,
                useRobustEstimator = if (existing != null && cl.useRobustEstimator == defaults.closedLoopFueling.useRobustEstimator) existing.closedLoopFueling.useRobustEstimator else cl.useRobustEstimator,
            )
            val ol = profile.openLoopFueling
            val mergedOpenLoop = ol.copy(
                stoichAfr = if (existing != null && ol.stoichAfr == defaults.openLoopFueling.stoichAfr) existing.openLoopFueling.stoichAfr else ol.stoichAfr,
                transportLagMs = if (existing != null && ol.transportLagMs == defaults.openLoopFueling.transportLagMs) existing.openLoopFueling.transportLagMs else ol.transportLagMs,
                mlofsKgH = if (existing != null && ol.mlofsKgH == defaults.openLoopFueling.mlofsKgH) existing.openLoopFueling.mlofsKgH else ol.mlofsKgH,
                widebandMe75Mode = if (existing != null && ol.widebandMe75Mode == defaults.openLoopFueling.widebandMe75Mode) existing.openLoopFueling.widebandMe75Mode else ol.widebandMe75Mode,
                cleanBinning = if (existing != null && ol.cleanBinning == defaults.openLoopFueling.cleanBinning) existing.openLoopFueling.cleanBinning else ol.cleanBinning,
                tvubDeadTimeMs = if (existing != null && ol.tvubDeadTimeMs == defaults.openLoopFueling.tvubDeadTimeMs) existing.openLoopFueling.tvubDeadTimeMs else ol.tvubDeadTimeMs,
            )
            val di = profile.dualInjection
            val keepExistingDual = existing != null &&
                (!profile.bringsInjection || (!bringDefaultDualInjection && di == defaults.dualInjection))
            val mergedDual = if (keepExistingDual) {
                existing.dualInjection
            } else {
                di.copy(
                    portInjectorDeadTimeMs = if (existing != null && di.portInjectorDeadTimeMs == defaults.dualInjection.portInjectorDeadTimeMs) existing.dualInjection.portInjectorDeadTimeMs else di.portInjectorDeadTimeMs,
                    directInjectorDeadTimeMs = if (existing != null && di.directInjectorDeadTimeMs == defaults.dualInjection.directInjectorDeadTimeMs) existing.dualInjection.directInjectorDeadTimeMs else di.directInjectorDeadTimeMs,
                    krkateAlreadyPressureCompensated = if (existing != null && di.krkateAlreadyPressureCompensated == defaults.dualInjection.krkateAlreadyPressureCompensated) existing.dualInjection.krkateAlreadyPressureCompensated else di.krkateAlreadyPressureCompensated,
                    referencePortDifferentialPressureBar = if (existing != null && di.referencePortDifferentialPressureBar == defaults.dualInjection.referencePortDifferentialPressureBar) existing.dualInjection.referencePortDifferentialPressureBar else di.referencePortDifferentialPressureBar,
                    operatingManifoldPressureBarGauge = if (existing != null && di.operatingManifoldPressureBarGauge == defaults.dualInjection.operatingManifoldPressureBarGauge) existing.dualInjection.operatingManifoldPressureBarGauge else di.operatingManifoldPressureBarGauge,
                    referenceDirectPressureBarAbsolute = if (existing != null && di.referenceDirectPressureBarAbsolute == defaults.dualInjection.referenceDirectPressureBarAbsolute) existing.dualInjection.referenceDirectPressureBarAbsolute else di.referenceDirectPressureBarAbsolute,
                )
            }
            val mergedFuelTrim = if (existing != null && profile.fuelTrim == defaults.fuelTrim) existing.fuelTrim else profile.fuelTrim
            val mergedOptimizer = if (existing != null && profile.optimizer == defaults.optimizer) existing.optimizer else profile.optimizer
            return profile.copy(
                mapDefinitions = emptyMap(),
                multiMapDefinitions = emptyMap(),
                primaryFueling = mergedPrimary,
                plsol = mergedPlsol,
                kfvpdksd = mergedKfvpdksd,
                closedLoopFueling = mergedClosedLoop,
                openLoopFueling = mergedOpenLoop,
                dualInjection = mergedDual,
                fuelTrim = mergedFuelTrim,
                optimizer = mergedOptimizer,
                logHeaders = baseMe7,
                med17LogHeaders = baseMed17,
                // A car keeps these with its hardware.
                displacementUnset = false,
                cylindersUnset = false,
                dualInjectionUnset = false,
            )
        }

        /** Build an exportable [ConfigurationProfile] from [car]'s persisted setup and parsed [tables]. */
        fun exportCarProfile(
            car: Car,
            name: String,
            tables: List<Pair<TableDefinition, Map3d>>,
        ): ConfigurationProfile {
            val mapDefs = linkedMapOf<String, MapDefinitionRef>()
            for (slot in CalibrationMapSlot.entries) {
                val primaryKey = slot.profileKeys.firstOrNull() ?: continue
                val resolved = MapSlotResolver.resolve(car.setup.maps[slot.storageKey], tables)?.first
                if (resolved != null) {
                    mapDefs[primaryKey] = MapDefinitionRef(
                        tableName = resolved.tableName,
                        tableDescription = resolved.tableDescription,
                        unit = resolved.zAxis.unit,
                    )
                } else {
                    val assigned = car.setup.maps[slot.storageKey]
                    if (assigned != null && assigned.assigned) {
                        mapDefs[primaryKey] = MapDefinitionRef(
                            tableName = assigned.title.orEmpty(),
                            tableDescription = assigned.description.orEmpty(),
                            unit = assigned.unit.orEmpty(),
                        )
                    }
                }
            }

            val multiMapDefs = linkedMapOf<String, List<MapDefinitionRef>>()
            if (car.setup.kfzwSwitchMaps.isNotEmpty()) {
                multiMapDefs["KFZW_SWITCH"] = car.setup.kfzwSwitchMaps.map { ref ->
                    val resolved = MapSlotResolver.resolve(
                        MapAssignment(ref.tableName, ref.tableDescription, ref.unit),
                        tables
                    )?.first
                    if (resolved != null) {
                        MapDefinitionRef(resolved.tableName, resolved.tableDescription, resolved.zAxis.unit)
                    } else ref
                }
            }

            val base = car.setup.settings ?: ConfigurationProfile(ecuPlatform = car.family.name)
            val me7Headers = Me7LogFileContract.Header.entries.associate { h ->
                h.name to (base.logHeaders[h.name] ?: h.defaultHeader)
            }
            val med17Headers = Med17LogFileContract.Header.entries.associate { h ->
                h.name to (base.med17LogHeaders[h.name] ?: h.defaultHeader)
            }
            return base.copy(
                name = name,
                ecuPlatform = car.family.name,
                mapDefinitions = mapDefs,
                multiMapDefinitions = multiMapDefs,
                logHeaders = me7Headers,
                med17LogHeaders = med17Headers,
                displacementUnset = car.setup.hardware.displacementUnset,
                cylindersUnset = car.setup.hardware.cylindersUnset,
                dualInjectionUnset = false,
            )
        }

        internal fun decodeProfileJson(text: String): ConfigurationProfile {
            val element = json.parseToJsonElement(text)
            val decoded = json.decodeFromJsonElement(ConfigurationProfile.serializer(), element)
            val obj = element as? JsonObject
            val unset = decoded.dualInjectionUnset || (obj != null && !obj.containsKey("dualInjection"))
            return if (unset == decoded.dualInjectionUnset) decoded else decoded.copy(dualInjectionUnset = unset)
        }

        fun saveToFile(profile: ConfigurationProfile, file: File) {
            file.writeText(json.encodeToString(ConfigurationProfile.serializer(), profile))
        }

        fun loadFromFile(file: File): ConfigurationProfile =
            decodeProfileJson(file.readText())

        fun loadBundledProfiles(): List<ConfigurationProfile> {
            val index = ProfileCatalog::class.java.getResourceAsStream("/profiles/index.txt")
                ?.bufferedReader()?.readLines() ?: return emptyList()
            return index
                .filter { it.isNotBlank() && it.endsWith(".mxtprofile.json") }
                .mapNotNull { fileName ->
                    ProfileCatalog::class.java.getResourceAsStream("/profiles/$fileName")?.let { stream ->
                        runCatching {
                            decodeProfileJson(stream.bufferedReader().readText())
                        }.getOrNull()
                    }
                }
        }
    }
}

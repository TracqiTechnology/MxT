package data.project

import data.model.EcuPlatform
import data.parser.a2l.A2lParser
import data.parser.bin.BinParser
import data.parser.csv.WinOlsCsvParser
import data.parser.kp.KpHintParser
import data.parser.xdf.TableDefinition
import data.parser.xdf.XdfParser
import domain.model.platform.CalibrationPlatform
import domain.model.platform.CalibrationPlatform.CANNOT_TELL
import domain.model.platform.CalibrationPlatform.MED17_DS1
import domain.model.platform.CalibrationPlatform.STOCK
import domain.model.platform.CalibrationPlatformService
import domain.model.platform.PlatformPair
import ecu.api.CalibrationStrategy
import ecu.api.EcuModule
import ecu.registry.EcuModules
import java.io.File
import java.io.IOException

/**
 * Immutable, car-scoped ECU context passed through the UI tree (`LocalCarContext`) and domain
 * entrypoints so screens and tools never race with global mutable preference singletons when
 * switching cars.
 */
data class CarContext(
    val car: Car?,
    val family: EcuPlatform,
    val module: EcuModule,
    val hack5120: Boolean = false
) {
    val carId: String? get() = car?.id
    val profileName: String? get() = car?.profileName

    companion object {
        fun forCar(car: Car, resolved: ResolvedProjectPlatform = ProjectPlatforms.resolve(car)): CarContext =
            CarContext(car, car.family, resolved.module(car.family), resolved.hack5120)

        fun forPlatform(platform: EcuPlatform, car: Car? = null): CarContext =
            car?.takeIf { it.family == platform }?.let { forCar(it) }
                ?: CarContext(null, platform, EcuModules.forPlatform(platform))
    }
}

/** UI and headless sessions expose the same targets while retaining all definitions for the writer. */
fun Car.excludedDefinitions(
    definitions: List<TableDefinition>,
    bin: File? = workingBin?.takeIf { it.isNotBlank() }?.let(::File),
): Set<TableDefinition> =
    if (family == EcuPlatform.MED17 && ProjectPlatforms.resolve(this, bin).effectiveMed17Binary == CalibrationPlatform.STOCK) {
        definitions.filterTo(linkedSetOf(), CalibrationPlatformService::isMed17SwitchDefinition)
    } else emptySet()

data class ResolvedProjectPlatform(
    val pair: PlatformPair,
    val hack5120: Boolean,
    val effectiveMed17Binary: CalibrationPlatform,
) {
    fun module(family: EcuPlatform): EcuModule {
        val base = EcuModules.forPlatform(family)
        val strategy = when {
            family != EcuPlatform.MED17 -> return base
            effectiveMed17Binary == STOCK || pair.definition == STOCK -> CalibrationStrategy.OEM
            else -> CalibrationStrategy.DS1
        }
        return base.calibrationStrategies?.moduleFor(strategy) ?: base
    }
}

/** File-stamped cache shared by workspace, log lookup, and the write boundary. */
object ProjectPlatforms {
    private data class Stamp(val file: File, val bytes: Long, val modified: Long)
    private data class Sources(val xdf: Stamp?, val csv: Stamp?, val kp: Stamp?, val a2l: Stamp?)
    private data class BinaryKey(val family: EcuPlatform, val bin: Stamp, val active: Sources, val ds1: List<Sources>)
    private data class BinaryLocation(val family: EcuPlatform, val file: File, val definitions: List<File?>)

    private val definitions = LinkedHashMap<Sources, List<TableDefinition>>(32, 0.75f, true)
    private val binaries = java.util.concurrent.ConcurrentHashMap<BinaryLocation, Pair<BinaryKey, CalibrationPlatform>>()

    private fun BinaryKey.location(): BinaryLocation {
        fun Sources.paths() = listOf(xdf?.file, csv?.file, kp?.file, a2l?.file)
        return BinaryLocation(family, bin.file, active.paths() + ds1.flatMap { it.paths() })
    }

    private fun cachedBinary(key: BinaryKey): CalibrationPlatform? =
        binaries[key.location()]?.takeIf { it.first == key }?.second

    private fun stamp(file: File?): Stamp? {
        if (file == null || !file.isFile) return null
        val canonical = try { file.canonicalFile } catch (_: IOException) { file.absoluteFile }
        return Stamp(canonical, canonical.length(), canonical.lastModified())
    }

    private fun sources(definitions: CarDefinitions): Sources = with(definitions) {
        Sources(stamp(xdf?.let(::File)), stamp(winOlsCsv?.let(::File)), stamp(kp?.let(::File)), stamp(a2l?.let(::File)))
    }

    private fun <K, V> cached(cache: LinkedHashMap<K, V>, key: K, limit: Int, load: () -> V): V {
        synchronized(cache) { cache[key] }?.let { return it }
        val result = load()
        synchronized(cache) {
            cache[key]?.let { return it }
            cache[key] = result
            while (cache.size > limit) cache.remove(cache.keys.first())
        }
        return result
    }

    private fun parsed(sources: Sources): List<TableDefinition> = cached(definitions, sources, 32) {
        fun <T> read(source: Stamp?, parser: (File) -> List<T>): List<T> =
            source?.let { runCatching { parser(it.file) }.getOrDefault(emptyList()) }.orEmpty()

        val xdf = read(sources.xdf) { it.inputStream().use { input -> XdfParser.parseToList(input).second } }
        val csv = read(sources.csv, WinOlsCsvParser::parseFile)
        val kp = read(sources.kp, KpHintParser::parseFileDefinitions)
        val a2l = read(sources.a2l) { A2lParser.parse(it).toTableDefinitions() }
        withPressureViews(BinParser.mergeDefinitions(xdf, csv, kp, a2l), xdf)
    }

    /** Preserve same-name XDF equation variants that a merge can collapse by title, description and unit. */
    fun withPressureViews(merged: List<TableDefinition>, xdf: List<TableDefinition>): List<TableDefinition> {
        val all = xdf.filter { CalibrationPlatformService.me7Symbol(it) != null }
        if (all.isEmpty()) return merged
        return (merged + all).distinct()
    }

    fun definition(family: EcuPlatform, entry: DefinitionEntry): CalibrationPlatform =
        if (family == EcuPlatform.ME7 || family == EcuPlatform.MED17) {
            CalibrationPlatformService.definition(family, parsed(sources(entry.definitions)), entry.maps)
        } else CANNOT_TELL

    fun resolve(
        car: Car,
        bin: File? = car.workingBin?.takeIf { it.isNotBlank() }?.let(::File),
        revision: Revision? = null,
        entry: DefinitionEntry? = null,
    ): ResolvedProjectPlatform {
        if (car.family != EcuPlatform.ME7 && car.family != EcuPlatform.MED17) {
            return ResolvedProjectPlatform(PlatformPair(CANNOT_TELL, CANNOT_TELL), false, CANNOT_TELL)
        }
        val active = sources(entry?.definitions ?: car.definitions)
        val activeTables = parsed(active)
        val definition = CalibrationPlatformService.definition(car.family, activeTables, entry?.maps ?: car.setup.maps)
        val library = if (car.family == EcuPlatform.MED17) ds1Sources(car).filter { it != active } else emptyList()
        val binary = stamp(bin)?.let { binStamp ->
            val key = BinaryKey(car.family, binStamp, active, library)
            cachedBinary(key) ?: CalibrationPlatformService.binary(car.family, binStamp.file, activeTables, library.map(::parsed))
                .also { binaries[key.location()] = key to it }
        } ?: CANNOT_TELL
        val pair = PlatformPair(definition, binary)
        return ResolvedProjectPlatform(
            pair = pair,
            hack5120 = car.family == EcuPlatform.ME7 &&
                CalibrationPlatformService.effectiveHack5120(binary, revision?.hack5120, car.draftHack5120, car.hack5120),
            effectiveMed17Binary = if (car.family == EcuPlatform.MED17) {
                CalibrationPlatformService.effectiveMed17Binary(pair, car.setup.calibrationStrategy)
            } else CANNOT_TELL,
        )
    }

    /** Null means the stamped inputs have not been read yet. A missing BIN is already inconclusive. */
    internal fun cachedHack5120(
        car: Car,
        bin: File?,
        revision: Revision? = null,
        entry: DefinitionEntry? = revision?.let { car.definitionFor(it.number) },
    ): Boolean? {
        if (car.family != EcuPlatform.ME7) return false
        val active = sources(entry?.definitions ?: car.definitions)
        val binStamp = stamp(bin)
        val binary = if (binStamp == null) CANNOT_TELL else {
            cachedBinary(BinaryKey(car.family, binStamp, active, emptyList())) ?: return null
        }
        return CalibrationPlatformService.effectiveHack5120(binary, revision?.hack5120, car.draftHack5120, car.hack5120)
    }

    private fun ds1Sources(car: Car): List<Sources> =
        car.effectiveLibrary().map { sources(it.definitions) }.distinct().filter { source ->
            CalibrationPlatformService.definition(EcuPlatform.MED17, parsed(source)) == MED17_DS1
        }

    fun librarySwitchDefinitions(car: Car): List<TableDefinition> =
        ds1Sources(car).filter { it != sources(car.definitions) }.flatMap(::parsed)
            .filter(CalibrationPlatformService::isMed17SwitchDefinition).distinct()
}

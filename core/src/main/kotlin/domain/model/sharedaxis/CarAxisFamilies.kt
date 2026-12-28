package domain.model.sharedaxis

import data.parser.a2l.A2lParser
import data.parser.bin.BinParser
import data.parser.csv.WinOlsCsvParser
import data.parser.kp.KpHintParser
import data.parser.xdf.TableDefinition
import data.parser.xdf.XdfParser
import data.project.Car
import data.project.CarDefinitions
import data.project.DefinitionEntry
import data.project.ResolvedProjectPlatform
import domain.math.map.Map3d
import domain.model.range.RangeMapKind
import ecu.registry.EcuModules
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileInputStream
import java.util.concurrent.ConcurrentHashMap

/**
 * Builds a car's [AxisFamilies]: the maps in use, joined by those the other definitions in the car's library have in
 * the same file. The app and the agent both build theirs here.
 */
class CarAxisFamilies {

    /** A definition file as it was when it was read. */
    data class FileStamp(val path: String, val lastModified: Long)

    /** A library entry and its files: a change to either reads the maps again. */
    data class EntryStamp(val id: String, val name: String, val files: List<FileStamp>)

    /** The other definitions of a car as they read one BIN, and which maps in use come from them. */
    class Library(
        val bytes: ByteArray,
        val others: List<DefinitionTables>,
        /** The definitions that could not be read, or not in full. */
        val unreadable: List<LeftOutDefinition>,
        val joined: Set<TableDefinition>,
    )

    private val parsed = ConcurrentHashMap<List<FileStamp>, Result<List<TableDefinition>>>()

    fun stamps(car: Car): List<EntryStamp> =
        otherEntries(car, car.definitions).map { EntryStamp(it.id, it.displayName, filesOf(it.definitions)) }

    /**
     * Decodes every definition of [car] but [loaded], the one the maps in use were read with, from [bytes]. A
     * definition that cannot be read is named, not thrown. [joined] are the maps in use that [loaded] does not list
     * itself: on a DS1 BIN the switch tables of the library count as in use. [foreign] are the library's switch tables
     * that do not read as DS1 in that BIN. They lie elsewhere in the file they were made for, so they are dropped.
     */
    fun read(
        car: Car,
        bytes: ByteArray,
        loaded: CarDefinitions = car.definitions,
        joined: Set<TableDefinition> = emptySet(),
        foreign: Set<TableDefinition> = emptySet(),
    ): Library {
        val others = mutableListOf<DefinitionTables>()
        val unreadable = mutableListOf<LeftOutDefinition>()
        for (entry in otherEntries(car, loaded)) {
            fun leaveOut(reason: String) {
                unreadable += LeftOutDefinition(entry.id, entry.displayName, reason)
            }
            val files = filesOf(entry.definitions)
            if (files.isEmpty()) {
                leaveOut("its definition files are missing")
                continue
            }
            parsed.getOrPut(files) { runCatching { definitions(entry.definitions) } }
                .mapCatching { all ->
                    val own = all.filterNot { it in foreign }
                    if (own.size < all.size) leaveOut("its DS1 tables do not read as DS1 in this BIN")
                    BinParser.parseToList(ByteArrayInputStream(bytes), own)
                }
                .fold(
                    onSuccess = { tables ->
                        if (tables.isEmpty()) leaveOut("it has no maps")
                        else others += DefinitionTables(entry.id, entry.displayName, tables)
                    },
                    onFailure = { leaveOut("it could not be read: ${it.message ?: it.javaClass.simpleName}") },
                )
        }
        return Library(bytes, others, unreadable, joined)
    }

    /**
     * The families over [inUse], the maps the app shows, and [library], for a BIN and definition on [platform]. A map
     * from outside [inUse] that the write guard refuses for that BIN is left out with its reason.
     */
    fun families(
        car: Car,
        inUse: List<Pair<TableDefinition, Map3d>>,
        library: Library,
        platform: ResolvedProjectPlatform,
    ): AxisFamilies {
        val workflow = platform.module(car.family).workflow
        val policy = EcuModules.forPlatform(car.family).calibrationStrategies
        val active = inUse.map { it.first }
        return AxisFamilies(
            inUse = inUse,
            others = library.others,
            unreadable = library.unreadable,
            bytes = library.bytes,
            joined = library.joined,
            hasUnlistedCopies = workflow.unlistedCopiesOf ?: { false },
            isIgnition = { workflow.range?.kindOf?.invoke(it) == RangeMapKind.IGNITION },
            refusal = { definition ->
                policy?.platformWriteRefusal(platform.effectiveMed17Binary, active + definition, listOf(definition))
            },
        )
    }

    private fun otherEntries(car: Car, loaded: CarDefinitions): List<DefinitionEntry> {
        val inUse = loaded.normalized()
        return car.effectiveLibrary()
            .filter { it.definitions.hasDefinitionSource && it.definitions.normalized() != inUse }
            .distinctBy { it.definitions.normalized() }
    }

    private fun filesOf(definitions: CarDefinitions): List<FileStamp> = with(definitions.normalized()) {
        listOfNotNull(xdf, winOlsCsv, kp, a2l).map(::File).filter { it.isFile }
            .map { FileStamp(it.absolutePath, it.lastModified()) }
    }

    /** The merged definitions of one entry, in the source priority an open car reads them with. */
    private fun definitions(definitions: CarDefinitions): List<TableDefinition> {
        fun file(path: String?) = path?.takeIf { it.isNotBlank() }?.let(::File)?.takeIf { it.isFile }
        return BinParser.mergeDefinitions(
            file(definitions.xdf)?.let { xdf -> FileInputStream(xdf).use { XdfParser.parseToList(it).second } }.orEmpty(),
            file(definitions.winOlsCsv)?.let(WinOlsCsvParser::parseFile).orEmpty(),
            file(definitions.kp)?.let { KpHintParser.parseFileFull(it).second }.orEmpty(),
            file(definitions.a2l)?.let { A2lParser.parse(it).toTableDefinitions() }.orEmpty(),
        )
    }
}

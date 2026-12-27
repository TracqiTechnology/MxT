package domain.model.sharedaxis

import data.parser.a2l.A2lParser
import data.parser.bin.BinParser
import data.parser.csv.WinOlsCsvParser
import data.parser.kp.KpHintParser
import data.parser.xdf.TableDefinition
import data.parser.xdf.XdfParser
import data.project.Car
import data.project.CarContext
import data.project.CarDefinitions
import data.project.DefinitionEntry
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

    /** The other definitions of a car as they read one BIN. */
    class Library(
        val bytes: ByteArray,
        val others: List<DefinitionTables>,
        val unreadable: List<LeftOutDefinition>,
    )

    private val parsed = ConcurrentHashMap<List<FileStamp>, Result<List<TableDefinition>>>()

    fun stamps(car: Car): List<EntryStamp> =
        otherEntries(car, car.definitions).map { EntryStamp(it.id, it.displayName, filesOf(it.definitions)) }

    /**
     * Decodes every definition of [car] but [loaded], the one the maps in use were read with, from [bytes]. A
     * definition that cannot be read is named, not thrown.
     */
    fun read(car: Car, bytes: ByteArray, loaded: CarDefinitions = car.definitions): Library {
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
                .mapCatching { BinParser.parseToList(ByteArrayInputStream(bytes), it) }
                .fold(
                    onSuccess = { tables ->
                        if (tables.isEmpty()) leaveOut("it has no maps")
                        else others += DefinitionTables(entry.id, entry.displayName, tables)
                    },
                    onFailure = { leaveOut("it could not be read: ${it.message ?: it.javaClass.simpleName}") },
                )
        }
        return Library(bytes, others, unreadable)
    }

    /**
     * The families over [inUse], the maps of the definition in use, and [library]. A map from outside [inUse] that
     * the car's write guard refuses is left out with its reason.
     */
    fun families(car: Car, inUse: List<Pair<TableDefinition, Map3d>>, library: Library): AxisFamilies {
        val workflow = CarContext.forCar(car).module.workflow
        val policy = EcuModules.forPlatform(car.family).calibrationStrategies
        val strategy = car.setup.calibrationStrategy
        val active = inUse.map { it.first }
        return AxisFamilies(
            inUse = inUse,
            others = library.others,
            unreadable = library.unreadable,
            bytes = library.bytes,
            hasUnlistedCopies = workflow.unlistedCopiesOf ?: { false },
            isIgnition = { workflow.range?.kindOf?.invoke(it) == RangeMapKind.IGNITION },
            refusal = { definition ->
                if (policy == null || strategy == null) null
                else policy.writeRefusal(strategy, active, listOf(definition))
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

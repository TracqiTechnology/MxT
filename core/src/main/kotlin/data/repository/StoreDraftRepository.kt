package data.repository

import data.logs.RevisionLogStore
import data.parser.xdf.TableDefinition
import data.project.draft.Draft
import data.project.draft.DraftCar
import data.project.draft.DraftRevision
import data.project.draft.DraftService
import data.project.draft.DraftState
import data.project.draft.WriteTarget
import data.project.draft.changedMaps
import domain.model.med17.Med17Checksum
import domain.port.BinWriteGateway
import domain.port.DraftRepository
import ecu.api.EcuWorkflowDescriptor.SettingsPage
import kotlinx.coroutines.flow.StateFlow
import java.io.File
import java.time.LocalDate

/**
 * Pure store-backed [DraftRepository] wrapping an instance-scoped [DraftService] and [RevisionLogStore].
 */
class StoreDraftRepository(
    private val draftService: DraftService,
    private val logStore: RevisionLogStore,
    private val binWriteGatewayProvider: () -> BinWriteGateway = { createStoreBinWriteGateway(draftService) },
    /** The settings pages of the car with this id, so that each is one entry in its draft's changes. */
    private val pagesFor: (String) -> List<SettingsPage> = { emptyList() },
) : DraftRepository {

    override val car: StateFlow<DraftCar?> get() = draftService.car
    override val version: StateFlow<Long> get() = draftService.version
    override val state: StateFlow<DraftState> get() = draftService.state
    override val current: StateFlow<Draft?> get() = draftService.current
    override val writeTarget: StateFlow<WriteTarget> get() = draftService.writeTarget

    override fun stateOf(car: DraftCar): DraftState = draftService.stateOf(car)
    override fun draftOf(car: DraftCar): Draft? = draftService.draftOf(car)
    override fun baseRevision(car: DraftCar): DraftRevision? = draftService.baseRevision(car)
    override fun latest(car: DraftCar): DraftRevision? = draftService.latest(car)
    override fun markableRevision(car: DraftCar): DraftRevision? = draftService.markableRevision(car)
    override fun onTheCar(car: DraftCar): Int? = draftService.onTheCar(car)
    override fun resolveWriteTarget(): WriteTarget = draftService.resolveWriteTarget()

    override fun create(car: DraftCar, fromParent: Int?): Draft = draftService.create(car, fromParent)
    override fun open(car: DraftCar): Draft? = draftService.open(car)
    override fun finish(car: DraftCar, name: String): DraftRevision = draftService.finish(car, name)
    override fun discard(car: DraftCar): Draft? = draftService.discard(car)
    override fun discard(car: DraftCar, expected: Draft): Draft? = draftService.discard(car, expected)
    override fun discardUnreadable(carId: String): Boolean = draftService.discardUnreadable(carId)
    override fun markFlashed(car: DraftCar, number: Int, on: LocalDate) = draftService.markFlashed(car, number, on)
    override fun lockedReason(file: File): String? = draftService.lockedReason(file)

    override fun changedMaps(car: DraftCar, definitions: List<TableDefinition>): List<String>? {
        val draft = draftService.draftOf(car) ?: return null
        val parent = draftService.revision(car, draft.parent) ?: return null
        return try {
            changedMaps(parent.binFile.readBytes(), draft.binFile.readBytes(), definitions, pagesFor(car.id))
        } catch (_: java.io.IOException) {
            null
        }
    }

    override fun parentLogsOf(car: DraftCar, parentRevision: Int): List<File>? =
        draftService.parentLogs.logsOf(car, parentRevision)

    override fun fixMe7Checksum(binFile: File) {
        binWriteGatewayProvider().fixMe7ChecksumFile(inputFile = binFile, outputFile = binFile)
    }

    override fun fixNativeChecksum(binFile: File, car: DraftCar?) {
        val gateway = binWriteGatewayProvider()
        if (Med17Checksum.isFullFlashFile(binFile)) {
            val resolvedCar = car ?: draftService.car.value
            val parentBin = resolvedCar?.let { c ->
                draftService.draftOf(c)?.let { d -> draftService.revision(c, d.parent)?.binFile }
            }
            gateway.fixMed17ChecksumFile(inputFile = binFile, outputFile = binFile, referenceFile = parentBin)
        } else {
            gateway.fixMe7ChecksumFile(inputFile = binFile, outputFile = binFile)
        }
    }
}

package domain.session

import data.parser.xdf.TableDefinition
import domain.model.ldrpid.BoostRunMaps
import domain.model.ldrpid.FixedDutyRevision
import domain.model.ldrpid.FixedDutyMeasurements.LogProvenance
import domain.port.BinWriteGateway
import ecu.api.EcuWorkflowDescriptor

/** Read one immutable view of the open BIN and its revision history, once per analysis. */
class BoostRevisionReader(
    workflow: EcuWorkflowDescriptor,
    writer: BinWriteGateway,
    tables: List<FlowTable>,
    definitions: List<TableDefinition>,
    kfldrl: FlowTable,
    private val hack5120: Boolean,
    private val parents: Map<Int, Int?>,
    private val revisionHack5120: (Int) -> Boolean? = { null },
    private val load: (Int, List<TableDefinition>) -> List<FlowTable>?,
) {
    private val oscillationSpec = workflow.oscillationRun
    private val limiterMax: (TableDefinition) -> Double? = { writer.encodableRange(it.zAxis)?.endInclusive }
    val maps = BoostRunMaps.resolve(tables, kfldrl, hack5120, definitions, oscillationSpec)
    private val loaded = mutableMapOf<Int, FixedDutyRevision.Snapshot?>()
    private val mapDefinitions = (listOfNotNull(
        maps.kfldrl, maps.cut?.table, maps.kfldrlLowLift, maps.kfldimxLowLift, maps.baseBoost,
        maps.baseBoostFactor, maps.cwmdapp, maps.tvldmx
    ).map { it.first } + maps.steadyGains?.definitions.orEmpty()).distinct()

    fun read(number: Int): FixedDutyRevision.Snapshot? {
        if (number in loaded) return loaded[number]
        val snapshot = load(number, mapDefinitions)?.let { revisionTables ->
            val byDefinition = revisionTables.toMap()
            val drl = byDefinition[maps.kfldrl.first]
            if (drl == null || !mapDefinitions.all { it in byDefinition }) null
            else FixedDutyRevision.Snapshot(
                number, parents[number],
                BoostRunMaps.resolve(
                    revisionTables, maps.kfldrl.first to drl, revisionHack5120(number) ?: hack5120,
                    oscillationSpec = oscillationSpec,
                ),
            )
        }
        loaded[number] = snapshot
        return snapshot
    }

    fun resolve(open: FixedDutyRevision.Snapshot, draft: Boolean): FixedDutyRevision.Resolution =
        FixedDutyRevision.resolve(open, draft, ::read, limiterMax)

    fun isOscillationRunRevision(number: Int): Boolean {
        val snapshot = read(number) ?: return false
        return resolve(snapshot, draft = false).holdsOscillationRun
    }

    fun logProvenance(number: Int): LogProvenance {
        val snapshot = read(number) ?: return LogProvenance.Unverified
        val history = resolve(snapshot, draft = false)
        if (history.refusal != null || history.holdsOscillationRun) return LogProvenance.Unverified
        return history.heldDuty?.let { LogProvenance.HeldRun(it) } ?: LogProvenance.Ordinary
    }

    fun isRunRevision(number: Int): Boolean =
        isOscillationRunRevision(number) || logProvenance(number) is LogProvenance.HeldRun
}

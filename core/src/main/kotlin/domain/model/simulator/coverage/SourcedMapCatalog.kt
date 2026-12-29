package domain.model.simulator.coverage

import data.parser.xdf.TableDefinition
import domain.math.map.Map3d
import ecu.api.EcuMapCatalog

/**
 * A map catalog that also says which definition each map it resolved came from. It is needed where the catalog rescales a
 * map, since the rescaled map is no longer the one the definition read.
 */
interface SourcedMapCatalog {
    fun resolveWithSources(
        ctx: EcuMapCatalog.SnapshotResolutionContext
    ): Pair<EcuMapCatalog.PlatformSnapshotMaps, Map<SimulatorInput, Pair<TableDefinition, Map3d>>>
}

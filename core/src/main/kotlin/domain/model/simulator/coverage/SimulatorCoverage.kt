package domain.model.simulator.coverage

/** A number or chart on Simulate or its Plotter run that a map feeds. */
enum class SimulatedFigure { BOOST, WASTEGATE_DUTY, LOAD, LAMBDA, FUEL_TRIM, IGNITION, KNOCK, TORQUE, POWER, INJECTION, THROTTLE }

/** Where the simulated ECU got one of its maps or constants. */
sealed interface CoverageSource {
    /** Read from the BIN: the definition's own name and address ([address] is null where the format has none). */
    data class FromBin(val definitionName: String, val address: Long?, val note: String? = null) : CoverageSource

    /** The BIN gave no value and [value] stands in for it. [reason]: why the car has no such map (#536). */
    data class Defaulted(val value: String, val reason: String? = null) : CoverageSource

    /** Nothing stands in for it. [note]: a few words, e.g. "taken as 0". */
    data class NotModelled(val note: String? = null) : CoverageSource
}

/** One map or constant of the simulated ECU, and the figures that rest on it. */
data class CoverageEntry(
    val name: String,
    val source: CoverageSource,
    val figures: Set<SimulatedFigure>,
    val input: SimulatorInput? = null
)

/** Everything one BIN's simulated ECU uses: read from the BIN, defaulted or not modelled. */
data class SimulatorCoverage(val entries: List<CoverageEntry> = emptyList()) {
    val read: Int get() = entries.count { it.source is CoverageSource.FromBin }
    val defaulted: Int get() = entries.count { it.source is CoverageSource.Defaulted }
    val notModelled: Int get() = entries.count { it.source is CoverageSource.NotModelled }

    /** The figures that rest on at least one default. */
    fun defaultedFigures(): Set<SimulatedFigure> =
        entries.filter { it.source is CoverageSource.Defaulted }.flatMapTo(mutableSetOf()) { it.figures }

    /** The inputs a default stands in for. */
    fun defaultedInputs(): Set<SimulatorInput> =
        entries.filter { it.source is CoverageSource.Defaulted }.mapNotNullTo(mutableSetOf()) { it.input }

    /** Says why the car has no map for the entries [reasonByName] names (a map withheld from the car on purpose). */
    fun withReasons(reasonByName: Map<String, String>): SimulatorCoverage {
        if (reasonByName.isEmpty()) return this
        val byName = reasonByName.mapKeys { it.key.lowercase() }
        return SimulatorCoverage(
            entries.map { entry ->
                val reason = byName[entry.name.lowercase()] ?: return@map entry
                when (val source = entry.source) {
                    is CoverageSource.Defaulted -> entry.copy(source = source.copy(reason = reason))
                    is CoverageSource.NotModelled -> entry.copy(source = CoverageSource.NotModelled(reason))
                    is CoverageSource.FromBin -> entry
                }
            }
        )
    }

    /** With entries for what is estimated outside the ECU half. */
    operator fun plus(more: List<CoverageEntry>): SimulatorCoverage = SimulatorCoverage(entries + more)
}

package domain.model.med17.switches

import domain.port.CarSettingsRepository
import kotlinx.serialization.Serializable

/**
 * Per-car map-switch selection shared between MED17 PFI Share and Fuel Trim.
 *
 * When [all] is `true` (the default for new and legacy cars), writes target every map switch
 * present in the loaded definition (all 10 on DS1). When [all] is `false`, writes target the
 * non-empty intersection of [selected] with the definition's available switches.
 */
@Serializable
data class Med17FuelSwitchSelection(
    val all: Boolean = true,
    val selected: Set<Int> = emptySet(),
) {
    /** Sorted switch indices to write for [available] switches. */
    fun targetSwitches(available: List<Int>, loggedFallback: Set<Int> = emptySet()): List<Int> {
        val sorted = available.distinct().sorted()
        if (sorted.isEmpty()) return emptyList()
        if (all) return sorted
        return pickerSwitches(sorted, loggedFallback).sorted()
    }

    /** Non-empty set of switches shown as ticked in `MapSwitchPicker` when [all] is `false`. */
    fun pickerSwitches(available: List<Int>, loggedFallback: Set<Int> = emptySet()): Set<Int> {
        val sorted = available.distinct().sorted()
        if (sorted.isEmpty()) return emptySet()
        val availableSet = sorted.toSet()
        val intersection = selected.intersect(availableSet)
        if (intersection.isNotEmpty()) return intersection
        val logged = loggedFallback.intersect(availableSet)
        if (logged.isNotEmpty()) return logged
        return setOf(sorted.first())
    }
}

fun CarSettingsRepository.fuelSwitchSelection(): Med17FuelSwitchSelection =
    hardware.value.fuelSwitchSelection

fun CarSettingsRepository.saveFuelSwitchSelection(selection: Med17FuelSwitchSelection) {
    updateHardware { it.copy(fuelSwitchSelection = selection) }
}

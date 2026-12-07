package data.preferences

import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow

object MapPreferenceManager {
    internal data class Snapshot(
        val values: List<Pair<MapPreference, MapPreference.State>>
    )

    private val preferences = java.util.concurrent.CopyOnWriteArrayList<MapPreference>()
    private val changeListeners = java.util.concurrent.CopyOnWriteArrayList<() -> Unit>()
    private val _onClear = MutableSharedFlow<Boolean>(extraBufferCapacity = 1)
    val onClear: SharedFlow<Boolean> = _onClear.asSharedFlow()

    fun add(preference: MapPreference) { preferences.add(preference) }

    /** Every map preference created so far. */
    internal fun all(): List<MapPreference> = preferences.toList()

    /**
     * Called synchronously whenever any map assignment (or the KFZW switch list) changes, so the
     * open car's record follows the preferences immediately.
     */
    internal fun addChangeListener(listener: () -> Unit) { changeListeners.add(listener) }

    internal fun removeChangeListener(listener: () -> Unit) { changeListeners.remove(listener) }

    internal fun notifyChanged() { changeListeners.forEach { it() } }

    fun clear() {
        preferences.forEach { it.clear() }
        _onClear.tryEmit(true)
    }

    internal fun snapshot(): Snapshot =
        Snapshot(preferences.map { it to it.snapshotState() })

    internal fun restore(snapshot: Snapshot) {
        snapshot.values.forEach { (preference, state) -> preference.restoreState(state) }
    }
}

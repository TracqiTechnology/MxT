package data.preferences

import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.map
import domain.math.map.Map3d
import data.preferences.bin.BinFilePreferences
import data.preferences.kfmiop.KfmiopPreferences
import data.preferences.platform.EcuPlatformPreference
import java.io.File

/**
 * Outcome of consuming a shared workspace value.
 *
 * [Dropped] carries a user-visible reason so the consuming screen can explain
 * why a previously calculated result is no longer offered (bug #13).
 */
sealed interface WorkspaceResult<out T> {
    data class Available<T>(val value: T) : WorkspaceResult<T>
    data class Dropped(val reason: String) : WorkspaceResult<Nothing>
    data object Empty : WorkspaceResult<Nothing>
}

/**
 * In-memory shared state for axis synchronization between calibration screens.
 * - Y-axis (RPM): KFMIOP ↔ KFMIRL, and KFMIOP → KFZW/KFZWOP
 * - X-axis (Load): KFMIOP → KFZW/KFZWOP
 *
 * Bug #13: stored values are scoped by *identity* (BIN path, platform, KFMIOP
 * map) and by a freshness *stamp* (BIN length + lastModified). MxT's own
 * committed writes advance the stamp via [onBinWriteCommitted] instead of
 * invalidating the workspace, so a calculated KFMIOP survives the normal
 * calculate → write → KFMIRL workflow. A stamp that changed without a matching
 * commit means the BIN was modified outside MxT and the value is dropped.
 */
object SharedAxisPreferences {
    private data class WorkspaceIdentity(
        val binPath: String,
        val platform: String,
        val kfmiopMapName: String?
    )

    /** Freshness of the BIN bytes a workspace value was derived from. */
    data class WorkspaceStamp(
        val binLength: Long,
        val binModified: Long
    )

    private data class ScopedValue<T>(
        val identity: WorkspaceIdentity,
        val stamp: WorkspaceStamp,
        val value: T,
        /**
         * Bug #13: [clear] marks a waiting value as tombstoned instead of
         * discarding it, so the consuming screen can still show why it was
         * dropped (a different BIN was loaded / the platform changed). A
         * tombstone is never served as Available and is never rebased.
         */
        val tombstoned: Boolean = false
    )

    /**
     * Bug #13: one lock for every read-modify-write of the replay caches
     * ([onBinWriteCommitted], [clear]) and every `set…`/[reset] emission, so a
     * rebase or tombstone that read an older value can never re-emit it over a
     * newer one published concurrently (same race class as bug #7).
     */
    private val lock = Any()

    private fun currentIdentity(): WorkspaceIdentity {
        val bin = BinFilePreferences.file.value.absoluteFile
        return WorkspaceIdentity(
            binPath = bin.path,
            platform = EcuPlatformPreference.platform.name,
            kfmiopMapName = KfmiopPreferences.getSelectedMap()?.first?.tableName
        )
    }

    private fun currentStamp(): WorkspaceStamp {
        val bin = BinFilePreferences.file.value.absoluteFile
        return WorkspaceStamp(
            binLength = if (bin.isFile) bin.length() else 0L,
            binModified = if (bin.isFile) bin.lastModified() else 0L
        )
    }

    private fun <T : Any> classify(stored: ScopedValue<T>?): WorkspaceResult<T> {
        if (stored == null) return WorkspaceResult.Empty
        val identity = currentIdentity()
        return when {
            stored.identity.binPath != identity.binPath ->
                WorkspaceResult.Dropped("a different BIN file is loaded")
            stored.identity.platform != identity.platform ->
                WorkspaceResult.Dropped("a different ECU platform is selected")
            stored.identity.kfmiopMapName != identity.kfmiopMapName ->
                WorkspaceResult.Dropped("a different KFMIOP map is selected")
            // A tombstone whose identity still matches (e.g. the same BIN was
            // re-selected) stays dropped: the value predates the reload.
            stored.tombstoned ->
                WorkspaceResult.Dropped("the BIN or platform selection changed")
            stored.stamp != currentStamp() ->
                WorkspaceResult.Dropped("the BIN was modified outside MxT")
            else -> WorkspaceResult.Available(stored.value)
        }
    }

    private fun availableOrNull(stored: ScopedValue<Array<Double>>?): Array<Double>? =
        (classify(stored) as? WorkspaceResult.Available)?.value?.copyOf()

    private val _kfmiopEditedYAxis = MutableSharedFlow<ScopedValue<Array<Double>>?>(
        replay = 1,
        onBufferOverflow = BufferOverflow.DROP_OLDEST
    )
    val kfmiopEditedYAxis: Flow<Array<Double>?> =
        _kfmiopEditedYAxis.map { availableOrNull(it) }

    private val _kfmirlEditedYAxis = MutableSharedFlow<ScopedValue<Array<Double>>?>(
        replay = 1,
        onBufferOverflow = BufferOverflow.DROP_OLDEST
    )
    val kfmirlEditedYAxis: Flow<Array<Double>?> =
        _kfmirlEditedYAxis.map { availableOrNull(it) }

    private val _kfmiopEditedXAxis = MutableSharedFlow<ScopedValue<Array<Double>>?>(
        replay = 1,
        onBufferOverflow = BufferOverflow.DROP_OLDEST
    )
    /** Load (X) axis edited in KFMIOP — consumed by KFZW, KFZWOP */
    val kfmiopEditedXAxis: Flow<Array<Double>?> =
        _kfmiopEditedXAxis.map { availableOrNull(it) }

    private val _kfmiopCalculatedMap = MutableSharedFlow<ScopedValue<Map3d>?>(
        replay = 1,
        onBufferOverflow = BufferOverflow.DROP_OLDEST
    )
    /** Complete calculated KFMIOP result that KFMIRL can consume without a BIN write/reload. */
    val kfmiopCalculatedMap: Flow<WorkspaceResult<Map3d>> =
        _kfmiopCalculatedMap.map { stored ->
            when (val result = classify(stored)) {
                is WorkspaceResult.Available -> WorkspaceResult.Available(Map3d(result.value))
                else -> result
            }
        }

    fun setKfmiopEditedYAxis(axis: Array<Double>?) {
        synchronized(lock) {
            _kfmiopEditedYAxis.tryEmit(axis?.let { ScopedValue(currentIdentity(), currentStamp(), it.copyOf()) })
        }
    }

    fun setKfmirlEditedYAxis(axis: Array<Double>?) {
        synchronized(lock) {
            _kfmirlEditedYAxis.tryEmit(axis?.let { ScopedValue(currentIdentity(), currentStamp(), it.copyOf()) })
        }
    }

    fun setKfmiopEditedXAxis(axis: Array<Double>?) {
        synchronized(lock) {
            _kfmiopEditedXAxis.tryEmit(axis?.let { ScopedValue(currentIdentity(), currentStamp(), it.copyOf()) })
        }
    }

    fun setKfmiopCalculatedMap(map: Map3d?) {
        synchronized(lock) {
            _kfmiopCalculatedMap.tryEmit(map?.let { ScopedValue(currentIdentity(), currentStamp(), Map3d(it)) })
        }
    }

    /**
     * Bug #13: MxT itself committed a write to [file] — advance every stored
     * stamp that was captured against the pre-write BIN ([preStamp]) to the
     * post-write BIN ([postStamp]). Called synchronously by BinWriter after the
     * atomic replace so the workspace is consistent before any UI reacts.
     *
     * A stored stamp that does not match [preStamp] means the BIN changed
     * outside MxT between capture and this write; that value is deliberately
     * left behind and reports Dropped at consumption.
     */
    fun onBinWriteCommitted(file: File, preStamp: WorkspaceStamp, postStamp: WorkspaceStamp) {
        synchronized(lock) {
            val path = file.absoluteFile.path
            fun <T> rebase(flow: MutableSharedFlow<ScopedValue<T>?>) {
                val stored = flow.replayCache.firstOrNull() ?: return
                if (!stored.tombstoned && stored.identity.binPath == path && stored.stamp == preStamp) {
                    flow.tryEmit(stored.copy(stamp = postStamp))
                }
            }
            rebase(_kfmiopEditedYAxis)
            rebase(_kfmirlEditedYAxis)
            rebase(_kfmiopEditedXAxis)
            rebase(_kfmiopCalculatedMap)
        }
    }

    /**
     * Invalidate replayed workspace data when the BIN or ECU platform changes.
     *
     * Bug #13 (expected behaviour 2): a value that was waiting when the change
     * happened is not silently discarded — it becomes a tombstone that keeps
     * its capture identity, so the consuming screen can show the reason (a
     * different BIN file is loaded / a different ECU platform is selected). A
     * new `set…` emission or [reset] replaces the tombstone.
     */
    fun clear() {
        synchronized(lock) {
            fun <T> tombstone(flow: MutableSharedFlow<ScopedValue<T>?>) {
                val stored = flow.replayCache.firstOrNull()
                if (stored != null && !stored.tombstoned) flow.tryEmit(stored.copy(tombstoned = true))
            }
            tombstone(_kfmiopEditedYAxis)
            tombstone(_kfmirlEditedYAxis)
            tombstone(_kfmiopEditedXAxis)
            tombstone(_kfmiopCalculatedMap)
        }
    }

    /** Discard all workspace data, tombstones included (explicit reset). */
    fun reset() {
        synchronized(lock) {
            _kfmiopEditedYAxis.tryEmit(null)
            _kfmirlEditedYAxis.tryEmit(null)
            _kfmiopEditedXAxis.tryEmit(null)
            _kfmiopCalculatedMap.tryEmit(null)
        }
    }
}

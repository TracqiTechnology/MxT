package data.preferences

import data.model.EcuPlatform
import data.preferences.bin.BinFilePreferences
import data.preferences.platform.EcuPlatformPreference
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import support.GlobalTestStateSnapshot
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Bug #13 guard: [SharedAxisPreferences.onBinWriteCommitted] (BinWriter's
 * commit hook, run on whatever thread wrote) reads each replay cache and
 * re-emits the stored value with an advanced stamp. If a screen publishes a
 * newer value between that read and that emit, the rebase re-emits the OLDER
 * value over it and the newest calculation is lost. Same race class as bug #7.
 *
 * 8 threads: one publishes 1..[VALUES] through `set…` while seven run the
 * commit/rebase back to back. After every trial the newest value must be the
 * one served. Without the lock in SharedAxisPreferences this loses the newest
 * value within a few trials; with it, never.
 */
class SharedAxisPreferencesConcurrencyTest {

    private companion object {
        const val TRIALS = 300
        const val VALUES = 400
        const val REBASE_THREADS = 7
    }

    private lateinit var snapshot: GlobalTestStateSnapshot
    private lateinit var bin: File

    @BeforeTest
    fun setUp() {
        snapshot = GlobalTestStateSnapshot.capture()
        EcuPlatformPreference.platform = EcuPlatform.ME7
        bin = File.createTempFile("shared_axis_race_", ".bin")
        bin.writeBytes(ByteArray(0x200))
        BinFilePreferences.setFile(bin)
        SharedAxisPreferences.reset()
    }

    @AfterTest
    fun tearDown() {
        SharedAxisPreferences.reset()
        bin.delete()
        snapshot.restore()
    }

    @Test
    fun concurrentCommitNeverResurrectsAnOlderValueOverTheNewest() {
        // A commit whose pre- and post-stamp are both the current stamp: every
        // rebase is a pure read-modify-write of the stored value.
        val stamp = SharedAxisPreferences.WorkspaceStamp(bin.length(), bin.lastModified())
        val lost = mutableListOf<String>()

        repeat(TRIALS) { trial ->
            SharedAxisPreferences.reset()
            val done = AtomicBoolean(false)
            val start = CountDownLatch(1)
            val rebasers = List(REBASE_THREADS) {
                thread(name = "rebase-$it") {
                    start.await()
                    while (!done.get()) SharedAxisPreferences.onBinWriteCommitted(bin, stamp, stamp)
                }
            }
            val setter = thread(name = "set") {
                start.await()
                for (v in 1..VALUES) SharedAxisPreferences.setKfmiopEditedYAxis(arrayOf(v.toDouble()))
                done.set(true)
            }
            start.countDown()
            setter.join()
            rebasers.forEach { it.join() }

            val served = runBlocking { SharedAxisPreferences.kfmiopEditedYAxis.first() }?.single()
            if (served != VALUES.toDouble()) lost += "trial $trial served $served"
        }

        assertEquals(
            emptyList(), lost,
            "a concurrent commit re-emitted an older value over the newest ($VALUES) in ${lost.size}/$TRIALS trials"
        )
    }
}

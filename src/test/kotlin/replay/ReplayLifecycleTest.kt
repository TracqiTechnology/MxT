package replay

import data.parser.bin.BinParser
import data.parser.xdf.XdfParser
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * Proves the one-parser-lifecycle-per-JVM contract between [ReplayHarness] (which
 * starts XdfParser/BinParser once and reuses them) and [ReplayTestBase] (which
 * stops them in teardown): after a teardown-style stop, the next
 * [ReplayHarness.ensureStarted] must restart the collectors, in either direction
 * and independent of test-class order.
 *
 * Without [ReplayHarness.notifyCollectorsStopped] resetting the harness's started
 * flag, step 3 times out: ensureStarted() is a no-op, no collector is running, and
 * the XDF parse never publishes.
 */
@Tag("replay")
class ReplayLifecycleTest {

    /** Exactly what [ReplayTestBase.stopWiring] does to the shared parsers. */
    private fun stopAsReplayTestBaseTeardownDoes() {
        BinParser.stopCollectorsForTesting()
        XdfParser.stopCollectorsForTesting()
        ReplayHarness.notifyCollectorsStopped()
    }

    /**
     * Each step loads a DIFFERENT public XDF than the one before, so a stale
     * [XdfParser.tableDefinitions] emission left by a stopped collector can never
     * satisfy the load predicate — the step only passes when a live collector
     * really re-parsed.
     */
    private fun openAndAssertParsed(step: String, xdf: String, bin: String): Unit =
        ReplayHarness.open(
            xdf = ReplayFixtures.file(xdf),
            bin = ReplayFixtures.file(bin),
            timeoutMs = 60_000L
        ).use { session ->
            assertTrue(
                session.xdfLoaded,
                "$step: the XDF parse never published — the collectors were not (re)started"
            )
        }

    @Test
    fun `collectors restart after a ReplayTestBase-style stop, in either direction`() {
        // (1) Harness path first: open a public fixture, see the parse.
        openAndAssertParsed(
            "step 1 (initial ReplayHarness.open)",
            "example/me7/xdf/8D0907551M-20190711.xdf", "example/me7/bin/8D0907551M-0002.bin"
        )

        // (2) ReplayTestBase teardown path, then start the way the base does
        //     (ReplayHarness.ensureStarted) and load again.
        stopAsReplayTestBaseTeardownDoes()
        ReplayHarness.ensureStarted()
        openAndAssertParsed(
            "step 2 (ReplayTestBase-style restart after stop)",
            "example/med9/1K090711S.xdf", "example/med9/MED9_STOCK.bin"
        )

        // (3) Stop again, then a plain ReplayHarness.open() must restart the
        //     collectors itself. On a harness whose started flag never resets,
        //     this is the step that times out.
        stopAsReplayTestBaseTeardownDoes()
        openAndAssertParsed(
            "step 3 (ReplayHarness.open after stop)",
            "example/me7/xdf/8D0907551M-20190711.xdf", "example/me7/bin/8D0907551M-0002.bin"
        )
    }
}

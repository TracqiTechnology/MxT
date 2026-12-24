package support

import data.parser.afrlog.AfrLogParser
import data.parser.me7log.Me7LogParser
import domain.model.openloopfueling.align.AlignedLogs
import java.io.File
import kotlin.test.assertTrue

/**
 * The one ME7 log and Zeitronix export in `example/` that were recorded together (30 December 2018, five pulls).
 * Every other ME7 log there is from another day, so Open Loop refuses it with this export.
 */
object OpenLoopPair {
    val ME7_LOG = File("example/me7/logs/me7/log_typical_20181230_101420.csv")
    val WIDEBAND_LOG = File("example/me7/logs/ziet/zeitronix.csv")

    /**
     * Zeitronix time (seconds of the day) = ME7 `TimeStamp` + this, as
     * `src/test/resources/openloop/open_loop_pairing.py` finds it from the two files (no MxT code). The export's clock
     * is five hours off: the ME7 log started at 10:14:23.299 and the offset is 5:14:23.091.
     */
    const val OFFSET_SECONDS = 18863.091

    /** Both logs, read by the app's parsers and [OFFSET_SECONDS] apart. */
    fun read(): AlignedLogs {
        assertTrue(ME7_LOG.isFile, "ME7 log fixture missing: ${ME7_LOG.path}")
        return withWideband(ME7_LOG)
    }

    /** [me7Log], a cut of [ME7_LOG] that kept its times, with the Zeitronix export [offsetSeconds] apart. */
    fun withWideband(me7Log: File, offsetSeconds: Double = OFFSET_SECONDS): AlignedLogs {
        assertTrue(WIDEBAND_LOG.isFile, "Zeitronix fixture missing: ${WIDEBAND_LOG.path}")
        return AlignedLogs(
            Me7LogParser().parseLogFile(Me7LogParser.LogType.OPEN_LOOP, me7Log),
            AfrLogParser.parseFile(WIDEBAND_LOG),
            offsetSeconds,
        )
    }
}

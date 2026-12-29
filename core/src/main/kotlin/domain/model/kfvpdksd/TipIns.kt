package domain.model.kfvpdksd

import data.contract.Me7LogFileContract.Header
import data.parser.me7log.Me7LogParser
import domain.model.CalibrationDefaults
import domain.model.me7.Hack5120Mode

/** One tip-in of a log: the boost that is there [ratio] a window after ME7 asked for more than it had. */
data class TipIn(
    val startTime: Double,
    /** nmot where the window ends. */
    val rpm: Double,
    /** pvdks_w / pus_w where the window ends. */
    val ratio: Double,
    /** pvdks_w - pus_w where the window ends, hPa. */
    val boost: Double,
    /** Seconds from the start until pvdks_w reached pssol_w, or null when it did not within the give-up time. */
    val spoolSeconds: Double?,
)

/**
 * Finds tip-ins: pssol_w passing pvdks_w from below. Rows are read in file order and never across files (the parser
 * marks each file's first row, [Me7LogParser.isFirstRequest]), and a gap or a time that runs backwards ends the
 * search's window too. With a wastegate duty ceiling ("Base-spring only") a tip-in that reads a row above it is
 * thrown out.
 */
object TipIns {

    fun find(log: Map<Header, List<Double>>, windowSeconds: Double, maxWgdcPercent: Double? = null): List<TipIn> {
        val time = log[Header.TIME_STAMP_COLUMN_HEADER].orEmpty()
        val rpm = log[Header.RPM_COLUMN_HEADER].orEmpty()
        val baro = log[Header.BAROMETRIC_PRESSURE_HEADER].orEmpty()
        val boost = log[Header.ABSOLUTE_BOOST_PRESSURE_ACTUAL_HEADER].orEmpty()
        val stored = log[Header.REQUESTED_PRESSURE_HEADER].orEmpty()
        val request = stored.map(Me7LogParser::requestOf)
        val wgdc = log[Header.WASTEGATE_DUTY_CYCLE_HEADER].orEmpty()
        val n = minOf(time.size, rpm.size, baro.size, boost.size, request.size)
        if (n < 2) return emptyList()
        val scale = if (Hack5120Mode.detectHintFromBaro(baro) != null) 2.0 else 1.0

        fun aboveDuty(i: Int): Boolean =
            maxWgdcPercent != null && i < wgdc.size && wgdc[i].isFinite() && wgdc[i] > maxWgdcPercent

        /** Sample [i] follows the one before it in the same log. */
        fun continuous(i: Int): Boolean {
            if (Me7LogParser.isFirstRequest(stored[i])) return false
            val step = time[i] - time[i - 1]
            return step >= 0.0 && step < CalibrationDefaults.TIP_IN_MAX_SAMPLE_GAP_SECONDS
        }

        /** The first sample from [from] on at which pvdks_w reaches pssol_w, within the give-up time. */
        fun spool(from: Int): Double? {
            var i = from
            while (i < n && time[i] - time[from] <= CalibrationDefaults.TIP_IN_GIVE_UP_SECONDS) {
                if (i > from && !continuous(i)) return null
                if (request[i] < 0) return null
                if (boost[i] >= request[i]) return time[i] - time[from]
                i++
            }
            return null
        }

        val tipIns = mutableListOf<TipIn>()
        var i = 1
        while (i < n) {
            val starts = continuous(i) && request[i - 1] >= 0 && request[i - 1] <= boost[i - 1] && request[i] > boost[i]
            if (!starts) {
                i++
                continue
            }
            val end = time[i] + windowSeconds
            var j = i
            var highest = request[i]
            var thrownOut = aboveDuty(i - 1) || aboveDuty(i)
            // Walk to the first sample at or after the window's end.
            while (!thrownOut && time[j] < end - TIME_EPSILON) {
                j++
                if (j >= n || !continuous(j) || request[j] < 0) {
                    j-- // The stretch ends here: the hold-back below never walks on into the next one.
                    thrownOut = true
                    break
                }
                if (aboveDuty(j)) {
                    thrownOut = true
                    break
                }
                if (time[j] <= end + TIME_EPSILON) {
                    if (request[j] < request[i]) {
                        thrownOut = true
                        break
                    }
                    highest = maxOf(highest, request[j])
                }
            }
            if (thrownOut) {
                // A start that is thrown out holds the search back for its window all the same.
                while (j < n - 1 && time[j] < end - TIME_EPSILON && continuous(j + 1) && request[j + 1] >= 0) j++
                i = maxOf(j, i + 1)
                continue
            }
            val span = time[j] - time[j - 1]
            val part = if (span > 0) ((end - time[j - 1]) / span).coerceIn(0.0, 1.0) else 1.0
            fun at(values: List<Double>) = values[j - 1] + part * (values[j] - values[j - 1])
            val pressure = at(boost)
            val ambient = at(baro)
            if ((highest - boost[i]) * scale >= CalibrationDefaults.TIP_IN_MIN_REQUEST_RISE_HPA && ambient > 0) {
                tipIns += TipIn(
                    startTime = time[i],
                    rpm = at(rpm),
                    ratio = pressure / ambient,
                    boost = (pressure - ambient) * scale,
                    spoolSeconds = spool(i),
                )
            }
            i = maxOf(j, i + 1)
        }
        return tipIns
    }

    private const val TIME_EPSILON = 1e-6
}

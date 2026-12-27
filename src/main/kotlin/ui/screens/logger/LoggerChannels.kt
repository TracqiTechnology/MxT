package ui.screens.logger

import data.logger.LogSample
import data.logger.LogVariable
import java.util.Locale

/** The channels the Logger's tiles and boost chart read, by the names ME7Logger gives them. */
internal object LoggerChannels {
    val RPM = listOf("nmot", "nmot_w")
    val LOAD = listOf("rl_w", "rl")
    val LOAD_REQUESTED = listOf("rlsol_w")
    val COOLANT = listOf("tmot")
    const val BOOST_ACTUAL = "pvdks_w"
    const val BOOST_REQUESTED = "plsol_w"
    val BOOST_ACTUAL_NAMES = listOf("pvdg1_w", BOOST_ACTUAL, "psrg_w")
    val BOOST_REQUESTED_NAMES = listOf(BOOST_REQUESTED, "pvds_w", "pssol_w")
    val WASTEGATE = listOf("ldtvm", "ldtvm_w", "tvldste_w")
    val TIMING = listOf("zwout")
    const val KNOCK_PREFIX = "dwkrz_"

    fun find(variables: List<LogVariable>, names: List<String>): LogVariable? =
        names.firstNotNullOfOrNull { n -> variables.firstOrNull { it.name.equals(n, ignoreCase = true) } }

    /** The knock-retard channels of the log, one per cylinder. */
    fun knock(variables: List<LogVariable>): List<LogVariable> =
        variables.filter { it.name.startsWith(KNOCK_PREFIX, ignoreCase = true) }

    /** Cylinders pulling timing right now: "k of n". Null when the log carries no `dwkrz_*`. */
    fun knockingCylinders(variables: List<LogVariable>, sample: LogSample?): Pair<Int, Int>? {
        val channels = knock(variables).ifEmpty { return null }
        val k = channels.count { kotlin.math.abs(sample?.values?.getOrNull(it.index) ?: 0.0) > 0.0 }
        return k to channels.size
    }

    /** The largest knock retard magnitude of the channels in this row, with the unit the log gives them; null when no `dwkrz_*` is logged. */
    fun largestRetard(variables: List<LogVariable>, sample: LogSample?): Pair<Double, String>? {
        val channels = knock(variables).ifEmpty { return null }
        val values = channels.mapNotNull { sample?.values?.getOrNull(it.index) }
            .filter { it.isFinite() }
            .map { kotlin.math.abs(it) }
            .ifEmpty { return null }
        return values.max() to channels.first().unit.ifBlank { "°KW" }
    }

    /** A whole number without decimals, any other with one; thousands grouped. */
    fun format(value: Double): String =
        if (value == value.toLong().toDouble()) "%,d".format(Locale.US, value.toLong()) else "%,.1f".format(Locale.US, value)

    fun grouped(count: Int): String = "%,d".format(Locale.US, count)

    fun ordinal(n: Int): String = "$n" + when {
        n % 100 in 11..13 -> "th"
        n % 10 == 1 -> "st"
        n % 10 == 2 -> "nd"
        n % 10 == 3 -> "rd"
        else -> "th"
    }

    /** "5:25" for the log time from the first sample to the last. */
    fun clock(samples: List<LogSample>): String {
        val seconds = if (samples.isEmpty()) 0L else (samples.last().timestamp - samples.first().timestamp).toLong().coerceAtLeast(0)
        return "%d:%02d".format(Locale.US, seconds / 60, seconds % 60)
    }
}

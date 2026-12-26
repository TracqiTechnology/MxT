package ui.screens.ldrpid

import java.util.Locale

private const val MBAR_PER_PSI = 68.9475729

/**
 * How the page draws boost. The tables hold relative pressure in psi; a car that reports absolute pressure reads it
 * back in mbar over the ambient pressure its logs measured.
 */
enum class BoostDisplay(val unit: String, val errorUnit: String, val decimals: Int) {
    PSI_OVER_AMBIENT("psi over ambient", "psi", 1),
    MBAR_ABSOLUTE("mbar absolute", "mbar", 0);

    /** A boost over ambient in mbar, as it is drawn. [ambientMbar] is the ambient it was measured against. */
    fun fromRelativeMbar(relativeMbar: Double, ambientMbar: Double): Double =
        if (this == PSI_OVER_AMBIENT) relativeMbar / MBAR_PER_PSI else relativeMbar + ambientMbar

    fun fromRelativePsi(relativePsi: Double, ambientMbar: Double): Double =
        fromRelativeMbar(relativePsi * MBAR_PER_PSI, ambientMbar)

    /** A difference of two pressures: the ambient cancels. */
    fun differenceFromMbar(mbar: Double): Double =
        if (this == PSI_OVER_AMBIENT) mbar / MBAR_PER_PSI else mbar

    fun format(value: Double): String = "%.${decimals}f".format(Locale.ROOT, value)
}

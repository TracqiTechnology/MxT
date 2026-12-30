package data.logger

/** A file column that reports more than one finite nonzero value cannot identify a one-bit flag. */
internal class LoggedFlagColumn {
    private var nonzeroValue: Double? = null

    var isWholeByte: Boolean = false
        private set

    fun sample(value: Double) {
        if (isWholeByte || !value.isFinite() || value == 0.0) return
        val previous = nonzeroValue
        if (previous == null) nonzeroValue = value
        else if (previous != value) isWholeByte = true
    }
}

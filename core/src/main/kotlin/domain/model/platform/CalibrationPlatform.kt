package domain.model.platform

enum class CalibrationPlatform(val badgeLabel: String?) {
    STOCK("Stock"),
    ME7_5120("5120"),
    FITS_BOTH(null),
    MED17_DS1("DS1"),
    CANNOT_TELL(null),
}

data class PlatformPair(val definition: CalibrationPlatform, val binary: CalibrationPlatform) {
    val mismatchLabel: String?
        get() {
            val definitionName = definition.badgeLabel ?: return null
            val binaryName = binary.badgeLabel ?: return null
            if (definition == binary) return null
            return "$definitionName definition · ${if (binary == CalibrationPlatform.STOCK) "stock" else binaryName} binary"
        }
}

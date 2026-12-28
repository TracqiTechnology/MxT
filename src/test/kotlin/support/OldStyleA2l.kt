package support

/** Hand-written A2Ls with invented names and addresses, one for each way of writing an address. */
object OldStyleA2l {

    /** One MEASUREMENT whose only address is in a `/begin IF_DATA` block, which is not read. */
    val noReadableAddress = a2l(
        """
        /begin MEASUREMENT block_only "protocol blob" UBYTE CM_raw 0 0 0 255
            /begin IF_DATA ASAP1B_ADDRESS KP_BLOB 0x381300 /end IF_DATA
        /end MEASUREMENT
        """,
    )

    /** One MEASUREMENT with its address in an IF_DATA line: `ext_word`, 2 bytes at 0x381234. */
    val lineForm = a2l(
        """
        /begin MEASUREMENT ext_word "external RAM" UWORD CM_raw 0 0 0 65535
            IF_DATA DIM_X 0x381234 EXTERN WORD
        /end MEASUREMENT
        """,
    )

    /** No MEASUREMENT at all. */
    val noMeasurements = a2l("")

    private fun a2l(measurements: String) = """
        /begin COMPU_METHOD CM_raw "raw counts" RAT_FUNC "%5.0" "-" COEFFS 0 1 0 0 0 1
        /end COMPU_METHOD
    """.trimIndent() + "\n" + measurements.trimIndent() + "\n"
}

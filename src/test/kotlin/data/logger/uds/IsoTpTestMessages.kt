package data.logger.uds

/**
 * Reconstruct ISO-TP messages from raw CAN frames.
 * Groups frames into complete messages by detecting SF/FF/CF patterns.
 */
internal fun reconstructIsoTpMessages(frames: List<CanFrame>): List<ByteArray> {
    val messages = mutableListOf<ByteArray>()
    var currentMsg: MutableList<Byte>? = null
    var remaining = 0

    for (frame in frames) {
        val d = frame.data
        if (d.isEmpty()) continue
        val pci = d[0].toInt() and 0xF0

        when (pci) {
            0x00 -> {
                // Single Frame: length in low nibble
                val len = d[0].toInt() and 0x0F
                if (len > 0 && len <= 7) {
                    messages.add(d.copyOfRange(1, 1 + len))
                }
            }
            0x10 -> {
                // First Frame: length in bits [11:8] from byte 0, bits [7:0] from byte 1
                val len = ((d[0].toInt() and 0x0F) shl 8) or (d[1].toInt() and 0xFF)
                currentMsg = mutableListOf()
                for (i in 2 until minOf(8, d.size)) {
                    currentMsg.add(d[i])
                }
                remaining = len - (minOf(8, d.size) - 2)
            }
            0x20 -> {
                // Consecutive Frame
                if (currentMsg != null && remaining > 0) {
                    val bytesToCopy = minOf(7, remaining)
                    for (i in 1..minOf(bytesToCopy, d.size - 1)) {
                        currentMsg.add(d[i])
                    }
                    remaining -= bytesToCopy
                    if (remaining <= 0) {
                        messages.add(currentMsg.toByteArray())
                        currentMsg = null
                    }
                }
            }
            0x30 -> { /* Flow Control — skip */ }
        }
    }
    return messages
}

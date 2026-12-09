package domain.model.wdkugdn

import data.parser.xdf.AxisDefinition
import data.parser.xdf.TableDefinition
import domain.math.map.Map3d
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * The maps WDKUGDN is calculated from, built by the test from the stock 8D0907551M 0002 bytes with the public 2019 XDF's
 * equations (KFURL 0.000005, KFPRG 0.039063 over its first 3 cam rows, KUMSRL 0.000008, WDKUGDN / KFWDKMSN 0.001526). It
 * does not go through MxT's parser. Addresses: DAMOS C22mb31g.dam address - 0x800000 (see derive_wdkugdn_161.py).
 */
object Stock0002 {
    val bytes: ByteArray by lazy { File("example/me7/bin/8D0907551M-0002.bin").readBytes() }
    private val buf: ByteBuffer get() = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)

    fun u16(at: Int, i: Int = 0): Int = buf.getShort(at + 2 * i).toInt() and 0xFFFF

    const val PCT = 0.001526
    const val KUMSRL_ADDRESS = 0x10D6C
    const val KLAF_ADDRESS = 0x14766

    val wdkugdnWords: List<Int> get() = List(12) { u16(0x14B56, it) }
    val rpm: List<Double> get() = List(12) { (bytes[0x100A4 + it].toInt() and 0xFF) * 40.0 }

    fun wdkugdn() = Map3d(rpm.toTypedArray(), arrayOf(0.0), arrayOf(Array(12) { u16(0x14B56, it) * PCT }))

    fun kfwdkmsn(): Map3d {
        val kgh = Array(16) { u16(0x1BECA, it) * 0.1 }
        val rpm = Array(6) { u16(0x1BEEA, it) * 0.25 }
        return Map3d(rpm, kgh, Array(16) { r -> Array(6) { c -> u16(0x1BEF6, r * 6 + c) * PCT } })
    }

    /** KFURL: 6 cam rows (y, 0.001953 per count in the XDF) x 10 rpm columns (x, 0.25 per count). */
    fun kfurl(factor: Double = 0.000005): Map3d = table(0x1BDAA, 0x1BDB6, 0x1BDCA, rows = 6, factor)

    /** KFPRG as the 2019 XDF defines it: only the first 3 of the BIN's 6 cam rows. */
    fun kfprg(rows: Int = 3, factor: Double = 0.039063): Map3d = table(0x1BD0E, 0x1BD1A, 0x1BD2E, rows, factor)

    private fun table(camAt: Int, rpmAt: Int, zAt: Int, rows: Int, factor: Double) = Map3d(
        Array(10) { u16(rpmAt, it) * 0.25 }, Array(rows) { u16(camAt, it) * 0.001953 },
        Array(rows) { r -> Array(10) { c -> u16(zAt, r * 10 + c) * factor } }
    )

    val kumsrl: Double get() = (bytes[KUMSRL_ADDRESS].toInt() and 0xFF) * 0.000008

    /** KLAF at 0.95: word 450 of the 501-word curve at 0x14766, / 65536. */
    val klafAt095: Double get() = u16(KLAF_ADDRESS, 450) / 65536.0

    fun inputs(klaf: Double) = Wdkugdn.Inputs(wdkugdn(), kfwdkmsn(), kfurl(), kfprg(), kumsrl, klaf)

    fun axis(unit: String, equation: String = "X", address: Int = 0x1000, count: Int = 1) = AxisDefinition(
        id = "z", type = 0, address = address, indexCount = count, sizeBits = 16, rowCount = 1, columnCount = count,
        unit = unit, equation = equation, varId = "X", axisValues = emptyList()
    )

    fun definition(name: String, description: String = "", unit: String = "", equation: String = "X") =
        TableDefinition(name, description, null, null, axis(unit, equation))
}

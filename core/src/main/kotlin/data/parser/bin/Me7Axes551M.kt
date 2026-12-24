package data.parser.bin

import data.parser.xdf.AxisDefinition
import data.parser.xdf.TableDefinition

/**
 * Axes of the ME7 551M that the 2017 XDFs, the 2019 KP and the 2019 XDF with the 16-bit KFLDHBN take from another place
 * than the ECU's code does. The 2019 XDF has them right, and so has Bosch's description of the software.
 *
 * Most of the wrong places hold sensible numbers, so nothing on the screen would tell: KFTARX's rows would be labelled
 * 400 to 6000 rpm where the ECU uses them for 1000 to 6000, and an edited breakpoint would land in bytes this map does
 * not read.
 */
internal object Me7Axes551M {

    private class Place(val address: Int, val sizeBits: Int, val count: Int)

    private val RPM_16BIT = Place(0x12AB6, 16, 8)
    private val RPM_BOOST = Place(0x10085, 8, 8)
    private val RPM_MONITOR = Place(0x14075, 8, 8)
    private val RPM_PEDAL = Place(0x11F40, 8, 8)
    private val RPM_START = Place(0x18267, 8, 16)
    private val TEMPERATURE_IDLE = Place(0x18303, 8, 6)
    private val TEMPERATURE_WARMUP = Place(0x10158, 8, 12)

    /** By the address of a map's values and the axis a definition gives it: the axis the ECU reads. */
    private val PLACES: Map<Pair<Int, Int>, Place> = buildMap {
        fun axis(wrong: Int, right: Place, vararg maps: Int) = maps.forEach { put(it to wrong, right) }
        axis(0x15FD8, RPM_16BIT, 0x1DBD2, 0x1DC52, 0x1DA52, 0x1DAD2) // KFTARX, KFTARXZK, KFFLLDE, KFFSLDE
        axis(0x12AE2, RPM_16BIT, 0x19749) // KFWPLGTA
        axis(0x197B6, RPM_BOOST, 0x19816, 0x197E2, 0x197EA, 0x19856, 0x1985E, 0x19866) // KFLDHBN, TABLDOBN, TLDOBAN, LDORXN, LDPBN, RLKRLDA
        axis(0x1407E, RPM_MONITOR, 0x14129) // KFMDZOF_UM
        axis(0x11F34, RPM_PEDAL, 0x11F8D) // WPEDKO
        axis(0x18278, RPM_START, 0x1CB3E) // KFDYES
        axis(0x1830A, TEMPERATURE_IDLE, 0x19A58, 0x19A5F, 0x19A65, 0x19A7C) // NFSM, NLL2M_0_A, NLL2M_1_A, NLLM
        axis(0x10165, TEMPERATURE_WARMUP, 0x18CEF, 0x18D7F) // KFFWL_0_A, KFFWL_1_A
    }

    /** Whether [bytes] are the 551M's software: every one of its axes above has its count in front. */
    fun isIn(bytes: ByteArray): Boolean = PLACES.values.distinct().all { place ->
        val width = place.sizeBits / 8
        place.address + place.count * width <= bytes.size &&
            (1..width).all { bytes[place.address - width + it - 1].toInt() == if (it == 1) place.count else 0 }
    }

    /** [def] with the axes the ECU reads, or null when they are the ones it has. */
    fun corrected(def: TableDefinition): TableDefinition? {
        fun ecu(axis: AxisDefinition?): AxisDefinition? {
            val place = axis?.let { PLACES[def.zAxis.address to it.address] } ?: return axis
            return if (place.sizeBits == axis.sizeBits && place.count == axis.indexCount) axis.copy(address = place.address) else axis
        }
        return def.copy(xAxis = ecu(def.xAxis), yAxis = ecu(def.yAxis)).takeIf { it != def }
    }
}

package domain.session

import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.roundToInt

/**
 * The definition and BIN of the made-up MED17 documentation car (`Med17ScreenshotExample`, which the tests' source set
 * cannot see), without its logs. Invented values only.
 */
internal class Med17MadeUpCar(directory: File) {
    val bin = directory.resolve("med17-example.bin")
    val xdf = directory.resolve("med17-example.xdf")

    init {
        directory.mkdirs()
        val file = Med17MadeUpDefinition()
        val rpmBreakpoints = listOf(1000, 1800, 2600, 3400, 4200, 5000, 5800, 6600)
        val rpm = file.axis(rpmBreakpoints, "rpm")
        val monitorRpm = file.axis(rpmBreakpoints, "rpm")
        val loadBreakpoints = listOf(20, 40, 65, 90, 120, 150, 180, 205)
        val torqueLoad = file.axis(loadBreakpoints, "%")
        val monitorLoad = file.axis(loadBreakpoints, "%")
        val ignitionLoad = file.axis(loadBreakpoints, "%")
        val lambdaLoad = file.axis(loadBreakpoints, "%")
        val fuelLoad = file.axis(loadBreakpoints, "%")
        val torque = file.axis(listOf(0, 15, 30, 45, 60, 75, 90, 100), "%")
        val pedal = file.axis(listOf(0, 10, 25, 40, 55, 70, 85, 100), "%")
        val duty = file.axis(listOf(0, 15, 30, 45, 60, 75, 90, 100), "%")
        val boost = file.axis(listOf(0, 160, 320, 480, 640, 800, 960, 1120), "hPa")
        val ambientPressure = file.axis(listOf(650, 800, 900, 1000, 1080), "hPa")
        val temperature = file.axis(listOf(-20, -5, 10, 20, 30, 45, 60, 80), "°C")
        val voltage = file.axis(listOf(8, 10, 12, 14, 16), "V")

        file.scalar("KRKATE", 0.041, 0.0001)
        file.scalar("KRKATEPFI", 0.074, 0.0001)
        file.map("TVUB_PFI", voltage, unit = "ms", step = 0.01) { x, _ -> 2.0 - 0.31 * x }
        for (name in listOf("MDNORM", "MoF_trqNorm_C", "MoX_trqNorm_C")) file.scalar(name, 410, unit = "Nm")
        file.map("KFMIOP", torqueLoad, rpm, "%", 0.1) { x, y -> 8.0 + 12.0 * x - 0.2 * y }
        file.map("KFMIRL", torque, rpm, "%", 0.1) { x, y -> 20.0 + 24.0 * x - 0.2 * y }
        file.map("KFMIW_UM", monitorLoad, monitorRpm, "%", 0.1) { x, y -> 7.0 + 12.0 * x - 0.2 * y }
        file.map("KFZW", ignitionLoad, rpm, "°KW", 0.1) { x, y -> 24.0 - 2.8 * x + 0.8 * y }
        file.map("KFZWOP", ignitionLoad, rpm, "°KW", 0.1) { x, y -> 27.0 - 1.9 * x + 0.6 * y }
        file.map("KFZWOP_UM", ignitionLoad, rpm, "°KW", 0.1) { x, y -> 27.0 - 1.9 * x + 0.6 * y }
        val pedalMaps = listOf("AccPed_trqEng1_MAP", "AccPed_trqEng2_MAP", "MoX_trqEngAPP_MAP") +
            (0..2).map { "MoF_trqEngAPP_${it}_MAP" }
        for (name in pedalMaps) {
            file.map(name, pedal, rpm, "Nm") { x, y -> (54.0 - y) * x }
        }
        file.map("MoX_trqOfs_MAP", pedal, rpm, "Nm") { x, _ -> 4.0 + x }
        for (name in listOf("AccPed_trqEngMax_C", "MoX_trqEngAPPMax_C", "MoF_trqEngAPPMax_C")) {
            file.scalar(name, 430, unit = "Nm")
        }
        file.map("KLMDMXNMOT", rpm, unit = "Nm") { x, _ -> 300.0 + 15 * x }
        file.map("KFMDRLMXNMOT", rpm, unit = "Nm") { x, _ -> 310.0 + 14 * x }

        for ((fuelIndex, fuel) in listOf("Gasoline", "Ethanol").withIndex()) {
            for (switch in 0..1) {
                val slot = "$fuel $switch"
                file.scalar("KRKATE $slot", 0.041 + fuelIndex * 0.005 + switch * 0.001, 0.0001)
                file.scalar("KRKATEPFI $slot", 0.074 + fuelIndex * 0.006 + switch * 0.001, 0.0001)
                file.map("PFI share normal op HOM warm $slot", fuelLoad, rpm, "%", 0.1) { x, y ->
                    15.0 + 3 * x + y + fuelIndex * 4 + switch
                }
                for (mode in 1..3) {
                    file.map("InjSys_RelMCorHom${mode}_MAP $slot", fuelLoad, rpm, "-", 0.001) { x, y ->
                        0.98 + x * 0.003 + y * 0.002 + mode * 0.002
                    }
                }
                file.map("KFLBTS $slot", lambdaLoad, rpm, "lambda", 0.001) { x, y ->
                    1.0 - (x - 2).coerceAtLeast(0) * 0.025 - y * 0.001 + fuelIndex * 0.008 + switch * 0.006
                }
                file.map("Ignition GDI ex cam control/std valve lift (MAIN) $slot", ignitionLoad, rpm, "°KW", 0.1) { x, y ->
                    23.0 - 2.7 * x + 0.8 * y + fuelIndex + switch
                }
                file.map("KFVNTUXS $slot", ambientPressure, rpm, "-", 0.001) { x, y ->
                    1.62 + y * 0.12 - x * 0.035 + switch * 0.08 + fuelIndex * 0.025
                }
                file.map("KFRLXTSRN $slot", temperature, rpm, "%", 0.1) { x, y ->
                    202.0 - x * 3.5 + y + switch * 4
                }
                file.map("KFVVTVATU $slot", temperature, rpm, "-", 0.001) { x, y ->
                    2.53 - x * 0.015 + y * 0.008 + switch * 0.06
                }
            }
        }
        for (mode in 1..3) {
            file.map("InjSys_RelMCorHom${mode}_MAP", fuelLoad, rpm, "-", 0.001) { x, y ->
                0.98 + x * 0.003 + y * 0.002 + mode * 0.002
            }
        }
        file.map("KLTAIKRBTS", rpm, unit = "°C") { x, _ -> 845.0 + 6 * x }
        file.map("CoEng_ratLamHomMin_Crv", temperature, unit = "lambda", step = 0.001) { x, _ -> 0.77 - x * 0.002 }
        file.scalar("PVDSRXABS", 2540, unit = "hPa")
        file.map("KFLDRL", duty, rpm, "%", 0.1) { x, y -> 13.0 * x + 0.5 * y }
        file.map("KFLDIMX", boost, rpm, "%", 0.1) { x, y -> 10.0 + 8 * x + 0.5 * y }
        file.map("KFLDIOPU", ambientPressure, rpm, "%", 0.1) { x, _ -> (4.0 - x) * 1.4 }
        for ((name, scale) in listOf("KFLDRQ0" to 1.0, "KFLDRQ1" to 0.4, "KFLDRQ2" to 0.2)) {
            file.map(name, boost, rpm, "-", 0.001) { x, y -> scale * (0.7 + 0.04 * x + 0.01 * y) }
        }
        file.map("LDIATA", temperature, unit = "%", step = 0.1) { x, _ -> -4.4 + x * 0.9 }
        file.map("BstCtl_rIntglLimAmbT_M", temperature, rpm, "%", 0.1) { x, y -> -2.0 + x * 0.5 + y * 0.1 }
        for ((prefix, limit) in listOf("PIntkVUs" to "PSRMX", "PThrVlvUs" to "PVDMX")) {
            file.scalar("${prefix}_facCnvnSlopAdc_C", 760, 0.1, "hPa/V")
            file.scalar("${prefix}_pADCVltgTrfPresOfs_C", -200, 0.1, "hPa")
            file.scalar("${prefix}_uThresMax_C", 4.75, 0.01, "V")
            file.scalar("${prefix}_uThresMin_C", 0.25, 0.01, "V")
            file.scalar(limit, 3100, unit = "hPa")
        }
        file.write(bin, xdf)
    }
}

internal const val RKW_DNWA = "Rel fuel mass fac inj type corr HO1"
internal const val IGNITION_DNWA = "Ignition GDI+-PFI ex cam control/std valve lift (MAIN)"

/**
 * A MED17 definition by the names of the bundled DNWA profile, which differ from the first MED17 profile's for
 * ignition and for the fuel correction. Every map shares one engine-speed axis. Invented values only.
 */
internal fun med17DnwaDefinition(directory: File): Pair<File, File> {
    val definition = Med17MadeUpDefinition()
    val rpm = definition.axis(listOf(1000, 2000, 3000, 4000), "rpm")
    val load = definition.axis(listOf(20, 60, 100, 140), "%")
    fun map(title: String, unit: String, description: String) =
        definition.map(title, load, rpm, unit, 0.1, description) { x, y -> 10.0 + x + y }
    // A definition's ratio unit is often "-", where the profile writes "--": only the title then matches.
    map(RKW_DNWA, "-", "InjSys_RelMCorHom1_MAP rl_w(%) vs nmot_w(1/min) = --")
    for ((title, suffix) in listOf("" to "", " BDE op" to "GDI", " SRE op" to "PFI",
        " BDE must be able to SRE" to "GDIPFI")) {
        map(
            "Opt model ref ignition$title", "°KW",
            "ZWOPTL1_CL.TrqMod_agOpt.TrqMod_agOpt${suffix}_GM rlmdzs_w(%) vs nmot_w(1/min) = Grad KW",
        )
    }
    for (fuel in listOf("Gasoline 0", "Ethanol 0")) {
        map("$IGNITION_DNWA $fuel", "°KW", "IgCtl_agGDIPFIOut_GM_0_ $fuel rlzwgru_w(%) vs nmot_w(1/min)")
    }
    map("$IGNITION_DNWA Gasoline 1", "°KW", "$IGNITION_DNWA Gasoline 1")
    val bin = directory.resolve("dnwa.bin")
    val xdf = directory.resolve("dnwa.xdf")
    definition.write(bin, xdf)
    return bin to xdf
}

internal class Med17MadeUpDefinition {
    data class Axis(val address: Int, val size: Int, val unit: String)

    private val bytes = ByteBuffer.allocate(0x8000).order(ByteOrder.LITTLE_ENDIAN).apply { position(0x100) }
    private val tables = mutableListOf<String>()

    fun axis(values: List<Int>, unit: String): Axis {
        val address = bytes.position()
        values.forEach { bytes.putShort(it.toShort()) }
        return Axis(address, values.size, unit)
    }

    fun scalar(name: String, value: Number, step: Double = 1.0, unit: String = "-") =
        map(name, unit = unit, step = step) { _, _ -> value.toDouble() }

    fun map(
        name: String,
        x: Axis? = null,
        y: Axis? = null,
        unit: String,
        step: Double = 1.0,
        description: String = name,
        value: (col: Int, row: Int) -> Double,
    ) {
        val rows = y?.size ?: 1
        val cols = x?.size ?: 1
        val address = bytes.position()
        repeat(rows) { row ->
            repeat(cols) { col -> bytes.putShort((value(col, row) / step).roundToInt().toShort()) }
        }
        if (unit == "°KW") {
            // The example has no hidden ignition copies. Reserve space with out-of-domain values.
            repeat(rows * cols * 2) { bytes.putShort(Short.MIN_VALUE) }
        }
        tables += """
            <XDFTABLE>
                <title>$name</title>
                <description>$description</description>
                ${x?.let { axisXml("x", it, 1, cols, 1.0) }.orEmpty()}
                ${y?.let { axisXml("y", it, rows, 1, 1.0) }.orEmpty()}
                ${axisXml("z", Axis(address, rows * cols, unit), rows, cols, step)}
            </XDFTABLE>
        """.trimIndent()
    }

    private fun axisXml(id: String, axis: Axis, rows: Int, cols: Int, step: Double) = """
        <XDFAXIS id="$id">
            <EMBEDDEDDATA mmedaddress="0x${axis.address.toString(16)}" mmedelementsizebits="16"
                mmedtypeflags="0x03" mmedrowcount="$rows" mmedcolcount="$cols"/>
            <indexcount>${axis.size}</indexcount>
            <units>${axis.unit}</units>
            <MATH equation="$step * X"><VAR id="X"/></MATH>
        </XDFAXIS>
    """.trimIndent()

    fun write(bin: File, xdf: File) {
        bin.writeBytes(bytes.array())
        xdf.writeText("""
            <XDFFORMAT version="1.60">
            <XDFHEADER><deftitle>MED17 example</deftitle><description>Made-up documentation definition</description></XDFHEADER>
            ${tables.joinToString("\n")}
            </XDFFORMAT>
        """.trimIndent())
    }
}

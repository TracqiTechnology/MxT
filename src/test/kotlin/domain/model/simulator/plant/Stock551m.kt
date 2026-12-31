package domain.model.simulator.plant

import data.contract.LogHeaderConfig
import data.model.EcuPlatform
import data.parser.xdf.XdfParser
import java.io.File
import java.io.FileInputStream

/** The public 8D0907551M-0002 stock BIN, its XDF and four of its logs, parsed once. */
object Stock551m {
    val bin = File("example/me7/bin/8D0907551M-0002.bin")

    val definitions by lazy {
        FileInputStream(File("example/me7/xdf/8D0907551M-20190711.xdf")).use { XdfParser.parseToList(it) }.second
    }

    val snapshot by lazy { EcuCalibrationSnapshot.fromBin(bin, definitions, EcuPlatform.ME7, label = "551M stock") }

    val samples by lazy {
        val logs = listOf("20180722_131032", "20190105_094614", "20190623_172212", "20200922_105012")
            .map { File("example/me7/logs/me7/log_typical_$it.csv") }
        PlantLogLoader.loadFiles(logs, EcuPlatform.ME7, headers = LogHeaderConfig.DEFAULT)
    }

    val plant by lazy { EnginePlantCalibrator.calibrate(samples, snapshot) }
}

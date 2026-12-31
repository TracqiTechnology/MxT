package ui.screens.logger

import data.contract.LogHeaderConfig
import data.logger.uds.StandardUdsDids
import data.logs.LogChannelCheck
import data.project.Car
import domain.model.med17.rows.Med17RowChannels
import domain.model.platform.CalibrationPlatform
import domain.port.CalibrationState
import ecu.api.EcuLogAdapter.LogConsumer
import ecu.registry.EcuModules
import ui.screens.logs.LogTool
import java.util.Locale

data class LoggerStepVariables(
    val selected: Set<String> = emptySet(),
    val missing: List<Pair<String, String>> = emptyList(),
    val needsStockRowChannels: Boolean = false,
) {
    companion object {
        fun forCar(
            car: Car,
            available: List<String>,
            calibration: CalibrationState,
            headers: LogHeaderConfig,
            standardUds: Boolean = false,
        ): LoggerStepVariables {
            val selected = linkedSetOf<String>()
            val missing = linkedSetOf<Pair<String, String>>()
            val stock = calibration.platformPair.definition == CalibrationPlatform.STOCK
            val workflow = EcuModules.forPlatform(car.family).workflow
            val ds1Reader = LogChannelCheck.ds1Reader(car)
            val ds1Only = LogChannelCheck.ds1OnlyNames(car, headers)
            val supported = available.filterNot { it.lowercase(Locale.ROOT) in ds1Only }
            val byName = supported.associateBy { it.lowercase(Locale.ROOT) }
            var needsStockRows = false
            for (tool in LogTool.entries) {
                if (!tool.appliesTo(car.family)) continue
                val step = tool.step() ?: continue
                if (tool != LogTool.DUAL_INJECTION && calibration.tables.isNotEmpty() &&
                    !workflow.offersStep(step, calibration.tables)) continue
                val label = tool.labelFor(car.family, calibration.tables)
                // The one MAF page reads a drive for both loops, so it is logged with what either of them needs.
                // Boost Control's drive also logs the requested pressure and load, where the family's logs are analysed.
                val analysed = tool == LogTool.LDRPID && EcuModules.forPlatform(car.family).optimizer.supported
                val consumers = listOfNotNull(
                    tool.consumer, LogConsumer.OPEN_LOOP.takeIf { tool == LogTool.MAF }, LogConsumer.OPTIMIZER.takeIf { analysed }
                )
                for (channel in consumers.flatMap { LogChannelCheck.stepChannels(headers, it, ds1Reader, stock) }.distinct()) {
                    if (stock && channel.displayName in Med17RowChannels.STOCK_LOGGER) needsStockRows = true
                    val exact = channel.aliases.mapNotNull { byName[it.lowercase(Locale.ROOT)] }
                    val aliases = if (standardUds) exact else exact.take(1)
                    val prefixed = if (channel.prefixAliases.isEmpty()) emptyList() else {
                        supported.filter { name -> channel.prefixAliases.any { name.startsWith(it, ignoreCase = true) } }
                    }
                    val matches = aliases + prefixed
                    if (matches.isEmpty()) missing.add(label to channel.displayName)
                    selected += matches
                }
            }
            if (standardUds) addBankCompanions(selected, byName)
            return LoggerStepVariables(selected, missing.toList(), needsStockRows)
        }

        private fun addBankCompanions(selected: MutableSet<String>, available: Map<String, String>) {
            val bankTwo = StandardUdsDids.ALL.filter { it.alias.endsWith("B2") }.associateBy { it.alias.dropLast(2) }
            for (name in selected.toList()) {
                val alias = StandardUdsDids.BY_NAME[name]?.alias ?: continue
                val twin = bankTwo[alias.removeSuffix("B1")] ?: continue
                available[twin.name.lowercase(Locale.ROOT)]?.let(selected::add)
            }
        }
    }
}

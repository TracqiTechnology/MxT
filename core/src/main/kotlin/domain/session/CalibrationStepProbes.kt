package domain.session

import domain.model.boostrequest.Ds1LimitFile
import domain.model.med17.torque.Med17TorqueMaps
import domain.model.injector.InjectorTables
import domain.model.krkte.InjectorConsumption
import domain.model.krkte.KrkteCalculator
import domain.model.me7.Me7ProtectionMaps
import domain.model.me7.Me7ProtectionMaps.Me7MapSpec
import domain.port.CalibrationMapSlot
import domain.port.CalibrationMapSlot.*
import ecu.api.EcuWorkflowDescriptor
import ecu.api.EcuWorkflowDescriptor.CalibrationStepId
import ecu.api.EcuWorkflowDescriptor.CalibrationStepId.*
import ecu.api.MapWriteTargetPolicy.CalibrationMapFamily
import java.util.Locale

/** The descriptor controls the existence and order of steps. This catalogue tracks map ownership per write. */
internal fun calibrationStepProbes(
    workflow: EcuWorkflowDescriptor,
    mafTyped: MafTypedCells = MafTypedCells(),
): List<StepProbe> = buildList {
    if (workflow.capabilities.hasDualInjection) {
        add(injectorProbe("Port Injector", KRKTE_PFI, CalibrationMapFamily.KRKATE_PFI))
        add(injectorProbe("Direct Injector", KRKTE_GDI, CalibrationMapFamily.KRKATE_GDI))
        add(injectorDeadTimeProbe())
        add(pfiShareProbe())
    } else {
        if (workflow.capabilities.usesFgat0InsteadOfKrkte) {
            add(ownership(INJECTORS, workflow.nomenclature.fuelingPrimaryTabLabel, emptyList(), "FGAT0", "KHFM"))
        } else {
            add(krkteProbe(workflow.nomenclature.fuelingPrimaryTabLabel))
        }
        add(injectorOwnership("TVUB", listOf("TVUB", "TVUBAT")))
        add(injectorOwnership("TEMIN", listOf("TEMIN"), companions = listOf("TEMINVA")))
        add(injectorOwnership("FKKVS", listOf("FKKVS")))
    }
    if (workflow.capabilities.hasMlhfmTable) {
        add(mafProbe(mafTyped))
    }
    lambdaTargetProbe(workflow)?.let(::add)
    add(fuelTrimProbe())
    add(mapSensorProbe())
    add(pressureSensorsProbe())
    add(veModelProbe())
    add(alphaNProbe())
    add(displacementProbe())
    add(torqueTimingProbe(workflow))
    add(ownership(TORQUE_TIMING, "KFMIRL", listOf(KFMIRL)))
    if (workflow.platform != data.model.EcuPlatform.MED17) {
        add(ownership(TORQUE_TIMING, "KFZWOP", listOf(KFZWOP), "KFZWOP2", "KFZW_UM"))
    }
    add(ownership(TORQUE_TIMING, "KFZW", listOf(KFZW), "KFZW2"))
    add(knockProbe())
    add(ownership(TORQUE_TIMING, "Torque Monitor", emptyList(), "KFMI_UM", "KFMIZUFIL", "KFMIZUOF", "KFZW_UM"))
    add(StepProbe(FlowStop(TORQUE_TIMING, "Pedal"), { inputs ->
        // MED17 names its driver pedal maps otherwise; ME7 has the monitor's map behind the Pedal tab's tick.
        Med17TorqueMaps.driverPedals(inputs.tables).map { it.first } +
            inputs.definitionsNamed("KFPED", "KFPEDR", "KFPEDL", "KFMPED_UM")
    }))
    add(StepProbe(FlowStop(BOOST_REQUEST), { inputs ->
        listOf(Me7MapSpec.LDRXN, Me7MapSpec.LDRXNZK, Me7MapSpec.KFLDHBN).mapNotNull {
            Me7ProtectionMaps.resolve(inputs.tables, it, inputs.workspace.openCarHack5120)?.first
        } + inputs.definitionsNamed("LDRXN", "LDRXNZK", "KFLDHBN", "KLDLMX", "KFVNTUXS")
    }))
    add(throttleHandoffProbe())
    add(boostLinearizationProbe())
    add(pidGainProbe())
    add(ownership(BOOST_CONTROL, "Faults", emptyList(), "NDLDRAPU", "TDLDRA", "EDLDRP", "SDLDRL"))
    add(StepProbe(FlowStop(INTAKE_TEMP), { inputs ->
        inputs.definitionsNamed(
            "KFTARX", "KFTARXZK", "LDIATA", "FWFTBRTA", "KFZWWLNM", "BSTCTL_RINTGLLIMAMBT_M"
        ) +
            // MED17's page types the load limit too, on each map switch's own table.
            Ds1LimitFile.resolve(inputs.tables).load.values.map { it.definition }
    }))
    workflow.settingsPages.forEach { page ->
        add(ownership(page.step, null, emptyList(), *page.names.toTypedArray()))
    }
}

private fun krkteProbe(view: String) = StepProbe(
    stop = FlowStop(INJECTORS, view),
    maps = { listOfNotNull(it.map(KRKTE)?.first, InjectorConsumption.find(it.tables)?.first) },
    prepare = prepare@{ inputs ->
        val definition = inputs.map(KRKTE)?.first ?: return@prepare null
        val settings = inputs.session.settings.loadPrimaryFuelingSettings()
        if (settings.numCylinders <= 0 || listOf(
                settings.airDensity, settings.displacement, settings.fuelInjectorSize,
                settings.gasolineGramsPerCubicCentimeter, settings.stoichiometricAfr,
            ).any { it <= 0.0 }) return@prepare null
        StepProposal(listOf(settings)) {
            val value = KrkteCalculator.calculateKrkte(
                settings.airDensity, settings.displacement / settings.numCylinders,
                settings.fuelInjectorSize, settings.gasolineGramsPerCubicCentimeter, settings.stoichiometricAfr,
            )
            if (!value.isFinite() || value <= 0.0) null else {
                val kvb = InjectorConsumption.find(inputs.tables)?.let {
                    InjectorConsumption.propose(it, settings.fuelInjectorSize, inputs.session.binWriter)
                }
                listOf(definition to scalarProposal(value)) + listOfNotNull(kvb?.write())
            }
        }
    },
)

private fun injectorOwnership(view: String, symbols: List<String>, companions: List<String> = emptyList()) = StepProbe(
    stop = FlowStop(INJECTORS, view),
    maps = { inputs -> listOfNotNull(InjectorTables.find(inputs.tables, *symbols.toTypedArray())?.first) +
        companions.mapNotNull { InjectorTables.find(inputs.tables, it)?.first }
    },
    offered = { InjectorTables.find(it.tables, *symbols.toTypedArray()) != null },
)

internal fun ownership(
    step: CalibrationStepId,
    view: String?,
    slots: List<CalibrationMapSlot>,
    vararg symbols: String,
) = StepProbe(FlowStop(step, view), { inputs ->
    slots.mapNotNull { inputs.map(it)?.first } + inputs.definitionsNamed(*symbols)
})

private fun StepInputs.definitionsNamed(vararg symbols: String) = tables.map { it.first }.filter { def ->
    val title = def.tableName.trim().uppercase(Locale.ROOT)
    val description = def.tableDescription.trim().substringBefore(' ').uppercase(Locale.ROOT)
    symbols.any { symbol -> title == symbol || title.startsWith("[$symbol]") ||
        title.startsWith("${symbol}_") || title.startsWith("$symbol ") || description == symbol }
}

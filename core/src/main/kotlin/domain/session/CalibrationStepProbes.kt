package domain.session

import data.model.EcuPlatform
import domain.model.boostrequest.Ds1LimitFile
import domain.model.boostrequest.LoadRequestFile
import domain.model.boostrequest.Resolved
import domain.model.boostrequest.valueOrNull
import domain.model.displacement.DisplacementCalculation
import domain.model.injector.InjectorTables
import domain.model.intaketemp.Med17IntakeTemp
import domain.model.krkte.InjectorConsumption
import domain.model.krkte.KrkteCalculator
import domain.model.me7settings.Me7Settings
import domain.model.med17.torque.Med17TorqueMaps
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
    fun addMapped(probe: StepProbe) {
        add(probe.copy(requiresMap = true))
    }

    if (workflow.capabilities.hasDualInjection) {
        addMapped(injectorProbe("Port Injector", KRKTE_PFI, CalibrationMapFamily.KRKATE_PFI)
            .copy(missingMapNames = listOf(StepMapName("KRKATE_PFI", KRKTE_PFI))))
        addMapped(injectorProbe("Direct Injector", KRKTE_GDI, CalibrationMapFamily.KRKATE_GDI)
            .copy(missingMapNames = listOf(StepMapName("KRKATE", KRKTE_GDI))))
        addMapped(injectorDeadTimeProbe().copy(missingMapNames = listOf(StepMapName(TVUB_PFI.name, TVUB_PFI))))
        addMapped(pfiShareProbe())
    } else {
        if (workflow.capabilities.usesFgat0InsteadOfKrkte) {
            addMapped(ownership(INJECTORS, workflow.nomenclature.fuelingPrimaryTabLabel, emptyList(), "FGAT0", "KHFM"))
        } else {
            addMapped(krkteProbe(workflow.nomenclature.fuelingPrimaryTabLabel))
        }
        addMapped(injectorOwnership("TVUB", listOf("TVUB", "TVUBAT")))
        addMapped(injectorOwnership("TEMIN", listOf("TEMIN"), companions = listOf("TEMINVA")))
        val fkkvs = injectorOwnership("FKKVS", listOf("FKKVS"))
        addMapped(if (workflow.capabilities.hasFkkvsTab) fkkvs else fkkvs.copy(missingMapNames = emptyList()))
    }
    if (workflow.capabilities.hasMlhfmTable) {
        val names = listOf(StepMapName(MLHFM.name, MLHFM)) +
            if (workflow.capabilities.has5120Hack) mafTables(emptyList()).missing.map(::StepMapName) else emptyList()
        addMapped(mafProbe(mafTyped).copy(missingMapNames = names))
    }
    lambdaTargetProbe(workflow)?.let(::addMapped)
    addMapped(fuelTrimProbe())
    addMapped(mapSensorProbe())
    addMapped(pressureSensorsProbe())
    addMapped(veModelProbe().copy(missingMapNames = listOf(KFURL, KFPRG, KFPBRK).map { StepMapName(it.name, it) }))
    addMapped(alphaNProbe().copy(missingMapNames = listOf(StepMapName(workflow.nomenclature.wdkugdnLabel, WDKUGDN))))
    addMapped(displacementProbe().copy(missingMapNames = DisplacementCalculation.names.map(::StepMapName)))
    val torque = torqueTimingProbe(workflow)
    addMapped(torque.copy(missingMapNames = torque.missingMapNames.ifEmpty {
        listOf(StepMapName(workflow.nomenclature.kfmiopLabel, KFMIOP), StepMapName("MDNORM"))
    }))
    addMapped(ownership(TORQUE_TIMING, "KFMIRL", listOf(KFMIRL)))
    if (workflow.platform != EcuPlatform.MED17) {
        addMapped(ownership(TORQUE_TIMING, "KFZWOP", listOf(KFZWOP), "KFZWOP2", "KFZW_UM"))
    }
    addMapped(ownership(TORQUE_TIMING, "KFZW", listOf(KFZW), "KFZW2"))
    addMapped(knockProbe())
    addMapped(ownership(TORQUE_TIMING, "Torque Monitor", emptyList(), "KFMI_UM", "KFMIZUFIL", "KFMIZUOF", "KFZW_UM"))
    addMapped(StepProbe(FlowStop(TORQUE_TIMING, "Pedal"), { inputs ->
        // MED17 names its driver pedal maps otherwise; ME7 has the monitor's map behind the Pedal tab's tick.
        Med17TorqueMaps.driverPedals(inputs.tables).map { it.first } +
            inputs.definitionsNamed("KFPED", "KFPEDR", "KFPEDL", "KFMPED_UM")
    }))
    addMapped(StepProbe(
        FlowStop(BOOST_REQUEST),
        maps = { boostRequestMaps(it).maps },
        inspectMaps = ::boostRequestMaps,
        missingMapNames = if (workflow.capabilities.hasDs1FlexMapSwitch) {
            listOf(Ds1LimitFile.BOOST, Ds1LimitFile.LOAD, Ds1LimitFile.COMPRESSOR, Ds1LimitFile.CEILING).map(::StepMapName)
        } else {
            listOf(StepMapName("LDRXN"), StepMapName("LDRXNZK"), StepMapName(KFLDHBN.name, KFLDHBN))
        },
    ))
    addMapped(throttleHandoffProbe().copy(
        missingMapNames = listOf(StepMapName(workflow.nomenclature.kfvpdksdLabel, KFVPDKSD)),
    ))
    addMapped(boostLinearizationProbe().copy(missingMapNames = listOf(KFLDRL, KFLDIMX).map { StepMapName(it.name, it) }))
    addMapped(pidGainProbe())
    val faults = ownership(BOOST_CONTROL, "Faults", emptyList(), "NDLDRAPU", "TDLDRA", "EDLDRP", "SDLDRL")
    addMapped(if (workflow.platform == EcuPlatform.ME7) faults else faults.copy(missingMapNames = emptyList()))
    val me7IntakeMaps = listOf("KFTARX", "KFTARXZK", Med17IntakeTemp.LDIATA, "FWFTBRTA", "KFZWWLNM")
    val intakeNames = if (workflow.platform == EcuPlatform.MED17) {
        listOf(Med17IntakeTemp.LDIATA, Med17IntakeTemp.OUTSIDE_AIR, Ds1LimitFile.LOAD)
    } else me7IntakeMaps
    val intakeSymbols = (me7IntakeMaps + Med17IntakeTemp.OUTSIDE_AIR.uppercase(Locale.ROOT)).toTypedArray()
    addMapped(StepProbe(
        FlowStop(INTAKE_TEMP),
        maps = { inputs ->
            inputs.definitionsNamed(*intakeSymbols) +
                // MED17's page types the load limit too, on each map switch's own table.
                Ds1LimitFile.resolve(inputs.tables).load.values.map { it.definition }
        },
        missingMapNames = intakeNames.map(::StepMapName),
    ))
    workflow.settingsPages.forEach { page ->
        val probe = StepProbe(
            FlowStop(page.step),
            maps = { inputs -> Me7Settings.resolve(inputs.calibration.definitionsInBin, page).values.toList() },
            missingMapNames = page.names.map(::StepMapName),
        )
        // Wheel, gear and traction settings remain usable as car hardware settings without these constants.
        when (page.step) {
            WHEELS_GEARS, TRACTION -> add(probe)
            else -> addMapped(probe)
        }
    }
}

private fun boostRequestMaps(inputs: StepInputs): StepMapAvailability {
    val session = inputs.session
    if (session.ecuModule.workflow.capabilities.hasDs1FlexMapSwitch &&
        session.ecuModule.writeTargetPolicy.supportsMapSwitching
    ) {
        val file = Ds1LimitFile.resolve(inputs.tables)
        val boost = file.boost.values.map { it.definition }
        val load = file.load.values.map { it.definition }
        val compressor = file.compressor.values.map { it.definition }
        val ceiling = file.ceiling.valueOrNull()?.definition
        return StepMapAvailability(
            boost + load + compressor + listOfNotNull(ceiling),
            holdsUnusable = file.ceiling is Resolved.Unusable ||
                listOf(Ds1LimitFile.BOOST, Ds1LimitFile.LOAD, Ds1LimitFile.COMPRESSOR).any { symbol ->
                    file.holds(symbol) && file.fuels.any { fuel ->
                        (0 until Ds1LimitFile.SWITCH_COUNT).any { index ->
                            file.problem(symbol, fuel, index)?.endsWith("is not in this definition") == false
                        }
                    }
                },
        )
    }
    val file = LoadRequestFile.resolve(
        session.context.family, inputs.tables, inputs.selectedMaps, session.settings.hack5120.value,
    )
    return StepMapAvailability(
        listOfNotNull(
            file.ldrxn.valueOrNull()?.definition,
            file.knock.valueOrNull()?.definition,
            file.ceiling.valueOrNull()?.definition,
        ),
        holdsUnusable = listOf(file.ldrxn, file.knock, file.ceiling).any { it is Resolved.Unusable },
    )
}

private fun krkteProbe(view: String) = StepProbe(
    stop = FlowStop(INJECTORS, view),
    missingMapNames = listOf(StepMapName(view, KRKTE)),
    maps = { inputs ->
        listOfNotNull(
            (inputs.map(KRKTE) ?: InjectorTables.find(inputs.tables, "KRKTE", "KRKATE"))?.first,
            InjectorConsumption.find(inputs.tables)?.first,
        )
    },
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
    missingMapNames = listOf(StepMapName(view)),
)

internal fun ownership(
    step: CalibrationStepId,
    view: String?,
    slots: List<CalibrationMapSlot>,
    vararg symbols: String,
) = StepProbe(
    FlowStop(step, view),
    maps = { inputs -> slots.mapNotNull { inputs.map(it)?.first } + inputs.definitionsNamed(*symbols) },
    missingMapNames = slots.map { StepMapName(it.name, it) } + symbols.map(::StepMapName),
)

private fun StepInputs.definitionsNamed(vararg symbols: String) = tables.map { it.first }.filter { def ->
    val title = def.tableName.trim().uppercase(Locale.ROOT)
    val description = def.tableDescription.trim().substringBefore(' ').uppercase(Locale.ROOT)
    symbols.any { symbol -> title == symbol || title.startsWith("[$symbol]") ||
        title.startsWith("${symbol}_") || title.startsWith("$symbol ") || description == symbol }
}

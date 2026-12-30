package replay

import data.model.EcuPlatform
import ecu.api.EcuWorkflowDescriptor.CalibrationStepId
import ecu.api.EcuWorkflowDescriptor.CalibrationStepId.*

/** The tuning walk's independent inventory of the maps the pages are meant to work on. */
internal object TuningStepMaps {
    private data class MapName(val row: String, val symbols: List<String>)

    private fun names(vararg symbols: String) = symbols.map { MapName(it, listOf(it)) }

    private fun map(row: String, vararg aliases: String) = MapName(row, listOf(row) + aliases)

    private fun inventory(step: CalibrationStepId, family: EcuPlatform): List<MapName> = when (step) {
        INJECTORS -> when (family) {
            EcuPlatform.MED17 -> listOf(
                map("KRKATE (Port)", "KRKATE_PFI", "KRKATEPFI"),
                map("KRKATE (Direct)", "KRKATE", "KRKATE_GDI"),
                map("TVUB (Port)", "TVUB_PFI", "TVUB", "TVUBAT"),
            )
            EcuPlatform.MOTRONIC -> names("FGAT0", "KHFM", "TVUB", "TEMIN")
            else -> listOf(map("KRKTE", "KRKATE", "KVB"), map("TVUB", "TVUBAT"), map("TEMIN", "TEMINVA")) + names("FKKVS")
        }
        PFI_SHARE -> listOf(map("PFI Share", "KFFMPI", "InjSys_facPrtnPfi"))
        FUEL_TRIM -> listOf(map("Fuel Trim", "RK_W", "RKW", "InjSys_RelMCorHom1_MAP", "Rel fuel mass fac inj type corr"))
        MAF -> if (family == EcuPlatform.MOTRONIC) names("MLHFM") else names("MLHFM", "KFKHFM", "KFMLDMX", "MLMAX")
        LAMBDA_TARGET -> names("LAMFA", "KFLAMKRL", "Lamfaw")
        MAP_SENSOR -> names("DSLGRAD", "DSLOFS")
        PRESSURE_SENSORS -> listOf(map(
            "Pressure Sensors",
            "PIntkVUs_facCnvnSlopAdc_C", "PThrVlvUs_facCnvnSlopAdc_C",
            "PIntkVUs_pADCVltgTrfPresOfs_C", "PThrVlvUs_pADCVltgTrfPresOfs_C",
            "PIntkVUs_facCnvnSlopSentB1_C", "PThrVlvUs_facCnvnSlopSentB1_C",
            "PIntkVUs_pCnvnOffsSentB1_C", "PThrVlvUs_pCnvnOffsSentB1_C",
        ))
        VE_MODEL -> names("KFURL", "KFPRG", "KFPBRK")
        ALPHA_N -> if (family == EcuPlatform.MOTRONIC) names("KFTLWS") else names("WDKUGDN")
        DISPLACEMENT -> names("KUMSRL", "KISRM")
        TORQUE_TIMING -> listOf(
            map("KFMIOP", "MDNORM", "KFMDS"),
            map("KFMIRL", "KFLMIRL"),
            map("KFZWOP", "KFZWOPT"),
            map("KFZW", "KFZW 16", "KFZW2", "Ignition Timing", "IgCtl_agGDIout_GM_0_"),
        ) + names("KFMI_UM", "KFMIZUFIL", "KFMIZUOF", "KFZW_UM", "KFPED", "KFPEDR", "KFPEDL", "KFMPED_UM")
        BOOST_REQUEST -> if (family == EcuPlatform.MED17) names("KFVNTUXS", "KFRLXTSRN", "KFVVTVATU", "PVDSRXABS")
            else listOf(map("LDRXN", "LDXRN"), map("LDRXNZK", "LDXRNZK"), map("KFLDHBN"))
        THROTTLE_HANDOFF -> listOf(map("KFVPDKSD", "KFVPDKSE", "KFVPDKLD"))
        BOOST_CONTROL -> listOf(
            map("KFLDRL"), map("KFLDIMX"), map("KFLDIOPU"), map("KFLDRQ0", "LDRQ0DY", "LDRQ0S"),
            map("KFLDRQ1", "LDRQ1DY", "LDRQ1ST"), map("KFLDRQ2", "LDRQ2DY", "LDRQ2ST"),
        ) + if (family == EcuPlatform.ME7) names("NDLDRAPU", "TDLDRA", "EDLDRP", "SDLDRL") else emptyList()
        INTAKE_TEMP -> if (family == EcuPlatform.MED17) names("LDIATA", "BstCtl_rIntglLimAmbT_M", "KFRLXTSRN")
            else names("KFTARX", "KFTARXZK", "LDIATA", "FWFTBRTA", "KFZWWLNM")
        REV_LIMIT -> names("NMAX", "NMAXOG", "DNMAXH", "VNMX", "ITNMXH", "TNMXH", "TMOTNMX", "CWNMAXMD")
        IDLE -> names("KFTSRL", "FTOMN", "NLLM", "NFSM")
        SPEED_LIMIT -> names("VMAX", "VMAXNB", "VMAXTM")
        WHEELS_GEARS, TRACTION -> emptyList()
        else -> error("The tuning walk has no map inventory for $step")
    }

    fun hasMap(step: CalibrationStepId, family: EcuPlatform, proof: TuneProof): Boolean {
        val inventory = inventory(step, family)
        return inventory.isEmpty() || inventory.any { candidate -> candidate.symbols.any(proof::containsMapName) }
    }

    fun setupRows(step: CalibrationStepId, family: EcuPlatform): List<String> = when (step) {
        // These rows include the primary writable maps. Other symbols may be aliases or accompanying maps.
        INJECTORS -> when (family) {
            EcuPlatform.MED17 -> listOf("KRKATE (Port)", "KRKATE (Direct)", "TVUB (Port)")
            EcuPlatform.MOTRONIC -> listOf("FGAT0", "KHFM", "TVUB", "TEMIN")
            else -> listOf("KRKTE", "TVUB", "TEMIN", "FKKVS")
        }
        TORQUE_TIMING -> listOf("KFMIOP", "KFMIRL", "KFZW")
        BOOST_CONTROL -> listOf("KFLDRL", "KFLDIMX")
        else -> inventory(step, family).map { it.row }
    }
}

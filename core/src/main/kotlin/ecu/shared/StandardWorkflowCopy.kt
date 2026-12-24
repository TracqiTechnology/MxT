package ecu.shared

import ecu.api.EcuWorkflowDescriptor

/**
 * Shared copy blocks for static-VE Bosch families (ME7, MED9, Motronic) so sibling `:ecu-*`
 * modules do not import each other.
 */
object StandardWorkflowCopy {

    val STATIC_VE_PLSOL_COPY = EcuWorkflowDescriptor.PlsolCopy(
        iatTooltip = "Charge air temperature entering the manifold (°C). Affects air density and VE calculations. Typical ambient = 20°C.",
        kfurlLabel = "KFURL",
        kfurlTooltip = "Volumetric Efficiency slope constant from the KFURL map (%/hPa). Scales how much load (%) the ECU calculates per hPa of manifold pressure."
    )

    val ME7_STYLE_FUELING_COPY = EcuWorkflowDescriptor.FuelingCopy(
        ratedPressureTooltip = "Datasheet test pressure at which the stock injector flow rate was rated (typically 3.0 bar gauge for ME7).",
        deadTimeTooltip = "Injector opening delay at 14V battery voltage (ms). ME7 compensates for this via the TVUB map. Stock injectors are typically 0.7–1.0 ms."
    )
}

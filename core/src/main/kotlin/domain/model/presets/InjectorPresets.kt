package domain.model.presets

enum class InjectorType { GDI, PFI }

data class InjectorPreset(
    val name: String,
    val flowRateCcPerMin: Double,
    val fuelPressureBar: Double,
    val engine: String = "EA855 2.5T",
    val type: InjectorType = if ("GDI" in name) InjectorType.GDI else InjectorType.PFI
)

object InjectorPresets {
    // EA855 EVO 2.5T (496 cc/cyl) — factory KRKATE values from stock BINs (KLTIKRPR = 1.0 at 100 bar GDI; FRLFSDP = 1.0 at 3 bar PFI):
    //   DAZA (2017–2018 RS3/TTRS FL non-OPF 400PS): KRKATE=0.0322 (DI → ~1077 cc/min @ 100 bar), KRKATEPFI=0.2384 (PFI → ~145 cc/min @ 3 bar diff)
    //   DNWA (2019+ RS3/TTRS FL OPF 400PS):         KRKATE=0.0260 (DI → ~1333 cc/min @ 100 bar), KRKATEPFI=0.2492 (PFI → ~145 cc/min @ 3 bar diff)
    // Smaller KRKATE = bigger injector. DNWA has ~24% larger DI injectors.
    val DAZA_GDI = InjectorPreset("DAZA GDI (Stock RS3 FL non-OPF 400PS)", 1077.0, 100.0, "EA855 2.5T", InjectorType.GDI)
    val DNWA_GDI = InjectorPreset("DNWA GDI (Stock RS3 FL OPF 400PS)", 1333.0, 100.0, "EA855 2.5T", InjectorType.GDI)
    // DAZA and DNWA share the same PFI part number — identical injectors.
    // Flow rated at 3 bar gauge (4 bar absolute) per Bosch/ID 3-bar rating standard.
    val DAZA_PFI = InjectorPreset("DAZA PFI (Stock RS3 FL non-OPF)", 145.0, 3.0, "EA855 2.5T", InjectorType.PFI)
    val DNWA_PFI = InjectorPreset("DNWA PFI (Stock RS3 FL OPF)", 145.0, 3.0, "EA855 2.5T", InjectorType.PFI)

    // EA825 4.0T — TODO: need real specs
    // 5.2 V10 FSI — TODO: need real specs

    val all = listOf(DAZA_GDI, DNWA_GDI, DAZA_PFI, DNWA_PFI)

    /** All engines that have at least one preset. */
    val engines: List<String> get() = all.map { it.engine }.distinct()

    fun byEngine(engine: String) = all.filter { it.engine == engine }
    fun byType(type: InjectorType) = all.filter { it.type == type }
    fun byEngineAndType(engine: String, type: InjectorType) = all.filter { it.engine == engine && it.type == type }
}

package im.hiroki.rfcardstudio.rfcard

/**
 * China-market OPLUS hardware and China SIMs, for the app and the desktop program alike.
 *
 * A China-market OnePlus flashed with international firmware reports the international model, while the boot loader's
 * project number (ro.boot.prjname) stays; the RF cards follow the hardware. The table is telecom-watch's
 * (CaCombos.hardwareModel), from github.com/koaaN/oplus-region-unlock's verified models; 23821 is also in OnePlus
 * community lists (a native OxygenOS OnePlus 13 is 23894, other hardware). The OnePlus 15's were checked in its
 * official firmware (2026-12-17): the China build is made for 24831, the international one for 24863, and their dtbo
 * lists the two as different hardware. The 15T's is from koaaN/DeepTest2.0, the Turbo 6's from
 * kmiit/twrp_device_oplus_sm87xx.
 */
object ChinaPhone {
    /** Project number -> China model. */
    val PROJECTS: Map<String, String> = mapOf(
        "23821" to "PJZ110", // OnePlus 13
        "24821" to "PKX110", // OnePlus 13T
        "24831" to "PLK110", // OnePlus 15
        "25821" to "PLZ110", // OnePlus 15T
        "24816" to "PLU110", // OnePlus Turbo 6
        "24811" to "PKR110", // OnePlus Ace 5 Pro
        "23851" to "PKG110", // OnePlus Ace 5
        "24851" to "PLQ110", // OnePlus Ace 6
        "24855" to "PLR110", // OnePlus Ace 6T
    )

    /** The China model the project number names; else the model the firmware reports. */
    fun model(project: String?, firmwareModel: String): String = PROJECTS[project?.trim()] ?: firmwareModel

    /** Whether [model] ([model]) is China hardware. */
    fun hardware(model: String): Boolean = model in PROJECTS.values

    /** The mobile country code of mainland China. */
    private const val MCC = "460"

    /**
     * Whether [operators] (gsm.sim.operator.numeric: one MCC and MNC a SIM slot, "46000,46692"; an empty slot is
     * empty) names a SIM. While the modem restarts it names none.
     */
    fun simsRead(operators: String?): Boolean = operators.orEmpty().any(Char::isDigit)

    /** Whether one of the SIMs of [operators] is a mainland China operator's. */
    fun sim(operators: String?): Boolean = operators.orEmpty().split(',').any { it.trim().startsWith(MCC) }

    /**
     * China hardware with a China SIM in it: where the app offers its test of the built-in combos ([FiveGAddBack]),
     * which starts from a build that takes from another phone's cards only what the phone's own cards lack
     * ([RfCardGenerator.generate]'s fiveGNewBandsOnly), and where what that test left out stays out. A China OnePlus 15
     * on China Mobile SA crashed on n41 with the built-in pack on and not with it off (2026-12-18), which no check
     * found the cause of. Elsewhere such phones run the whole pack: a China OnePlus 13 and a China OnePlus 15 on
     * Taiwan's networks do.
     */
    fun newBandsOnly(model: String, operators: String?): Boolean = hardware(model) && sim(operators)
}

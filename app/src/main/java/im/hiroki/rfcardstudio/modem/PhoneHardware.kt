package im.hiroki.rfcardstudio.modem

import android.os.Build
import im.hiroki.rfcardstudio.BuildConfig
import im.hiroki.rfcardstudio.rfcard.RfCardSubband
import java.io.File

/**
 * Which phone this is by its hardware, not its firmware: a China-market OnePlus flashed with international firmware
 * reports the international model in Build.MODEL, while the boot loader's project number (ro.boot.prjname) stays.
 * The RF cards and the NV backups follow the hardware. Taken from telecom-watch (CaCombos.hardwareModel), whose table
 * comes from github.com/koaaN/oplus-region-unlock's verified models; 23821 is also in OnePlus community lists (a
 * native OxygenOS OnePlus 13 is 23894, other hardware). The OnePlus 15's were checked in its official firmware
 * (2026-12-17): the China build is made for 24831, the international one for 24863, and their dtbo lists the two as
 * different hardware. The 15T's is from koaaN/DeepTest2.0, the Turbo 6's from kmiit/twrp_device_oplus_sm87xx.
 */
object PhoneHardware {
    /** Project number -> China model. */
    private val CHINA_PROJECTS = mapOf(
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

    /** The hardware the B28 / n28 sub-band calibration was tried on (2026-12-17): the China OnePlus 13. */
    private val SUBBAND_VERIFIED = setOf("PJZ110")

    /** The China model the project number names; else the model the firmware reports. */
    fun model(project: String?, firmwareModel: String): String = CHINA_PROJECTS[project?.trim()] ?: firmwareModel

    fun project(): String? = property("ro.boot.prjname")
        ?: runCatching { File("/proc/oplusVersion/prjName").readText().trim() }.getOrNull()?.takeIf { it.isNotEmpty() }

    fun model(): String = model(project(), Build.MODEL)

    /**
     * China hardware. OnePlus lists only band 28's lower half for it, and on the OnePlus 13 the upper half proved to
     * receive only: the board has no part for it. So what fits in the lower half stays there, and the upper half comes as
     * a secondary carrier ([im.hiroki.rfcardstudio.nvbk.UpperB28]).
     * Only the OnePlus 13 was measured; the others are taken to be alike.
     */
    fun china(model: String) = model in CHINA_PROJECTS.values

    /**
     * China hardware where 28B runs through 28A's own part ([RfCardSubband.UpperPort.LOWER]): the OnePlus 13, where that part
     * received 9560 as well as B20's port (2026-12-18).
     */
    private val LOWER_PORT = setOf("PJZ110")

    /**
     * China hardware where 28B receives through B20's port ([RfCardSubband.UpperPort.B20]): the China OnePlus 15's cards
     * (0301-0305) wire B20 and 28B alike, as the OnePlus 13's do, where it was measured (2026-12-17). Not measured on one.
     */
    private val B20_PORT = setOf("PLK110")

    /** What 28B runs through on China hardware ([RfCardSubband.without28bPart]). */
    fun upperB28Port(model: String) = when (model) {
        in LOWER_PORT -> RfCardSubband.UpperPort.LOWER
        in B20_PORT -> RfCardSubband.UpperPort.B20
        else -> RfCardSubband.UpperPort.DONOR
    }

    fun subbandVerified(model: String) = model in SUBBAND_VERIFIED

    /**
     * Whether the sub-bands were tried on this phone's hardware. Elsewhere the compatibility check comes before the
     * calibration module.
     */
    fun subbandVerifiedHere(): Boolean = !actsUntried() && subbandVerified(model())

    /** A debug build takes the phone for an untried one, without the module, while `debug.rfcard.subband_check` is 1 (setprop). */
    fun actsUntried() = BuildConfig.DEBUG && property("debug.rfcard.subband_check") == "1"

    fun property(name: String): String? = runCatching {
        Class.forName("android.os.SystemProperties").getMethod("get", String::class.java).invoke(null, name) as String
    }.getOrNull()?.trim()?.takeIf { it.isNotEmpty() }
}

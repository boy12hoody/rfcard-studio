package im.hiroki.rfcardstudio.modem

import android.os.Build
import im.hiroki.rfcardstudio.BuildConfig
import java.io.File

/**
 * Which phone this is by its hardware, not its firmware: a China-market OnePlus flashed with international firmware
 * reports the international model in Build.MODEL, while the boot loader's project number (ro.boot.prjname) stays.
 * The RF cards and the NV backups follow the hardware. Taken from telecom-watch (CaCombos.hardwareModel), whose table
 * comes from github.com/koaaN/oplus-region-unlock's verified models; 23821 is also in OnePlus community lists (a
 * native OxygenOS OnePlus 13 is 23894, other hardware).
 */
object PhoneHardware {
    /** Project number -> China model. */
    private val CHINA_PROJECTS = mapOf(
        "23821" to "PJZ110", // OnePlus 13
        "24821" to "PKX110", // OnePlus 13T
        "24831" to "PLK110", // OnePlus 15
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

package im.hiroki.rfcardstudio.modem

import android.os.Build
import im.hiroki.rfcardstudio.BuildConfig
import im.hiroki.rfcardstudio.rfcard.ChinaPhone
import im.hiroki.rfcardstudio.rfcard.RfCardSubband
import java.io.File

/**
 * Which phone this is by its hardware, not its firmware: a China-market OnePlus flashed with international firmware
 * reports the international model in Build.MODEL, while the boot loader's project number (ro.boot.prjname) stays.
 * The RF cards and the NV backups follow the hardware. The table of projects is [ChinaPhone]'s, which the desktop
 * program reads too.
 */
object PhoneHardware {

    /** The hardware the B28 / n28 sub-band calibration was tried on (2026-12-17): the China OnePlus 13. */
    private val SUBBAND_VERIFIED = setOf("PJZ110")

    /** The China model the project number names; else the model the firmware reports. */
    fun model(project: String?, firmwareModel: String): String = ChinaPhone.model(project, firmwareModel)

    fun project(): String? = property("ro.boot.prjname")
        ?: runCatching { File("/proc/oplusVersion/prjName").readText().trim() }.getOrNull()?.takeIf { it.isNotEmpty() }

    fun model(): String = model(project(), Build.MODEL)

    /**
     * China hardware. OnePlus lists only band 28's lower half for it, and on the OnePlus 13 the upper half proved to
     * receive only: the board has no part for it. So what fits in the lower half stays there, and the upper half comes as
     * a secondary carrier ([im.hiroki.rfcardstudio.nvbk.UpperB28]).
     * Only the OnePlus 13 was measured; the others are taken to be alike.
     */
    fun china(model: String) = ChinaPhone.hardware(model)

    /** One MCC and MNC a SIM slot ("46692,46697"); null while there is none to read. */
    fun simOperators(): String? = property("gsm.sim.operator.numeric")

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

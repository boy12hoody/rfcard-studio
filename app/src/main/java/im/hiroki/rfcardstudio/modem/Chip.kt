package im.hiroki.rfcardstudio.modem

import android.os.Build

/**
 * Whether the phone's chip is plainly not a Qualcomm one. RF cards and the modem's DIAG commands exist only on Qualcomm
 * modems, so on a MediaTek phone (a OnePlus Ace 6 Ultra, PMB110, Dimensity 9500, 2026-12-16) the helper finds no
 * libdiag and no QRTR socket family and could only say it cannot reach the modem. Saying what the chip is up front
 * spares that. Only a chip named as another maker's stops the app: an unknown or empty name goes on to the modem.
 */
object Chip {

    /** The other maker's name for the chip described by these values, or null when it may be Qualcomm. */
    fun otherMaker(socManufacturer: String, platform: String): String? {
        val maker = socManufacturer.lowercase()
        val board = platform.lowercase()
        if ("qti" in maker || "qualcomm" in maker) return null
        return when {
            "mediatek" in maker || board.startsWith("mt") -> "MediaTek"
            "samsung" in maker || board.startsWith("exynos") || board.startsWith("s5e") -> "Samsung Exynos"
            "google" in maker || board in setOf("gs101", "gs201", "zuma", "zumapro", "laguna") -> "Google Tensor"
            "spreadtrum" in maker || "unisoc" in maker || board.startsWith("ums") -> "Unisoc"
            "hisilicon" in maker || board.startsWith("kirin") -> "HiSilicon"
            else -> null
        }
    }

    /** This phone's chip when it is plainly another maker's, as "MediaTek MT6993"; null otherwise. */
    fun notQualcomm(): String? {
        val platform = systemProperty("ro.board.platform")
        val maker = otherMaker(Build.SOC_MANUFACTURER, platform) ?: return null
        val model = Build.SOC_MODEL.takeIf { it.isNotBlank() && it != Build.UNKNOWN } ?: platform
        return if (model.isBlank()) maker else "$maker $model"
    }

    private fun systemProperty(name: String): String = try {
        @Suppress("PrivateApi")
        Class.forName("android.os.SystemProperties").getMethod("get", String::class.java).invoke(null, name) as String
    } catch (_: ReflectiveOperationException) {
        ""
    }
}

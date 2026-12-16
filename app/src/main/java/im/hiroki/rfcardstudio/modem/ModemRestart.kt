package im.hiroki.rfcardstudio.modem

import android.content.Context

/** Restarts only the modem; the phone stays up. */
internal object ModemRestart {
    private const val GONE_MS = 8_000L
    private const val WAIT_MS = 90_000L
    private const val SIM_MS = 12_000L

    /** Why the kernel would not restart the modem alone ([ModemRestartLevel]); null when it would. Blocking. */
    fun refusal(): String? = ModemRestartLevel.refusal(RootShell.run(ModemRestartLevel.PROBE).takeIf { it.code == 0 }?.out)

    /**
     * Restarts the modem and waits until it answers again. Afterwards the modem may settle on GSM and stay there (seen
     * on an X52), so once the SIM is read the radio goes off and on once, as airplane mode does. Blocking, a minute or so.
     */
    fun run(context: Context) {
        ModemHelper.open(context).use { it.restart() }
        // The crash comes a second after the reply; the modem is then gone for a while.
        Thread.sleep(GONE_MS)
        val until = System.nanoTime() + WAIT_MS * 1_000_000
        while (System.nanoTime() < until) {
            // A new helper each time: its place with the modem went with the restart.
            val back = runCatching { ModemHelper.open(context).use { it.stat("/rfc/rffe_scan/rffe_scan.dat") } != null }.getOrDefault(false)
            if (!back) {
                Thread.sleep(2_000)
                continue
            }
            Thread.sleep(SIM_MS)
            ModemHelper.open(context).use { helper ->
                runCatching { helper.mode(online = false) }
                Thread.sleep(1_500)
                // Left in low power the phone would have no signal at all: tried again before giving up.
                runCatching { helper.mode(online = true) }.getOrElse {
                    Thread.sleep(2_000)
                    helper.mode(online = true)
                }
            }
            return
        }
        throw StudioError(StudioError.Kind.RESTART_TIMEOUT)
    }
}

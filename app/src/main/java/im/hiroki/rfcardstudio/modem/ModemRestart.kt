package im.hiroki.rfcardstudio.modem

import android.content.Context

/** Restarts only the modem; the phone stays up. */
internal object ModemRestart {
    private const val GONE_MS = 8_000L
    private const val WAIT_MS = 180_000L
    private const val SIM_MS = 12_000L
    private const val STEADY_MS = 16_000L
    private const val TRIES = 3

    /** Why the kernel would not restart the modem alone ([ModemRestartLevel]); null when it would. Blocking. */
    fun refusal(): String? = ModemRestartLevel.refusal(RootShell.run(ModemRestartLevel.PROBE).takeIf { it.code == 0 }?.out)

    /**
     * Restarts the modem and waits until it answers and stays up. The radio then goes off and on once, as airplane mode
     * does: a modem may settle on GSM and stay there (seen on an X52), or come back without signal on one SIM (OnePlus 13).
     * A modem that crashes by itself while it registers (every 12 to 15 s on the OnePlus 13, 2026-12-17) starts this
     * over, so that a crash is not taken for a modem that does not answer, and the radio is cycled after the last one.
     * Returns why it crashed by itself meanwhile, empty when it did not. Blocking, a minute or so.
     */
    fun run(context: Context): List<String> {
        val before = ModemCrashes.read().lastOrNull()?.at ?: 0.0
        fun own() = ModemCrashes.ownAfter(ModemCrashes.read(), before).map { it.reason }
        ModemHelper.open(context).use { it.restart() }
        // The crash comes a second after the reply; the modem is then gone for a while.
        Thread.sleep(GONE_MS)
        val until = System.nanoTime() + WAIT_MS * 1_000_000
        var refused = 0
        while (System.nanoTime() < until) {
            if (!answers(context)) {
                Thread.sleep(2_000)
                continue
            }
            Thread.sleep(SIM_MS)
            val crashes = own().size
            try {
                cycleRadio(context)
            } catch (failure: StudioError) {
                // Without another crash it is the modem's answer, not its absence.
                if (own().size == crashes && answers(context) && ++refused >= TRIES) throw failure
                Thread.sleep(2_000)
                continue
            }
            Thread.sleep(STEADY_MS)
            val all = own()
            if (all.size == crashes && answers(context)) return all
        }
        throw StudioError(StudioError.Kind.RESTART_TIMEOUT, own().lastOrNull().orEmpty())
    }

    /** A new helper each time: its place with the modem goes with a restart. */
    private fun answers(context: Context): Boolean =
        runCatching { ModemHelper.open(context).use { it.stat("/rfc/rffe_scan/rffe_scan.dat") } != null }.getOrDefault(false)

    private fun cycleRadio(context: Context) = ModemHelper.open(context).use { helper ->
        runCatching { helper.mode(online = false) }
        Thread.sleep(1_500)
        // Left in low power the phone would have no signal at all: tried again before giving up.
        runCatching { helper.mode(online = true) }.getOrElse {
            Thread.sleep(2_000)
            helper.mode(online = true)
        }
    }
}

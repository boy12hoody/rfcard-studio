package im.hiroki.rfcardstudio.modem

/**
 * The modem's crashes by the kernel's log. A modem that crashes again after a restart answers nothing for a few
 * seconds and then comes back, often without signal on one SIM: told apart here from one that does not answer.
 */
internal object ModemCrashes {
    /** Prints the kernel's lines on crashed processors; run as root. */
    const val PROBE = "dmesg | grep -F 'fatal error received'"

    /** When ([at], seconds of the kernel's clock) and why the modem crashed. */
    data class Crash(val at: Double, val reason: String) {
        /** Asked for by a tool, as this app's own restart is. */
        val injected get() = "injected" in reason || "err_inject" in reason
    }

    /** `[ 3033.296536] qcom_q6v5_pas 4080000.remoteproc-mss: fatal error received: <reason>`; other processors have theirs. */
    private val LINE = Regex("""^\[\s*(\d+\.\d+)](?:\[[^]]*])?\s+(.*?):\s*fatal error received:\s*(.*)$""")
    private val MODEM = Regex("""(^|[^a-z])(mss|mpss|modem)([^a-z]|$)""")

    fun parse(out: String): List<Crash> = out.lines().mapNotNull { line ->
        val (at, source, reason) = LINE.matchEntire(line.trim())?.destructured ?: return@mapNotNull null
        if (MODEM.containsMatchIn(source.lowercase())) Crash(at.toDouble(), reason.trim()) else null
    }

    /** The crashes after [since] that nobody asked for. */
    fun ownAfter(crashes: List<Crash>, since: Double) = crashes.filter { it.at > since && !it.injected }

    /** Empty where the kernel's log cannot be read. Blocking. */
    fun read(): List<Crash> = runCatching { parse(RootShell.run(PROBE).out) }.getOrDefault(emptyList())

    /** The last crash within [seconds] of now, by the same clock. */
    fun recent(seconds: Double = 60.0): Crash? {
        val now = runCatching { RootShell.run("cat /proc/uptime").out.trim().substringBefore(' ').toDouble() }.getOrNull() ?: return null
        return read().lastOrNull()?.takeIf { now - it.at < seconds }
    }
}

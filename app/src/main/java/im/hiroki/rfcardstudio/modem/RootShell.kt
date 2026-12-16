package im.hiroki.rfcardstudio.modem

import java.io.IOException
import java.util.concurrent.TimeUnit

/** What stopped the app, for the view to say in the reader's language; [detail] is technical and stays as it is. */
class StudioError(val kind: Kind, val detail: String = "", cause: Throwable? = null) :
    IOException(if (detail.isEmpty()) kind.name else "${kind.name}: $detail", cause) {
    enum class Kind {
        /** The chip is plainly not a Qualcomm one ([Chip]); [detail] names it. */
        NOT_QUALCOMM,

        /** No `su` on the phone. */
        NO_SU,

        /** Root was refused, or nobody answered the prompt. */
        ROOT_DENIED,

        /** The phone gives no way to the modem's DIAG commands: not a Qualcomm modem, or it is closed off. */
        NO_MODEM,

        /** The modem (or the helper) stopped answering. */
        NO_ANSWER,

        /** The modem refused a file operation; [detail] says which, with its errno. */
        REFUSED,

        /** `rffe_scan.dat` is not there or not understood, so the card in use is unknown. */
        NO_CARD,

        /** No RF card files in the modem partition. */
        NO_CARD_FILES,

        /** The card in use has no file there. */
        CARD_FILE_MISSING,

        /** The write failed and was undone. */
        WRITE_UNDONE,

        /** The write failed and files could not be removed: [detail] names them. */
        WRITE_LEFT,

        /** The modem did not come back in time after a restart. */
        RESTART_TIMEOUT,

        /** The backup of the partitions failed. */
        BACKUP,

        /** The sub-bands or their calibration could not be had: [detail] says why. */
        SUBBAND,
    }
}

/** Runs commands as root through `su` (Magisk, KernelSU, APatch). */
internal object RootShell {
    class Result(val code: Int, val out: String)

    /** Runs [command] as root. Throws [StudioError] when there is no `su`. Blocking. */
    fun run(command: String, timeoutMs: Long = 20_000): Result {
        val process = try {
            ProcessBuilder("su", "-c", command).redirectErrorStream(true).start()
        } catch (missing: IOException) {
            throw StudioError(StudioError.Kind.NO_SU, cause = missing)
        }
        process.outputStream.close()
        val out = StringBuffer()
        val reader = Thread { runCatching { process.inputStream.bufferedReader().forEachLine { out.append(it).append('\n') } } }
        reader.isDaemon = true
        reader.start()
        if (!process.waitFor(timeoutMs, TimeUnit.MILLISECONDS)) {
            process.destroy()
            return Result(-1, out.toString())
        }
        reader.join(2_000)
        return Result(process.exitValue(), out.toString())
    }

    /** Throws [StudioError] unless the app runs as root. The root manager may prompt, so this waits for an answer. */
    fun require() {
        val said = run("id -u", 60_000)
        if (said.code != 0 || said.out.trim() != "0") throw StudioError(StudioError.Kind.ROOT_DENIED)
    }
}

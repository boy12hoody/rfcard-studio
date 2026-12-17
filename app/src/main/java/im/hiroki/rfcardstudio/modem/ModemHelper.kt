package im.hiroki.rfcardstudio.modem

import android.content.Context
import java.io.Closeable
import java.io.File
import java.io.IOException

/**
 * A session with the root helper (helper/rfcard-helper.c): a child process started through `su`, spoken to on its
 * standard input and output, one line each way. It ends with the app or when closed. The helper itself refuses to
 * write anything but an RF card's pair under `/rfc/` and the two LTE channel blacklists.
 */
internal class ModemHelper private constructor(private val process: Process) : Closeable {
    private val input = process.inputStream.bufferedReader()
    private val output = process.outputStream

    /** The size of [path]; null when it is not there. */
    fun stat(path: String): Int? = ask("stat $path")?.toIntOrNull()

    /** The whole of [path]; null when it is not there. */
    fun read(path: String): ByteArray? = ask("read $path")?.let(::fromHex)

    fun write(path: String, content: ByteArray) {
        var at = 0
        do {
            val end = minOf(content.size, at + PIECE)
            ask("write $path $at ${toHex(content, at, end)}")
            at = end
        } while (at < content.size)
    }

    fun delete(path: String) {
        ask("delete $path")
    }

    /** Syncs the file system to flash and waits for it, at most [waitMs]. False when the modem did not confirm it. */
    fun commit(waitMs: Long = 8_000): Boolean {
        val token = ask("commit").orEmpty()
        if (token.isEmpty()) return true
        val until = System.nanoTime() + waitMs * 1_000_000
        while (System.nanoTime() < until) {
            if (runCatching { ask("synced $token") }.getOrNull() == "yes") return true
            Thread.sleep(300)
        }
        return false
    }

    /** Crashes the modem for the kernel to restart it. Only after [ModemRestartLevel] says it restarts alone. */
    fun restart() {
        ask("restart")
    }

    fun mode(online: Boolean) {
        ask(if (online) "mode online" else "mode low")
    }

    /** The answer after "ok"; null for "none". */
    @Synchronized
    private fun ask(line: String): String? {
        val reply = try {
            output.write((line + "\n").toByteArray())
            output.flush()
            input.readLine()
        } catch (broken: IOException) {
            throw StudioError(StudioError.Kind.NO_ANSWER, cause = broken)
        } ?: throw StudioError(StudioError.Kind.NO_ANSWER)
        return answer(reply, line.substringBefore(' '))
    }

    override fun close() {
        // The helper ends when its input does, releasing the modem properly.
        runCatching { output.close() }
        runCatching { input.close() }
        if (!process.waitFor(3, java.util.concurrent.TimeUnit.SECONDS)) process.destroy()
    }

    companion object {
        private const val ASSET = "rfcard-helper"
        private const val PIECE = 16_384

        /** Starts the helper. Throws [StudioError] without root or a way to the modem. Blocking. */
        fun open(context: Context): ModemHelper {
            val binary = install(context)
            val process = try {
                ProcessBuilder("su", "-c", "'${binary.absolutePath}' 2>/dev/null").start()
            } catch (missing: IOException) {
                throw StudioError(StudioError.Kind.NO_SU, cause = missing)
            }
            val helper = ModemHelper(process)
            try {
                helper.ask("hello")
                return helper
            } catch (failure: StudioError) {
                helper.close()
                // Told apart here: a refused `su` and a helper without a modem both just end.
                RootShell.require()
                throw StudioError(StudioError.Kind.NO_MODEM, failure.detail, failure)
            }
        }

        /** Copies the helper out of the APK, once per installed version. */
        @Synchronized
        private fun install(context: Context): File {
            val installed = context.packageManager.getPackageInfo(context.packageName, 0).lastUpdateTime
            val binary = File(context.filesDir, "$ASSET-$installed")
            if (!binary.canExecute()) {
                context.filesDir.listFiles { file -> file.name.startsWith(ASSET) }?.forEach { it.delete() }
                val fresh = File(context.filesDir, "$ASSET.new")
                context.assets.open(ASSET).use { from -> fresh.outputStream().use { from.copyTo(it) } }
                fresh.setExecutable(true, false)
                if (!fresh.renameTo(binary)) throw IOException("the helper could not be put in place")
            }
            return binary
        }

        /** What follows "ok" in a [reply]; null for "none". Throws on "err" and on anything else. */
        internal fun answer(reply: String, command: String): String? = when {
            reply == "ok" -> ""
            reply.startsWith("ok ") -> reply.substring(3)
            reply == "none" -> null
            reply.startsWith("err 0 ") -> throw StudioError(StudioError.Kind.NO_ANSWER, reply.substring(6))
            reply.startsWith("err ") -> throw StudioError(StudioError.Kind.REFUSED, "$command: ${reply.substring(4)}")
            else -> throw StudioError(StudioError.Kind.NO_ANSWER, "$command: ${reply.take(80)}")
        }

        private const val HEX = "0123456789abcdef"

        internal fun toHex(bytes: ByteArray, from: Int = 0, to: Int = bytes.size): String = buildString((to - from) * 2) {
            for (i in from until to) {
                val b = bytes[i].toInt() and 0xFF
                append(HEX[b shr 4]).append(HEX[b and 15])
            }
        }

        internal fun fromHex(text: String): ByteArray {
            if (text.length % 2 != 0) throw StudioError(StudioError.Kind.NO_ANSWER, "odd hex")
            return ByteArray(text.length / 2) { i ->
                val high = Character.digit(text[2 * i], 16)
                val low = Character.digit(text[2 * i + 1], 16)
                if (high < 0 || low < 0) throw StudioError(StudioError.Kind.NO_ANSWER, "bad hex")
                (high shl 4 or low).toByte()
            }
        }
    }
}

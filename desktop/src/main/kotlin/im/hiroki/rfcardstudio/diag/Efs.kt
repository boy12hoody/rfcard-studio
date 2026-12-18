package im.hiroki.rfcardstudio.diag

import im.hiroki.rfcardstudio.rfcard.RfCardOverride
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** The modem's file system gave an error number for [what]. */
class EfsError(val what: String, val errno: Int) : IOException("$what: errno $errno")

/**
 * The modem's file system (EFS2) over DIAG: subsystem 19. Packet layouts as in qcom-rfcard-efs-override
 * tools/efs_tool.py and efs_rw.py (after QCSuper's efs_shell and reyzzxx/efira diag_efs.h), which wrote the first
 * overrides. Like efs_rw.py it writes and removes nothing but an RF card's pair and one probe file ([writable]).
 */
class Efs(private val diag: DiagClient) {

    class Stat(val mode: Int, val size: Int) {
        val isFile: Boolean get() = mode and 0xF000 == 0x8000
    }

    class Entry(val name: String, val mode: Int, val size: Int)

    /** Says which version of the protocol is spoken; the modem wants it before anything else. */
    fun hello() {
        val body = bytes(40) { repeat(6) { _ -> putInt(0x100000) }; putInt(1); putInt(1); putInt(1); putInt(-1) }
        ask(HELLO, body)
    }

    /** Null when [path] is not there. */
    fun stat(path: String): Stat? {
        val reply = ask(STAT, cString(path))
        return when (val errno = reply.int(4)) {
            0 -> Stat(reply.int(8), reply.int(12))
            ENOENT -> null
            else -> throw EfsError("stat $path", errno)
        }
    }

    /** The whole of the file [path]; null when it is not there. */
    fun read(path: String): ByteArray? {
        val opened = ask(OPEN, bytes(8) { putInt(O_RDONLY); putInt(0) } + cString(path))
        when (val errno = opened.int(8)) {
            0 -> Unit
            ENOENT -> return null
            else -> throw EfsError("open $path", errno)
        }
        val fd = opened.int(4)
        val out = ByteArrayOutputStream()
        try {
            while (true) {
                val reply = ask(READ, bytes(12) { putInt(fd); putInt(READ_PIECE); putInt(out.size()) })
                val errno = reply.int(16)
                if (errno != 0) throw EfsError("read $path at ${out.size()}", errno)
                val count = reply.size - 20
                out.write(reply, 20, count)
                if (count < READ_PIECE) break
            }
        } finally {
            close(fd, path)
        }
        return out.toByteArray()
    }

    /** Creates or replaces [path] with [content]. */
    fun write(path: String, content: ByteArray) {
        requireWritable(path)
        val opened = ask(OPEN, bytes(8) { putInt(O_WRONLY or O_CREAT or O_TRUNC); putInt(FILE_MODE) } + cString(path))
        opened.int(8).let { if (it != 0) throw EfsError("open $path to write", it) }
        val fd = opened.int(4)
        var failure: Exception? = null
        try {
            var at = 0
            while (at < content.size) {
                val end = minOf(content.size, at + WRITE_PIECE)
                val reply = ask(WRITE, bytes(8) { putInt(fd); putInt(at) } + content.copyOfRange(at, end))
                val written = reply.int(12)
                val errno = reply.int(16)
                if (errno != 0 || written <= 0) throw EfsError("write $path at $at (wrote $written)", errno)
                at += written
            }
        } catch (broken: Exception) {
            failure = broken
        }
        try {
            close(fd, path)
        } catch (broken: Exception) {
            if (failure == null) failure = broken
        }
        failure?.let { throw it }
    }

    /** Removes [path]; false when it was not there. */
    fun remove(path: String): Boolean {
        requireWritable(path)
        return when (val errno = ask(UNLINK, cString(path)).int(4)) {
            0 -> true
            ENOENT -> false
            else -> throw EfsError("remove $path", errno)
        }
    }

    /** The names in the folder [path]. */
    fun list(path: String): List<Entry> {
        val opened = ask(OPENDIR, cString(path))
        opened.int(8).let { if (it != 0) throw EfsError("list $path", it) }
        val dir = opened.int(4)
        val out = mutableListOf<Entry>()
        try {
            var sequence = 1
            while (true) {
                val reply = ask(READDIR, bytes(8) { putInt(dir); putInt(sequence) })
                reply.int(12).let { if (it != 0) throw EfsError("list $path", it) }
                var end = 40
                while (end < reply.size && reply[end].toInt() != 0) end++
                val name = String(reply, 40, end - 40, Charsets.ISO_8859_1)
                if (name.isEmpty()) break
                out += Entry(name, reply.int(20), reply.int(24))
                sequence = reply.int(8) + 1
            }
        } finally {
            runCatching { ask(CLOSEDIR, bytes(4) { putInt(dir) }) }
        }
        return out
    }

    /**
     * Has the modem write what changed to flash and waits for it to say so, at most [waitMs]. False when it did not
     * say so in time: the files are as written, but a restart right now might find the old ones.
     */
    fun sync(waitMs: Long = 15_000): Boolean {
        val started = ask(SYNC_NO_WAIT, bytes(2) { putShort(0) } + cString("/"))
        if (started.size < 14) throw IOException("sync: the answer is ${started.size} bytes")
        val token = started.int(6)
        when (val errno = started.int(10)) {
            0 -> Unit
            NOTHING_TO_SYNC -> return true
            else -> throw EfsError("sync", errno)
        }
        val until = System.nanoTime() + waitMs * 1_000_000
        while (System.nanoTime() < until) {
            Thread.sleep(500)
            val status = ask(SYNC_GET_STATUS, bytes(6) { putShort(0); putInt(token) } + cString("/"))
            if (status.size < 11) throw IOException("sync status: the answer is ${status.size} bytes")
            status.int(7).let { if (it != 0) throw EfsError("sync status", it) }
            if (status[6].toInt() != 0) return true
        }
        return false
    }

    /** These files as [RfCardOverride] wants them. */
    fun overrideFiles(): RfCardOverride.Files = object : RfCardOverride.Files {
        override fun write(path: String, content: ByteArray) = this@Efs.write(path, content)
        override fun read(path: String, max: Int): ByteArray? = this@Efs.read(path)
        override fun remove(path: String) {
            this@Efs.remove(path)
        }
    }

    private fun close(fd: Int, path: String) {
        ask(CLOSE, bytes(4) { putInt(fd) }).int(4).let { if (it != 0) throw EfsError("close $path", it) }
    }

    private fun ask(command: Int, body: ByteArray): ByteArray {
        val request = ByteArray(4 + body.size)
        request[0] = DiagClient.SUBSYSTEM_COMMAND.toByte()
        request[1] = SUBSYSTEM.toByte()
        request[2] = command.toByte()
        request[3] = (command ushr 8).toByte()
        body.copyInto(request, 4)
        val reply = diag.request(request)
        if (reply.size < MIN_REPLY.getValue(command)) throw IOException("EFS command $command: the answer is ${reply.size} bytes")
        return reply
    }

    companion object {
        private const val SUBSYSTEM = 19
        private const val HELLO = 0
        private const val OPEN = 2
        private const val CLOSE = 3
        private const val READ = 4
        private const val WRITE = 5
        private const val UNLINK = 8
        private const val OPENDIR = 11
        private const val READDIR = 12
        private const val CLOSEDIR = 13
        private const val STAT = 15
        private const val SYNC_NO_WAIT = 48
        private const val SYNC_GET_STATUS = 49

        /** The least an answer must hold for the fields read from it. */
        private val MIN_REPLY = mapOf(
            HELLO to 4, OPEN to 12, CLOSE to 8, READ to 20, WRITE to 20, UNLINK to 8, OPENDIR to 12, READDIR to 40,
            CLOSEDIR to 4, STAT to 16, SYNC_NO_WAIT to 4, SYNC_GET_STATUS to 4,
        )

        private const val O_RDONLY = 0
        private const val O_WRONLY = 1
        private const val O_CREAT = 0x40
        private const val O_TRUNC = 0x200
        private const val FILE_MODE = 0x81A4 // a regular file, rw-r--r--
        private const val ENOENT = 2
        private const val NOTHING_TO_SYNC = 306
        private const val READ_PIECE = 1024
        private const val WRITE_PIECE = 512

        /** A file made and removed again to see that the modem takes a write, without touching a card's files. */
        const val PROBE_PATH = "/rfc/efs_override_probe.tmp"

        private val WRITABLE = Regex("""^/rfc/(efs_override_probe\.tmp|\d{4}_0_(res|cmn)\.dat)$""")

        fun writable(path: String): Boolean = WRITABLE.matches(path)

        private fun requireWritable(path: String) {
            if (!writable(path)) throw IOException("refusing to change $path: only an RF card's pair under /rfc/ is written")
        }

        private fun cString(text: String): ByteArray = text.toByteArray(Charsets.ISO_8859_1) + 0

        private inline fun bytes(size: Int, fill: ByteBuffer.() -> Unit): ByteArray =
            ByteBuffer.allocate(size).order(ByteOrder.LITTLE_ENDIAN).apply(fill).array()

        private fun ByteArray.int(offset: Int): Int = ByteBuffer.wrap(this).order(ByteOrder.LITTLE_ENDIAN).getInt(offset)
    }
}

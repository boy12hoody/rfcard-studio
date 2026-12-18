package im.hiroki.rfcardstudio.diag

import java.io.Closeable
import java.io.IOException
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/** A way to the modem's DIAG port that carries bytes both ways: USB, a serial port or a socket. */
interface DiagLink : Closeable {
    /** What it is connected to, for the log. */
    val name: String

    fun write(bytes: ByteArray)

    /** Waits for bytes and puts them in [buffer]; the count, 0 when none came for a while, -1 when the link ended. */
    fun read(buffer: ByteArray): Int
}

/** The modem gave no answer in time, or the link to it broke. */
class DiagNoAnswer(message: String, cause: Throwable? = null) : IOException(message, cause)

/** The modem answered with one of DIAG's error codes: it does not take the command, or not now. */
class DiagRefused(val code: Int, message: String) : IOException(message)

/**
 * Requests and their answers over a [DiagLink]. DIAG has no request numbers, and a port that others listen on also
 * carries logs and messages nobody here asked for, so an answer is the next packet that starts as the request did
 * (for a subsystem command: the same subsystem and command too), or one of the error codes. Everything else is
 * passed over. One request at a time.
 */
class DiagClient(private val link: DiagLink, private val timeoutMs: Long = 6_000) : Closeable {
    private val packets = LinkedBlockingQueue<ByteArray>()

    @Volatile private var broken: Throwable? = null
    @Volatile private var closed = false

    private val reader = Thread({
        val decoder = Hdlc.Decoder()
        val buffer = ByteArray(16_384)
        try {
            while (!closed) {
                val count = link.read(buffer)
                if (count < 0) throw IOException("${link.name} closed")
                decoder.feed(buffer, count) { packet -> packets.put(unwrap(packet)) }
            }
        } catch (failure: Throwable) {
            if (!closed) broken = failure
        } finally {
            packets.put(END)
        }
    }, "diag-reader").apply { isDaemon = true; start() }

    /** Sends [packet] and gives its answer, both without framing. */
    @Synchronized
    fun request(packet: ByteArray): ByteArray {
        require(packet.isNotEmpty())
        broken?.let { throw DiagNoAnswer("${link.name}: ${it.message ?: it.javaClass.simpleName}", it) }
        packets.removeIf { it !== END }
        try {
            link.write(Hdlc.frame(packet))
        } catch (failure: Exception) {
            throw DiagNoAnswer("${link.name}: ${failure.message ?: failure.javaClass.simpleName}", failure)
        }
        val until = System.nanoTime() + timeoutMs * 1_000_000
        while (true) {
            val left = until - System.nanoTime()
            val reply = (if (left > 0) packets.poll(left, TimeUnit.NANOSECONDS) else null)
                ?: throw DiagNoAnswer("no answer to command ${name(packet)} in ${timeoutMs / 1000} s")
            if (reply === END) {
                packets.put(END)
                val cause = broken
                throw DiagNoAnswer("${link.name}: ${cause?.message ?: "the link ended"}", cause)
            }
            if (reply.isEmpty()) continue
            if (answers(packet, reply)) return reply
            val code = reply[0].toInt() and 0xFF
            // An error answer repeats the request after its code.
            if (code in ERRORS && reply.size > 1 && reply[1] == packet[0]) {
                throw DiagRefused(code, "the modem refused command ${name(packet)} (${ERRORS.getValue(code)})")
            }
        }
    }

    override fun close() {
        closed = true
        runCatching { link.close() }
        runCatching { reader.join(1_000) }
    }

    companion object {
        const val SUBSYSTEM_COMMAND = 75
        private const val MULTI_RADIO = 152
        private val END = ByteArray(0)

        private val ERRORS = mapOf(
            19 to "bad command", 20 to "bad parameter", 21 to "bad length", 24 to "not in this mode",
            66 to "service code needed", 71 to "security code needed", 149 to "bad transaction",
        )

        /** A packet for another radio's processor is wrapped: 7 bytes of header after the code, then the packet itself. */
        internal fun unwrap(packet: ByteArray): ByteArray =
            if (packet.size > 8 && (packet[0].toInt() and 0xFF) == MULTI_RADIO) unwrap(packet.copyOfRange(8, packet.size)) else packet

        internal fun answers(request: ByteArray, reply: ByteArray): Boolean {
            if (reply[0] != request[0]) return false
            if ((request[0].toInt() and 0xFF) != SUBSYSTEM_COMMAND) return true
            return request.size >= 4 && reply.size >= 4 && reply[1] == request[1] && reply[2] == request[2] && reply[3] == request[3]
        }

        private fun name(packet: ByteArray): String {
            val code = packet[0].toInt() and 0xFF
            if (code != SUBSYSTEM_COMMAND || packet.size < 4) return code.toString()
            return "$code/${packet[1].toInt() and 0xFF}/${(packet[2].toInt() and 0xFF) or ((packet[3].toInt() and 0xFF) shl 8)}"
        }
    }
}

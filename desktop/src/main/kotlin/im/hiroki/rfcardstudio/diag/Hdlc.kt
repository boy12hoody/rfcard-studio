package im.hiroki.rfcardstudio.diag

import java.io.ByteArrayOutputStream

/**
 * The framing of Qualcomm's DIAG protocol: the packet, its CRC-16 (X-25: polynomial 0x1021 reflected, start and final
 * xor 0xFFFF) low byte first, then 0x7E. A 0x7D or 0x7E inside is sent as 0x7D and the byte xor 0x20. As QCSuper's
 * `_hdlc_mixin.py` frames it, which the Python tools of qcom-rfcard-efs-override run on.
 */
internal object Hdlc {
    private const val END = 0x7E
    private const val ESCAPE = 0x7D

    private val TABLE = IntArray(256) { index ->
        var value = index
        repeat(8) { value = if (value and 1 != 0) (value ushr 1) xor 0x8408 else value ushr 1 }
        value
    }

    fun crc(data: ByteArray, length: Int = data.size): Int {
        var crc = 0xFFFF
        for (i in 0 until length) crc = (crc ushr 8) xor TABLE[(crc xor data[i].toInt()) and 0xFF]
        return crc xor 0xFFFF
    }

    fun frame(packet: ByteArray): ByteArray {
        val crc = crc(packet)
        val out = ByteArrayOutputStream(packet.size + 8)
        fun put(value: Int) {
            if (value == END || value == ESCAPE) {
                out.write(ESCAPE)
                out.write(value xor 0x20)
            } else out.write(value)
        }
        for (byte in packet) put(byte.toInt() and 0xFF)
        put(crc and 0xFF)
        put(crc ushr 8)
        out.write(END)
        return out.toByteArray()
    }

    /** Takes a link's bytes as they come and gives each whole packet with a right CRC; anything else is dropped. */
    class Decoder {
        private val frame = ByteArrayOutputStream()
        private var escaped = false

        fun feed(bytes: ByteArray, length: Int, onPacket: (ByteArray) -> Unit) {
            for (i in 0 until length) {
                val value = bytes[i].toInt() and 0xFF
                when {
                    value == END -> {
                        val raw = frame.toByteArray()
                        frame.reset()
                        escaped = false
                        if (raw.size < 3) continue
                        val crc = (raw[raw.size - 2].toInt() and 0xFF) or ((raw[raw.size - 1].toInt() and 0xFF) shl 8)
                        if (crc(raw, raw.size - 2) == crc) onPacket(raw.copyOf(raw.size - 2))
                    }
                    escaped -> {
                        frame.write(value xor 0x20)
                        escaped = false
                    }
                    value == ESCAPE -> escaped = true
                    else -> frame.write(value)
                }
            }
        }
    }
}

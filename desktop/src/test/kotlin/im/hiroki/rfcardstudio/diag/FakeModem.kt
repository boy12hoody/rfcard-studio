package im.hiroki.rfcardstudio.diag

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * A modem's EFS over DIAG, in memory: answers the commands [Efs] sends the way the OnePlus 13's modem answered
 * efs_tool.py and efs_rw.py, and can talk out of turn as a real port does ([noise]).
 */
internal class FakeModem : DiagLink {
    override val name = "fake modem"

    val files = HashMap<String, ByteArray>()
    val folders = hashSetOf("/", "/rfc", "/rfc/rffe_scan")

    /** Packets sent before every answer: logs, messages, another radio's wrapped packets. */
    var noise: List<ByteArray> = emptyList()

    /** Answers left unsent, to see a request time out. */
    var mute = false

    /** How many status requests say «not yet» before a sync is done; -1 for never. */
    var syncAfter = 1

    /** Whether there is anything to sync at all (else errno 306). */
    var dirty = false

    val requests = ArrayList<Int>()

    private val toClient = LinkedBlockingQueue<ByteArray>()
    private val decoder = Hdlc.Decoder()
    private val open = HashMap<Int, Pair<String, Boolean>>()
    private var nextFd = 3
    private var syncPolls = 0

    @Volatile private var closed = false

    override fun write(bytes: ByteArray) {
        decoder.feed(bytes, bytes.size) { packet ->
            if (mute) return@feed
            noise.forEach { toClient.put(Hdlc.frame(it)) }
            toClient.put(Hdlc.frame(answer(packet)))
        }
    }

    override fun read(buffer: ByteArray): Int {
        if (closed) return -1
        val next = toClient.poll(50, TimeUnit.MILLISECONDS) ?: return 0
        // In two pieces, as a link is free to deliver them.
        if (next.size > 4) {
            val rest = next.copyOfRange(3, next.size)
            next.copyInto(buffer, 0, 0, 3)
            rest.copyInto(buffer, 3)
        } else next.copyInto(buffer)
        return next.size
    }

    override fun close() {
        closed = true
    }

    private fun le(size: Int, fill: ByteBuffer.() -> Unit): ByteArray = ByteBuffer.allocate(size).order(ByteOrder.LITTLE_ENDIAN).apply(fill).array()

    private fun int(packet: ByteArray, at: Int) = ByteBuffer.wrap(packet).order(ByteOrder.LITTLE_ENDIAN).getInt(at)

    private fun path(packet: ByteArray, at: Int): String {
        var end = at
        while (end < packet.size && packet[end].toInt() != 0) end++
        return String(packet, at, end - at, Charsets.ISO_8859_1)
    }

    private fun answer(packet: ByteArray): ByteArray {
        if (packet[0].toInt() != 75 || packet[1].toInt() != 19) return byteArrayOf(19) + packet
        val command = (packet[2].toInt() and 0xFF) or ((packet[3].toInt() and 0xFF) shl 8)
        requests += command
        val head = packet.copyOf(4)
        return head + when (command) {
            0 -> packet.copyOfRange(4, packet.size)
            2 -> { // open
                val flags = int(packet, 4)
                val name = path(packet, 12)
                val writing = flags and 1 != 0
                when {
                    !writing && name !in files -> le(8) { putInt(-1); putInt(2) }
                    writing && name.substringBeforeLast('/').ifEmpty { "/" } !in folders -> le(8) { putInt(-1); putInt(2) }
                    else -> {
                        if (writing && flags and 0x200 != 0) files[name] = ByteArray(0)
                        val fd = nextFd++
                        open[fd] = name to writing
                        le(8) { putInt(fd); putInt(0) }
                    }
                }
            }
            3 -> le(4) { putInt(if (open.remove(int(packet, 4)) == null) 9 else 0) }
            4 -> { // read
                val fd = int(packet, 4)
                val count = int(packet, 8)
                val offset = int(packet, 12)
                val content = open[fd]?.let { files[it.first] }
                if (content == null) le(16) { putInt(fd); putInt(offset); putInt(-1); putInt(9) }
                else {
                    val piece = content.copyOfRange(minOf(offset, content.size), minOf(offset + count, content.size))
                    le(16) { putInt(fd); putInt(offset); putInt(piece.size); putInt(0) } + piece
                }
            }
            5 -> { // write
                val fd = int(packet, 4)
                val offset = int(packet, 8)
                val data = packet.copyOfRange(12, packet.size)
                val target = open[fd]?.takeIf { it.second }
                if (target == null) le(16) { putInt(fd); putInt(offset); putInt(-1); putInt(9) }
                else {
                    val before = files.getValue(target.first)
                    val after = before.copyOf(maxOf(before.size, offset + data.size))
                    data.copyInto(after, offset)
                    files[target.first] = after
                    dirty = true
                    le(16) { putInt(fd); putInt(offset); putInt(data.size); putInt(0) }
                }
            }
            8 -> le(4) { putInt(if (files.remove(path(packet, 4)) == null) 2 else 0.also { dirty = true }) }
            11 -> if (path(packet, 4) in folders) le(8) { putInt(1); putInt(0) } else le(8) { putInt(0); putInt(2) }
            12 -> { // readdir of /rfc only
                val sequence = int(packet, 8)
                val names = files.keys.filter { it.startsWith("/rfc/") && it.count { c -> c == '/' } == 2 }.sorted()
                val name = names.getOrNull(sequence - 1)
                le(36) {
                    putInt(1); putInt(sequence); putInt(0); putInt(0)
                    putInt(if (name == null) 0 else 0x81A4); putInt(name?.let { files.getValue(it).size } ?: 0); putInt(0); putInt(0); putInt(0)
                } + (name?.substringAfterLast('/').orEmpty().toByteArray() + 0)
            }
            13 -> le(4) { putInt(0) }
            15 -> { // stat
                val name = path(packet, 4)
                val content = files[name]
                when {
                    content != null -> le(28) { putInt(0); putInt(0x81A4); putInt(content.size); putInt(1); putInt(0); putInt(0); putInt(0) }
                    name in folders -> le(28) { putInt(0); putInt(0x41ED); putInt(0); putInt(1); putInt(0); putInt(0); putInt(0) }
                    else -> le(28) { putInt(2); putInt(0); putInt(0); putInt(0); putInt(0); putInt(0); putInt(0) }
                }
            }
            48 -> { // sync, no wait
                syncPolls = 0
                le(10) { putShort(0); putInt(77); putInt(if (dirty) 0 else 306) }
            }
            49 -> { // sync status
                val done = syncAfter >= 0 && syncPolls++ >= syncAfter
                if (done) dirty = false
                le(7) { putShort(0); put(if (done) 1 else 0); putInt(0) }
            }
            else -> return byteArrayOf(19) + packet
        }
    }
}

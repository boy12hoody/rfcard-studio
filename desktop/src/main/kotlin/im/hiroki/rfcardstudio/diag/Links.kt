package im.hiroki.rfcardstudio.diag

import com.fazecast.jSerialComm.SerialPort
import net.codecrete.usb.Usb
import net.codecrete.usb.UsbDevice
import net.codecrete.usb.UsbDirection
import net.codecrete.usb.UsbTimeoutException
import net.codecrete.usb.UsbTransferType
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException

/** No DIAG port to open; the message says what was looked for. */
class NoDiagPort(message: String, cause: Throwable? = null) : IOException(message, cause)

/** A DIAG interface on a USB device, as the system lists it. */
class UsbPort(val vendor: Int, val product: Int, val number: Int, val label: String) {
    val id: String get() = "%04x:%04x:%d".format(vendor, product, number)
}

/**
 * The phone's DIAG interface claimed straight over USB, with no driver in between: vendor class 0xFF, subclass 0xFF,
 * protocol 0x30, one bulk endpoint each way (QCSuper's auto-detection looks for the same). A phone shows it in
 * factory test mode, or with the USB setting «diag,adb». On macOS nothing else takes it; on Linux the «option»
 * driver may hold it as /dev/ttyUSBn and on Windows Qualcomm's driver as a COM port, where [SerialLink] is the way.
 */
class UsbLink private constructor(private val device: UsbDevice, private val number: Int, private val input: Int, private val output: Int) : DiagLink {
    override val name = "USB %04x:%04x interface %d".format(device.vendorId, device.productId, number)

    override fun write(bytes: ByteArray) {
        try {
            device.transferOut(output, bytes, WRITE_TIMEOUT_MS)
        } catch (failure: RuntimeException) {
            throw IOException("$name: ${failure.message}", failure)
        }
    }

    override fun read(buffer: ByteArray): Int {
        val data = try {
            device.transferIn(input, READ_TIMEOUT_MS)
        } catch (quiet: UsbTimeoutException) {
            return 0
        } catch (failure: RuntimeException) {
            return -1
        }
        if (data.size > buffer.size) throw IOException("$name: ${data.size} bytes in one transfer")
        data.copyInto(buffer)
        return data.size
    }

    override fun close() {
        runCatching { device.abortTransfers(UsbDirection.IN, input) }
        runCatching { device.releaseInterface(number) }
        runCatching { device.close() }
    }

    companion object {
        private const val READ_TIMEOUT_MS = 500
        private const val WRITE_TIMEOUT_MS = 5_000
        private const val VENDOR_CLASS = 0xFF
        private const val DIAG_PROTOCOL = 0x30

        /** Every DIAG interface now plugged in. */
        fun ports(): List<UsbPort> = Usb.getDevices().flatMap { device ->
            device.interfaces.filter { isDiag(device, it.number) }.map { found ->
                val what = listOfNotNull(device.manufacturer, device.product).joinToString(" ").ifBlank { "USB device" }
                UsbPort(device.vendorId, device.productId, found.number, what)
            }
        }

        /** Every interface of every USB device, one a line, to see what a phone shows when no DIAG interface is found. */
        fun describeAll(): List<String> = Usb.getDevices().flatMap { device ->
            device.interfaces.map { found ->
                val alternate = found.currentAlternate
                "%04x:%04x interface %d: class %02X subclass %02X protocol %02X, %d endpoints (%s)".format(
                    device.vendorId, device.productId, found.number, alternate.classCode, alternate.subclassCode, alternate.protocolCode,
                    alternate.endpoints.size, listOfNotNull(device.manufacturer, device.product).joinToString(" "),
                )
            }
        }

        private fun isDiag(device: UsbDevice, number: Int): Boolean {
            val alternate = device.getInterface(number)?.currentAlternate ?: return false
            return alternate.classCode == VENDOR_CLASS && alternate.subclassCode == VENDOR_CLASS && alternate.protocolCode == DIAG_PROTOCOL &&
                alternate.endpoints.count { it.transferType == UsbTransferType.BULK } == 2
        }

        /** Opens the port [selector] names: "auto" for the only DIAG interface there is, or "vid:pid" / "vid:pid:interface" in hex. */
        fun open(selector: String = "auto"): UsbLink {
            val parts = selector.trim().lowercase().split(':')
            val (device, number) = if (selector.isBlank() || parts == listOf("auto")) {
                val ports = ports()
                if (ports.isEmpty()) throw NoDiagPort("no USB device shows a DIAG interface (class FF, subclass FF, protocol 30)")
                if (ports.size > 1) throw NoDiagPort("more than one DIAG interface: ${ports.joinToString { it.id }}; name one")
                val port = ports.single()
                Usb.getDevices().first { it.vendorId == port.vendor && it.productId == port.product } to port.number
            } else {
                val ids = parts.map { it.toIntOrNull(16) }
                if (parts.size !in 2..3 || ids.take(2).any { it == null }) throw NoDiagPort("«$selector» is not auto, vid:pid or vid:pid:interface")
                val device = Usb.getDevices().firstOrNull { it.vendorId == ids[0] && it.productId == ids[1] }
                    ?: throw NoDiagPort("no USB device ${parts[0]}:${parts[1]}")
                val number = if (parts.size == 3) parts[2].toIntOrNull() ?: throw NoDiagPort("«${parts[2]}» is not an interface number")
                else device.interfaces.firstOrNull { isDiag(device, it.number) }?.number
                    ?: throw NoDiagPort("USB device ${parts[0]}:${parts[1]} shows no DIAG interface")
                device to number
            }
            val endpoints = device.getInterface(number)?.currentAlternate?.endpoints.orEmpty().filter { it.transferType == UsbTransferType.BULK }
            val input = endpoints.firstOrNull { it.direction == UsbDirection.IN }?.number
            val output = endpoints.firstOrNull { it.direction == UsbDirection.OUT }?.number
            if (input == null || output == null) throw NoDiagPort("interface $number has no bulk endpoint pair")
            try {
                device.open()
                device.claimInterface(number)
            } catch (failure: RuntimeException) {
                runCatching { device.close() }
                throw NoDiagPort(
                    "the DIAG interface is there but cannot be claimed (${failure.message}); another program or a driver may hold it", failure,
                )
            }
            return UsbLink(device, number, input, output)
        }
    }
}

/**
 * The DIAG port as a serial port: what Qualcomm's Windows driver («Qualcomm HS-USB Diagnostics», COMn) and Linux's
 * «option» driver (/dev/ttyUSBn) make of the same USB interface.
 */
class SerialLink private constructor(private val port: SerialPort) : DiagLink {
    override val name: String = "serial port ${port.systemPortName}"

    override fun write(bytes: ByteArray) {
        var at = 0
        while (at < bytes.size) {
            val piece = if (at == 0) bytes else bytes.copyOfRange(at, bytes.size)
            val sent = port.writeBytes(piece, piece.size)
            if (sent <= 0) throw IOException("$name: nothing could be sent")
            at += sent
        }
    }

    override fun read(buffer: ByteArray): Int {
        val count = port.readBytes(buffer, buffer.size)
        return if (count < 0 || !port.isOpen) -1 else count
    }

    override fun close() {
        port.closePort()
    }

    companion object {
        /** Serial ports that look like a DIAG port by their description; the rest are left to be named. */
        fun likely(): List<String> = SerialPort.getCommPorts()
            .filter { port -> listOf(port.descriptivePortName, port.portDescription).any { it.contains("diag", ignoreCase = true) } }
            .map { it.systemPortName }

        fun open(name: String): SerialLink {
            val port = try {
                SerialPort.getCommPort(name)
            } catch (failure: RuntimeException) {
                throw NoDiagPort("no serial port $name", failure)
            }
            port.setComPortParameters(115_200, 8, SerialPort.ONE_STOP_BIT, SerialPort.NO_PARITY)
            port.setComPortTimeouts(SerialPort.TIMEOUT_READ_SEMI_BLOCKING, 500, 5_000)
            if (!port.openPort()) throw NoDiagPort("serial port $name could not be opened; another program may hold it")
            return SerialLink(port)
        }
    }
}

/** DIAG over a socket: what `diag_socket_log` on the phone connects to, or a relay such as qcom-rfcard-efs-override's relay.py. */
class SocketLink(private val socket: Socket, private val also: () -> Unit = {}) : DiagLink {
    override val name: String = "TCP ${socket.remoteSocketAddress}"
    private val input = socket.getInputStream()
    private val output = socket.getOutputStream()

    init {
        socket.soTimeout = 500
        socket.tcpNoDelay = true
    }

    override fun write(bytes: ByteArray) {
        output.write(bytes)
        output.flush()
    }

    override fun read(buffer: ByteArray): Int = try {
        input.read(buffer)
    } catch (quiet: SocketTimeoutException) {
        0
    }

    override fun close() {
        runCatching { socket.close() }
        runCatching { also() }
    }

    companion object {
        fun connect(host: String, port: Int): SocketLink = try {
            SocketLink(Socket().apply { connect(InetSocketAddress(host, port), 5_000) })
        } catch (failure: IOException) {
            throw NoDiagPort("nothing answers at $host:$port (${failure.message})", failure)
        }

        /** A listening socket on this computer alone, at a free port. */
        fun listen(): ServerSocket = ServerSocket(0, 1, InetAddress.getLoopbackAddress())
    }
}

/** Opens the port a selector names: "auto", "vid:pid[:interface]", a serial port ("COM5", "/dev/ttyUSB0") or "tcp:host:port". */
fun openDiagLink(selector: String): DiagLink {
    val text = selector.trim()
    return when {
        text.startsWith("tcp:", ignoreCase = true) -> {
            val address = text.substring(4)
            val port = address.substringAfterLast(':').toIntOrNull() ?: throw NoDiagPort("«$text» is not tcp:host:port")
            SocketLink.connect(address.substringBeforeLast(':'), port)
        }
        text.startsWith("/") || text.startsWith("COM", ignoreCase = true) || text.startsWith("tty", ignoreCase = true) || text.startsWith("cu.") ->
            SerialLink.open(text)
        text.isEmpty() || text.equals("auto", ignoreCase = true) -> {
            if (UsbLink.ports().isEmpty()) {
                // Where a driver has taken the interface, it shows as a serial port instead.
                val serial = SerialLink.likely()
                if (serial.size == 1) return SerialLink.open(serial.single())
            }
            UsbLink.open("auto")
        }
        else -> UsbLink.open(text)
    }
}

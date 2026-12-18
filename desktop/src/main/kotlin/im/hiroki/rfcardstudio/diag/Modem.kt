package im.hiroki.rfcardstudio.diag

/** How the modem's DIAG port is reached. */
sealed interface Connection {
    /**
     * A DIAG port the phone shows by itself, with no root: [selector] is "auto", a USB "vid:pid[:interface]", a serial
     * port ("COM5", "/dev/ttyUSB0") or "tcp:host:port" ([openDiagLink]).
     */
    data class Port(val selector: String = "auto") : Connection

    /** A rooted phone through adb ([Adb.diagLink]); [adb] is the program, [serial] the phone when there are several. */
    data class AdbRoot(val adb: String, val serial: String? = null) : Connection
}

/** Opens the modem's file system over [connection], runs [block], and closes the port again. */
fun <T> withEfs(connection: Connection, block: (Efs) -> T): T {
    val link = when (connection) {
        is Connection.Port -> openDiagLink(connection.selector)
        is Connection.AdbRoot -> Adb(connection.adb, connection.serial).diagLink()
    }
    return DiagClient(link).use { client ->
        val efs = Efs(client)
        efs.hello()
        block(efs)
    }
}

/** [withEfs], or a stand-in for it where there is no phone. */
interface EfsOpener {
    fun <T> use(connection: Connection, block: (Efs) -> T): T

    companion object {
        val REAL = object : EfsOpener {
            override fun <T> use(connection: Connection, block: (Efs) -> T): T = withEfs(connection, block)
        }
    }
}

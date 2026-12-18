package im.hiroki.rfcardstudio.desktop

import im.hiroki.rfcardstudio.diag.Adb
import im.hiroki.rfcardstudio.diag.Connection
import im.hiroki.rfcardstudio.diag.DiagClient
import im.hiroki.rfcardstudio.diag.DiagLink
import im.hiroki.rfcardstudio.diag.Efs
import im.hiroki.rfcardstudio.diag.EfsOpener
import im.hiroki.rfcardstudio.diag.FakeModem
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files
import java.util.prefs.Preferences

/** Factory test mode asked for from the window, with an adb that only answers as told: no phone is restarted here. */
class FtmTest {

    /** adb as a list of what it was asked. [devices] is what `adb devices` lists; [takesDiag] whether the phone takes the USB setting. */
    private class FakeAdb(var devices: String, var takesDiag: Boolean = true) : Adb("adb", null, 0) {
        val asked = ArrayList<String>()
        var usb = "mtp,adb"

        override fun run(vararg args: String, input: String?, timeoutMs: Long): Output {
            asked += args.joinToString(" ")
            return when {
                args[0] == "devices" -> Output("List of devices attached\n$devices\n", "", 0)
                args[0] == "reboot" -> Output("", "", 0)
                args.take(3) == listOf("shell", "setprop", "sys.usb.config") -> Output("", "", 0).also { if (takesDiag) usb = args[3] }
                args.take(3) == listOf("shell", "getprop", "sys.usb.config") -> Output("$usb\n", "", 0)
                else -> Output("", "not expected: ${args.joinToString(" ")}", 1)
            }
        }
    }

    private val phone = "3B1F5DE5MS11ZCAC       device usb:1-1 product:CPH2653 model:CPH2653 device:OP5D55L1 transport_id:2"

    private class Round(val studio: Studio, val modem: FakeModem, private val store: Preferences, private val data: java.io.File) {
        fun settle(): UiState {
            Thread.sleep(50)
            while (studio.state.value.step != null) Thread.sleep(10)
            return studio.state.value
        }

        fun end() {
            store.removeNode()
            data.deleteRecursively()
        }
    }

    private fun round(adb: FakeAdb?, port: Boolean = true): Round {
        val modem = FakeModem()
        val opener = object : EfsOpener {
            override fun <T> use(connection: Connection, block: (Efs) -> T): T {
                val link = object : DiagLink by modem {
                    override fun close() = Unit
                }
                return DiagClient(link, 2_000).use { client -> block(Efs(client).also { it.hello() }) }
            }
        }
        val store = Preferences.userRoot().node("im/hiroki/rfcardstudio/desktop-test-${System.nanoTime()}")
        val data = Files.createTempDirectory("rfcard-studio-ftm").toFile()
        return Round(Studio(store, opener, data, adb = { adb }, diagPort = { port }, settleMs = 0), modem, store, data)
    }

    private fun failed(state: UiState) = (state.notice as Notice.Failed).problem

    @Test
    fun withoutAPhoneNothingIsRestarted() {
        for ((devices, problem) in listOf("" to Problem.NO_PHONE, "3B1F5DE5MS11ZCAC unauthorized usb:1-1" to Problem.UNAUTHORIZED, "$phone\nemulator-5554 device" to Problem.SEVERAL_PHONES)) {
            val adb = FakeAdb(devices)
            val round = round(adb)
            try {
                round.studio.enterFtm()
                val state = round.settle()
                assertEquals(problem, failed(state))
                assertNull(state.ftm)
                assertTrue("only looked: ${adb.asked}", adb.asked.all { it.startsWith("devices") })
            } finally {
                round.end()
            }
        }
        val none = round(null)
        try {
            none.studio.enterFtm()
            assertEquals(Problem.NO_ADB, failed(none.settle()))
        } finally {
            none.end()
        }
    }

    @Test
    fun aPhoneIsRestartedAndTheWindowAsksWhatItShows() {
        val adb = FakeAdb(phone)
        val round = round(adb)
        try {
            round.studio.enterFtm()
            var state = round.settle()
            assertNull(state.notice)
            assertEquals(Ftm.ASKED, state.ftm)
            assertEquals(listOf("devices -l", "reboot ftm"), adb.asked)
            // It came up as always: nothing more is sent, and the window says what to use instead.
            round.studio.ftmNormalBoot()
            state = round.settle()
            assertNull(state.ftm)
            assertEquals(Notice.FtmClosed, state.notice)
            assertEquals(2, adb.asked.size)
        } finally {
            round.end()
        }
    }

    @Test
    fun theTestScreenOpensTheDiagPortAndLeavingRestarts() {
        val adb = FakeAdb(phone)
        val round = round(adb)
        try {
            round.studio.change(Settings(way = Way.ADB))
            round.studio.enterFtm()
            round.settle()
            round.studio.ftmScreenSeen()
            var state = round.settle()
            assertEquals(Ftm.ON, state.ftm)
            assertEquals(Way.USB, state.settings.way)
            assertTrue(adb.asked.contains("shell setprop sys.usb.config diag,adb"))
            assertEquals("diag,adb", adb.usb)
            // The phone was read over the port: this modem has no scan, which is what it said.
            assertEquals(Problem.NO_CARD, failed(state))
            assertTrue(round.modem.requests.isNotEmpty())

            round.studio.leaveFtm()
            state = round.settle()
            assertNull(state.ftm)
            assertEquals(Notice.FtmLeft, state.notice)
            assertEquals("reboot", adb.asked.last())
            assertFalse(state.restartDue)
        } finally {
            round.end()
        }
    }

    @Test
    fun aPhoneThatKeepsItsUsbSettingIsSaidSo() {
        // The setting is refused: both are tried, and the way out stays.
        val refused = FakeAdb(phone, takesDiag = false)
        val round = round(refused)
        try {
            round.studio.enterFtm()
            round.settle()
            round.studio.ftmScreenSeen()
            val state = round.settle()
            assertEquals(Problem.FTM_NO_DIAG, failed(state))
            assertEquals(Ftm.ASKED, state.ftm)
            for (setting in Adb.DIAG_SETTINGS) assertTrue(refused.asked.contains("shell setprop sys.usb.config $setting"))
            assertTrue(round.modem.requests.isEmpty())
            round.studio.leaveFtm()
            assertNull(round.settle().ftm)
            assertEquals("reboot", refused.asked.last())
        } finally {
            round.end()
        }
        // The setting is taken, but the computer can open no port (no driver for it, say).
        val noPort = round(FakeAdb(phone), port = false)
        try {
            noPort.studio.enterFtm()
            noPort.settle()
            noPort.studio.ftmScreenSeen()
            val state = noPort.settle()
            assertEquals(Problem.FTM_NO_DIAG, failed(state))
            assertEquals(Ftm.ASKED, state.ftm)
        } finally {
            noPort.end()
        }
    }

    /** On Windows the DIAG interface has no driver until one is put on it, and the window says how; elsewhere it does not. */
    @Test
    fun windowsIsToldAboutZadig() {
        for (hant in listOf(false, true)) {
            val windows = Words(hant, windows = true)
            val other = Words(hant, windows = false)
            for (problem in listOf(Problem.NO_PORT, Problem.FTM_NO_DIAG)) {
                assertTrue(windows.help(problem)!!.contains("Zadig"))
                assertTrue(windows.help(problem)!!.contains("WinUSB"))
                assertFalse(other.help(problem)!!.contains("Zadig"))
            }
        }
    }

    @Test
    fun leavingWithoutAdbSaysWhichKeysToHold() {
        val adb = FakeAdb(phone)
        val round = round(adb)
        try {
            round.studio.enterFtm()
            round.settle()
            adb.devices = ""
            round.studio.leaveFtm()
            val state = round.settle()
            assertEquals(Problem.FTM_NO_PHONE, failed(state))
            assertEquals(Ftm.ASKED, state.ftm)
            assertFalse(adb.asked.contains("reboot"))
            assertTrue(Words.of("en").help(Problem.FTM_NO_PHONE)!!.contains("volume-up"))
        } finally {
            round.end()
        }
    }
}

package im.hiroki.rfcardstudio.desktop

import im.hiroki.rfcardstudio.diag.Connection
import im.hiroki.rfcardstudio.diag.DiagClient
import im.hiroki.rfcardstudio.diag.Efs
import im.hiroki.rfcardstudio.diag.EfsOpener
import im.hiroki.rfcardstudio.diag.FakeModem
import im.hiroki.rfcardstudio.rfcard.RfCardDonor
import im.hiroki.rfcardstudio.rfcard.RfCardInspect
import im.hiroki.rfcardstudio.rfcard.RfCardMbn
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.prefs.Preferences

/**
 * The window's whole round on a modem in memory, with a real phone's cards: RFCARD_FIXTURES as in core's tests
 * (mbn-all/ and rffe_scan.dat of the OnePlus 13), skipped when it is not set.
 */
class StudioTest {

    private fun fixtures(): File {
        val configured = (System.getProperty("RFCARD_FIXTURES") ?: System.getenv("RFCARD_FIXTURES")).orEmpty().trim()
        assumeTrue("RFCARD_FIXTURES is not set", configured.isNotEmpty())
        return File(configured)
    }

    private fun opener(modem: FakeModem) = object : EfsOpener {
        override fun <T> use(connection: Connection, block: (Efs) -> T): T {
            assertEquals(Connection.Port("auto"), connection)
            // Each use is a port opened anew, as on a phone.
            val link = object : im.hiroki.rfcardstudio.diag.DiagLink by modem {
                override fun close() = Unit
            }
            return DiagClient(link, 3_000).use { client -> block(Efs(client).also { it.hello() }) }
        }
    }

    private fun Studio.settle(): UiState {
        val until = System.nanoTime() + 180_000_000_000
        Thread.sleep(50)
        while (state.value.step != null) {
            check(System.nanoTime() < until) { "still ${state.value.step}" }
            Thread.sleep(20)
        }
        return state.value
    }

    private fun prefs() = Preferences.userRoot().node("im/hiroki/rfcardstudio/desktop-test-${System.nanoTime()}")

    @Test
    fun checksBuildsWritesAndRemoves() {
        val fixtures = fixtures()
        val scan = File(fixtures, "rffe_scan.dat").readBytes()
        val modem = FakeModem().apply { files["/rfc/rffe_scan/rffe_scan.dat"] = scan }
        val data = Files.createTempDirectory("rfcard-studio-test").toFile()
        val store = prefs()
        try {
            val studio = Studio(store, opener(modem), data)
            studio.change(Settings(folder = File(fixtures, "mbn-all").path))
            studio.check()
            var state = studio.settle()
            assertNull(state.notice)
            val phone = state.phone!!
            assertEquals("0542", phone.card)
            val cards = phone.cards!!
            assertEquals(43, cards.files.size)
            assertEquals(RfCardInspect.InPlace.None, cards.inPlace)
            val dats = RfCardMbn.rfcardDats(File(fixtures, "mbn-all/rf_config_0542_0_0.mbn").readBytes())
            assertArrayEquals(dats.first { it.path == "/rfc/0542_0_res.dat" }.efs, cards.stockRes)

            studio.build()
            state = studio.settle()
            assertNull(state.notice)
            val preview = state.preview!!
            assertEquals(RfCardDonor.MERGED, preview.candidate.card)
            // What the window builds is what the generator gives for the same cards and switches.
            val options = state.settings.options
            val expected = RfCardDonor.choose(
                "0542", cards.files.getValue("0542"), cards.files, null, scan, null, options.ulCa, options.lowerMimo, options.endc, options.nrca,
            ).merged!!.result.efsRes!!
            assertArrayEquals(expected, preview.res)
            assertArrayEquals(cards.stockCmn, preview.cmn)
            assertTrue(preview.contents.counts.lte > cards.stock.counts.lte)

            studio.writeModified()
            state = studio.settle()
            val written = state.notice as Notice.Done
            assertEquals(Notice.What.MODIFIED, written.what)
            assertTrue(written.synced)
            assertNull("nothing was in place to keep", written.backup)
            assertArrayEquals(expected, modem.files["/rfc/0542_0_res.dat"])
            assertArrayEquals(cards.stockCmn, modem.files["/rfc/0542_0_cmn.dat"])
            assertTrue(state.restartDue)
            assertTrue(state.phone!!.cards!!.inPlace is RfCardInspect.InPlace.Modified)

            // The same build again is what the phone has already.
            studio.build()
            assertTrue(studio.settle().preview!!.same)

            studio.remove()
            state = studio.settle()
            val removed = state.notice as Notice.Done
            assertEquals(Notice.What.REMOVED, removed.what)
            assertEquals(setOf("/rfc/rffe_scan/rffe_scan.dat"), modem.files.keys)
            // What was replaced is kept on this computer.
            val kept = File(assertNotNull(removed.backup).let { removed.backup!! })
            assertArrayEquals(expected, File(kept, "0542_0_res.dat").readBytes())
            assertArrayEquals(cards.stockCmn, File(kept, "0542_0_cmn.dat").readBytes())
            assertEquals(RfCardInspect.InPlace.None, state.phone!!.cards!!.inPlace)
        } finally {
            store.removeNode()
            data.deleteRecursively()
        }
    }

    /** Without the card files the card is still named and an override can still be removed. */
    @Test
    fun removesWithoutCardFiles() {
        val fixtures = fixtures()
        val modem = FakeModem().apply {
            files["/rfc/rffe_scan/rffe_scan.dat"] = File(fixtures, "rffe_scan.dat").readBytes()
            files["/rfc/0542_0_res.dat"] = byteArrayOf(7, 1, 2)
            files["/rfc/0542_0_cmn.dat"] = byteArrayOf(7, 3)
        }
        val data = Files.createTempDirectory("rfcard-studio-test").toFile()
        val store = prefs()
        try {
            val studio = Studio(store, opener(modem), data)
            studio.check()
            var state = studio.settle()
            assertEquals("0542", state.phone!!.card)
            assertNull(state.phone!!.cards)
            assertEquals(Problem.NO_FOLDER, state.phone!!.cardsProblem!!.problem)
            studio.remove()
            state = studio.settle()
            assertEquals(Notice.What.REMOVED, (state.notice as Notice.Done).what)
            assertEquals(setOf("/rfc/rffe_scan/rffe_scan.dat"), modem.files.keys)
            assertNull(state.phone!!.res)
        } finally {
            store.removeNode()
            data.deleteRecursively()
        }
    }
}

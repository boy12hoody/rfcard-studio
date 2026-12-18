package im.hiroki.rfcardstudio.diag

import im.hiroki.rfcardstudio.rfcard.RfCardOverride
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class DiagTest {

    private fun hex(text: String) = text.replace(" ", "").chunked(2).map { it.toInt(16).toByte() }.toByteArray()

    /** The CRC's check value, and frames as QCSuper's hdlc_encapsulate gives them (run 2026-12-18). */
    @Test
    fun framesAsQcsuperDoes() {
        assertEquals(0x906E, Hdlc.crc("123456789".toByteArray()))
        assertArrayEquals(hex("4b 13 0f 00 2f 72 66 63 00 e2 c3 7e"), Hdlc.frame(hex("4b 13 0f 00 2f 72 66 63 00")))
        assertArrayEquals(hex("7d 5e 7d 5d 00 41 f3 24 7e"), Hdlc.frame(hex("7e 7d 00 41")))
    }

    @Test
    fun decoderTakesPiecesAndDropsBrokenFrames() {
        val packets = listOf(hex("4b 13 0f 00 2f 72 66 63 00"), hex("7e 7d 00 41"), ByteArray(700) { (it * 7).toByte() })
        val stream = packets.map(Hdlc::frame).reduce { a, b -> a + b }.toMutableList()
        // A frame cut short and one with a wrong CRC in between; neither comes out.
        val bad = Hdlc.frame(hex("01 02 03 04")).also { it[1] = 9 }
        val all = (bad.toList() + stream + bad.toList().drop(2)).toByteArray()
        for (piece in listOf(1, 3, 64, all.size)) {
            val got = ArrayList<ByteArray>()
            val decoder = Hdlc.Decoder()
            all.toList().chunked(piece).forEach { part -> decoder.feed(part.toByteArray(), part.size) { got += it } }
            assertEquals("pieces of $piece", packets.size, got.size)
            packets.zip(got).forEach { (want, have) -> assertArrayEquals(want, have) }
        }
    }

    private fun session(modem: FakeModem, timeoutMs: Long = 2_000, block: (Efs) -> Unit) =
        DiagClient(modem, timeoutMs).use { client -> block(Efs(client).also { it.hello() }) }

    @Test
    fun readsWritesAndRemoves() {
        val modem = FakeModem()
        val scan = ByteArray(1084) { (it % 251).toByte() }
        modem.files["/rfc/rffe_scan/rffe_scan.dat"] = scan
        session(modem) { efs ->
            assertArrayEquals(scan, efs.read("/rfc/rffe_scan/rffe_scan.dat"))
            assertNull(efs.read("/rfc/0542_0_res.dat"))
            assertNull(efs.stat("/rfc/0542_0_res.dat"))
            // Sizes around the pieces written (512) and read (1024), and an empty file.
            for (size in listOf(0, 1, 511, 512, 513, 1023, 1024, 1025, 52_994)) {
                val content = ByteArray(size) { (it * 31 + size).toByte() }
                efs.write("/rfc/0542_0_res.dat", content)
                assertArrayEquals("size $size", content, efs.read("/rfc/0542_0_res.dat"))
                assertEquals(size, efs.stat("/rfc/0542_0_res.dat")!!.size)
                assertTrue(efs.stat("/rfc/0542_0_res.dat")!!.isFile)
            }
            assertEquals(listOf("0542_0_res.dat"), efs.list("/rfc").map { it.name })
            assertTrue(efs.remove("/rfc/0542_0_res.dat"))
            assertFalse(efs.remove("/rfc/0542_0_res.dat"))
            assertFalse(efs.stat("/rfc")!!.isFile)
        }
    }

    @Test
    fun writesOnlyAnRfCardsPair() {
        val modem = FakeModem()
        session(modem) { efs ->
            for (path in listOf("/nv/item_files/rfnv/00012345", "/rfc/rffe_scan/rffe_scan.dat", "/rfc/542_0_res.dat", "/rfc/0542_0_res.dat.bak", "/rfc/../nv/x")) {
                modem.requests.clear()
                assertThrows(IOException::class.java) { efs.write(path, byteArrayOf(1)) }
                assertThrows(IOException::class.java) { efs.remove(path) }
                assertTrue("nothing is sent for $path", modem.requests.isEmpty())
            }
            efs.write(Efs.PROBE_PATH, byteArrayOf(1, 2, 3))
            efs.write("/rfc/0305_0_cmn.dat", byteArrayOf(4))
        }
        assertEquals(setOf(Efs.PROBE_PATH, "/rfc/0305_0_cmn.dat"), modem.files.keys)
    }

    /** A port others listen on: logs, messages, another radio's packets and stale answers come before the answer. */
    @Test
    fun passesOverWhatItDidNotAskFor() {
        val modem = FakeModem()
        val wrappedLog = hex("98 01 00 00 01 00 00 00") + hex("10 00 0c 00 0c 00 c0 b0 00 00 00 00 00 00 00 00")
        modem.noise = listOf(
            hex("10 00 0c 00 0c 00 c0 b0 00 00 00 00 00 00 00 00"), hex("79 01 00 00 01 02 03"), wrappedLog,
            hex("4b 13 27 00 00 00 00 00"), hex("4b 12 0f 00 00 00 00 00"),
        )
        modem.files["/rfc/0542_0_cmn.dat"] = ByteArray(3000) { it.toByte() }
        session(modem) { efs ->
            assertArrayEquals(modem.files["/rfc/0542_0_cmn.dat"], efs.read("/rfc/0542_0_cmn.dat"))
            efs.write("/rfc/0542_0_res.dat", ByteArray(2000) { 5 })
            assertEquals(2000, efs.stat("/rfc/0542_0_res.dat")!!.size)
        }
    }

    @Test
    fun anAnswerWrappedForAnotherRadioCounts() {
        assertArrayEquals(hex("4b 13 0f 00 02 00 00 00"), DiagClient.unwrap(hex("98 01 00 00 01 00 00 00 4b 13 0f 00 02 00 00 00")))
        assertTrue(DiagClient.answers(hex("4b 13 0f 00 2f 00"), hex("4b 13 0f 00 02 00 00 00")))
        assertFalse(DiagClient.answers(hex("4b 13 0f 00 2f 00"), hex("4b 13 04 00 02 00 00 00")))
        assertFalse(DiagClient.answers(hex("4b 13 0f 00 2f 00"), hex("4b 12 0f 00 02 00 00 00")))
        assertTrue(DiagClient.answers(hex("00"), hex("00 01 02")))
    }

    @Test
    fun syncWaitsForTheModem() {
        val modem = FakeModem()
        session(modem) { efs ->
            assertTrue("nothing changed: nothing to wait for", efs.sync(3_000))
            efs.write(Efs.PROBE_PATH, byteArrayOf(1))
            modem.syncAfter = 2
            assertTrue(efs.sync(5_000))
            assertEquals(3, modem.requests.count { it == 49 })
            efs.write(Efs.PROBE_PATH, byteArrayOf(2))
            modem.syncAfter = -1
            assertFalse("never confirmed", efs.sync(1_200))
        }
    }

    @Test
    fun noAnswerAndRefusalsAreToldApart() {
        val modem = FakeModem()
        DiagClient(modem, 300).use { client ->
            val refused = assertThrows(DiagRefused::class.java) { client.request(hex("29 01 00")) }
            assertEquals(19, refused.code)
            modem.mute = true
            assertThrows(DiagNoAnswer::class.java) { Efs(client).stat("/rfc") }
        }
        val gone = FakeModem()
        DiagClient(gone, 2_000).use { client ->
            gone.close()
            Thread.sleep(200)
            val started = System.nanoTime()
            assertThrows(DiagNoAnswer::class.java) { Efs(client).stat("/rfc") }
            assertTrue("a link that ended fails at once", System.nanoTime() - started < 1_000_000_000)
        }
    }

    /** [RfCardOverride] over these files: a pair goes in whole, and a write that breaks off leaves nothing. */
    @Test
    fun overrideIsWholeOrNotThere() {
        val modem = FakeModem()
        val res = ByteArray(52_994) { (it * 3).toByte() }
        val cmn = ByteArray(9_000) { (it * 5).toByte() }
        session(modem) { efs ->
            val override = RfCardOverride(efs.overrideFiles())
            override.write("0542", res, cmn)
            assertArrayEquals(res, modem.files["/rfc/0542_0_res.dat"])
            assertArrayEquals(cmn, modem.files["/rfc/0542_0_cmn.dat"])
            override.remove("0542")
            assertTrue(modem.files.isEmpty())
            override.remove("0542")
        }
        // The folder is not there: the first write fails, and nothing is left.
        val broken = FakeModem().apply { folders.remove("/rfc") }
        session(broken) { efs ->
            val failed = assertThrows(RfCardOverride.Failed::class.java) { RfCardOverride(efs.overrideFiles()).write("0542", res, cmn) }
            assertTrue(failed.leftovers.isEmpty())
            assertTrue(broken.files.isEmpty())
        }
    }
}

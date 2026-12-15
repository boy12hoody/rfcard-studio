package com.efira.app.modem.qc.rfcard

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.IOException

class RfCardOverrideTest {

    /** A modem file system in memory; [corrupt] changes what a path reads back, [failWrite] refuses a path. */
    private class FakeFiles(var corrupt: String? = null, var failWrite: String? = null) : RfCardOverride.Files {
        val files = LinkedHashMap<String, ByteArray>()
        val log = mutableListOf<String>()

        override suspend fun write(path: String, content: ByteArray) {
            log += "write $path"
            if (path == failWrite) throw IOException("refused")
            files[path] = content.copyOf()
        }

        override suspend fun read(path: String, max: Int): ByteArray? {
            log += "read $path"
            val content = files[path] ?: return null
            return if (path == corrupt) content.copyOf(content.size - 1) else content.copyOf(minOf(max, content.size))
        }

        override suspend fun remove(path: String) {
            log += "remove $path"
            files.remove(path)
        }
    }

    private val res = byteArrayOf(7, 1, 2, 3)
    private val cmn = byteArrayOf(7, 4, 5)

    @Test
    fun bothFilesAreWrittenAndReadBack() = runBlocking {
        val fake = FakeFiles()
        RfCardOverride(fake).write("0542", res, cmn)
        assertArrayEquals(res, fake.files["/rfc/0542_0_res.dat"])
        assertArrayEquals(cmn, fake.files["/rfc/0542_0_cmn.dat"])
        assertEquals(
            listOf("write /rfc/0542_0_res.dat", "write /rfc/0542_0_cmn.dat", "read /rfc/0542_0_res.dat", "read /rfc/0542_0_cmn.dat"),
            fake.log,
        )
    }

    @Test
    fun aReadBackThatDiffersRemovesBoth() = runBlocking {
        val fake = FakeFiles(corrupt = "/rfc/0542_0_cmn.dat")
        try {
            RfCardOverride(fake).write("0542", res, cmn)
            fail("expected the read-back to fail")
        } catch (failure: IOException) {
            assertTrue(failure.message, "reads back different" in failure.message!!)
            assertTrue(failure.message, "nothing was left written" in failure.message!!)
        }
        assertTrue(fake.files.isEmpty())
    }

    @Test
    fun aFailedSecondWriteRemovesTheFirst() = runBlocking {
        val fake = FakeFiles(failWrite = "/rfc/0542_0_cmn.dat")
        try {
            RfCardOverride(fake).write("0542", res, cmn)
            fail("expected the write to fail")
        } catch (failure: IOException) {
            assertTrue(failure.message, failure.message!!.startsWith("refused"))
        }
        assertTrue(fake.files.isEmpty())
    }

    @Test
    fun removeTakesBothAway() = runBlocking {
        val fake = FakeFiles()
        val override = RfCardOverride(fake)
        override.write("0542", res, cmn)
        override.remove("0542")
        assertTrue(fake.files.isEmpty())
    }
}

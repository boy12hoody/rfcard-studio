package com.efira.app.modem.qc.rfcard

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.fail
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.security.MessageDigest

/**
 * RF card MBN parsing against the OnePlus 13's own firmware (SM8750, cards 0540–0552): the res/cmn pair pulled
 * out of rf_config_0542_0_0.mbn must be byte for byte what the modem accepts from EFS (its 2026-12-15 run:
 * 132 LTE CA combos stayed, the EFS override loaded). The fixtures are firmware files, not repo material: the
 * folder comes from EFIRA_RFCARD_FIXTURES (system property or environment variable, forwarded by
 * app/build.gradle.kts), and the fixture tests skip when it is not set.
 *
 * Reference: qcom-rfcard-efs-override tools/res_roundtrip.py (its verify() reports zlib_exact, item_exact and
 * segment_exact for all 14 DATs of these cards) and tools/extract_rfcard.py.
 */
class RfCardMbnTest {

    /** The stock 0542 pair in EFS layout, as the modem's F3 trace accepted it (findings.md §2). */
    private val stockResSha = "8128b01ffe0b744c70dab190e340329828ef569adbb518002f50ce1affb5ffbd"
    private val stockCmnSha = "8add0842a24a2461dc069b243e88b5f48f7e2eab222fd2844b7d3cc9687b893d"

    private fun fixtures(): Path {
        val configured = (System.getProperty("EFIRA_RFCARD_FIXTURES") ?: System.getenv("EFIRA_RFCARD_FIXTURES"))
            .orEmpty().trim()
        assumeTrue("EFIRA_RFCARD_FIXTURES is not set; the rfcard fixture tests skip", configured.isNotEmpty())
        return Paths.get(configured)
    }

    private fun fixture(path: String): ByteArray = Files.readAllBytes(fixtures().resolve(path))

    @Test
    fun theStockPairOfCard0542ComesOutByteIdentical() {
        val dats = RfCardMbn.rfcardDats(fixture("mbn/rf_config_0542_0_0.mbn"))
        val res = dats.first { it.name == "0542_0_res.dat" }
        val cmn = dats.first { it.name == "0542_0_cmn.dat" }
        assertEquals("/rfc/0542_0_res.dat", res.path)
        assertEquals("/rfc/0542_0_cmn.dat", cmn.path)
        assertArrayEquals("res differs from the file the modem accepted", fixture("expected/stock/0542_0_res.dat"), res.efs)
        assertArrayEquals("cmn differs from the file the modem accepted", fixture("expected/stock/0542_0_cmn.dat"), cmn.efs)
        assertEquals(26669, res.efs.size)
        assertEquals(6690, cmn.efs.size)
        assertEquals(stockResSha, sha256(res.efs))
        assertEquals(stockCmnSha, sha256(cmn.efs))
    }

    @Test
    fun everyFixtureCardParsesAndRecompressesByteIdentically() {
        // res_roundtrip.py reports zlib_exact=1, item_exact=1 and segment_exact=1 for all 14 DATs of these cards:
        // level-6 zlib reproduces what the MBN stores, so buildDat(decompress(dat)) must give the DAT back.
        val folder = fixtures().resolve("mbn")
        val cards = Files.list(folder).use { stream ->
            stream.map { it.fileName.toString() }
                .filter { it.startsWith("rf_config_") && it.endsWith("_0_0.mbn") }
                .sorted()
                .toList()
        }
        assertEquals("expected the 0540–0552 fixture set", 7, cards.size)
        for (name in cards) {
            val dats = RfCardMbn.rfcardDats(Files.readAllBytes(folder.resolve(name)))
            assertEquals("card $name must carry exactly its res and cmn", 2, dats.size)
            for (dat in dats) {
                assertEquals("card $name ${dat.name}", dat.mbn[0].toInt(), 0x07)
                val raw = RfCardZlib.decompress(dat.mbn, 6)
                assertArrayEquals(
                    "card $name ${dat.name}: level-6 zlib does not reproduce the stored stream",
                    dat.mbn,
                    RfCardMbn.buildDat(raw, dat.mbn[1].toInt() and 0xFF),
                )
                // The EFS layout keeps the stored zlib stream and only drops the metadata byte.
                assertArrayEquals(dat.mbn.copyOfRange(0, 1) + dat.mbn.copyOfRange(2, dat.mbn.size), dat.efs)
            }
        }
    }

    @Test
    fun theMetaByteIsTheOnlyDifferenceBetweenTheLayouts() {
        val raw = "rf card raw bytes".toByteArray()
        val mbn = RfCardMbn.buildDat(raw, 0x42)
        assertEquals(0x07, mbn[0].toInt())
        assertEquals(0x42, mbn[1].toInt())
        assertEquals(raw.size.toLong(), u32le(mbn, 2))
        assertArrayEquals(raw, RfCardZlib.decompress(mbn, 6))
        val efs = RfCardMbn.toEfs(mbn)
        assertEquals(0x07, efs[0].toInt())
        assertEquals(raw.size.toLong(), u32le(efs, 1))
        assertArrayEquals(raw, RfCardZlib.decompress(efs, 5))
        // The EFS file is the MBN item minus byte 1; nothing is recompressed.
        assertArrayEquals(mbn.copyOfRange(0, 1) + mbn.copyOfRange(2, mbn.size), efs)
    }

    @Test
    fun aSyntheticCardParsesEndToEnd() {
        val raw = ByteArray(300) { (it % 251).toByte() }
        val dat = RfCardMbn.buildDat(raw, 0x0C)
        val mbn = syntheticMbn(singleItemSegment("/rfc/9999_0_res.dat", dat))
        val dats = RfCardMbn.rfcardDats(mbn)
        assertEquals(1, dats.size)
        assertEquals("/rfc/9999_0_res.dat", dats[0].path)
        assertEquals("9999_0_res.dat", dats[0].name)
        assertArrayEquals(dat, dats[0].mbn)
        assertArrayEquals(RfCardMbn.toEfs(dat), dats[0].efs)
    }

    @Test
    fun anMbnWithoutRfcItemsIsRejected() {
        val dat = RfCardMbn.buildDat(byteArrayOf(1, 2, 3), 0x00)
        val mbn = syntheticMbn(singleItemSegment("/other/9999.dat", dat))
        try {
            RfCardMbn.rfcardDats(mbn)
            fail("expected the missing-/rfc/ rejection")
        } catch (expected: IllegalArgumentException) {
            assertEquals("no /rfc/ Large-EFS items in MBN", expected.message)
        }
    }

    @Test
    fun malformedInputsAreRejected() {
        expectRejected("expected ELF32") { RfCardMbn.mcfgSegment(byteArrayOf(1, 2, 3)) }
        // A well-formed ELF32 whose only PT_LOAD does not hold the MCFG magic.
        val plain = syntheticMbn("not a segment".toByteArray())
        expectRejected("MCFG load segment not found") { RfCardMbn.mcfgSegment(plain) }
        expectRejected("invalid MCFG magic") { RfCardMbn.parseSegment(ByteArray(64)) }
        // First byte is not the DAT tag.
        expectRejected("unexpected first byte") { RfCardMbn.toEfs(byteArrayOf(0x06, 1, 2, 3, 4, 5, 6)) }
        // The size field lies about the decompressed length.
        val lying = RfCardMbn.buildDat(byteArrayOf(9, 8, 7), 0x11)
        lying[2] = 0x7F
        expectRejected("size field does not match the decompressed data") { RfCardMbn.toEfs(lying) }
    }

    private inline fun expectRejected(message: String, block: () -> Unit) {
        try {
            block()
            fail("expected rejection: $message")
        } catch (expected: IllegalArgumentException) {
            assertEquals(message, expected.message)
        }
    }

    /** An ELF32 with one PT_LOAD program header pointing at [segment] at file offset 84. */
    private fun syntheticMbn(segment: ByteArray): ByteArray {
        val elf = ByteArray(52)
        elf[0] = 0x7F
        elf[1] = 0x45 // 'E'
        elf[2] = 0x4C // 'L'
        elf[3] = 0x46 // 'F'
        elf[4] = 1 // ELFCLASS32 (RfCardMbn.mcfgSegment)
        putU32le(elf, 28, 52) // e_phoff
        putU16le(elf, 42, 32) // e_phentsize
        putU16le(elf, 44, 1) // e_phnum
        val ph = ByteArray(32)
        putU32le(ph, 0, 1) // p_type: PT_LOAD
        putU32le(ph, 4, 84) // p_offset
        putU32le(ph, 16, segment.size.toLong()) // p_filesz
        return elf + ph + segment
    }

    /** An MCFG segment (count 2: the first item is not stored) holding one Large-EFS item. */
    private fun singleItemSegment(path: String, dat: ByteArray): ByteArray {
        val pathBytes = path.toByteArray()
        val itemLen = 12 + pathBytes.size + 6 + dat.size
        val item = ByteArray(itemLen)
        putU32le(item, 0, itemLen.toLong())
        item[4] = RfCardMbn.LARGE_EFS.toByte()
        putU16le(item, 8, 1) // Large-EFS path magic
        putU16le(item, 10, pathBytes.size)
        System.arraycopy(pathBytes, 0, item, 12, pathBytes.size)
        val dataHeader = 12 + pathBytes.size
        putU16le(item, dataHeader, 2) // data type
        putU32le(item, dataHeader + 2, dat.size.toLong())
        System.arraycopy(dat, 0, item, dataHeader + 6, dat.size)
        val segment = ByteArray(20)
        segment[0] = 0x4D // 'M'
        segment[1] = 0x43 // 'C'
        segment[2] = 0x46 // 'F'
        segment[3] = 0x47 // 'G'
        putU32le(segment, 8, 2) // item count; the first item is not stored (RfCardMbn.parseSegment)
        return segment + item
    }

    private fun sha256(data: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(data).joinToString("") { "%02x".format(it) }
}

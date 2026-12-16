package im.hiroki.rfcardstudio.modem

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test

/** The app's side of the helper's lines (helper/rfcard-helper.c names them). */
class ModemHelperTest {
    private fun failure(reply: String) = assertThrows(StudioError::class.java) { ModemHelper.answer(reply, "read") }

    @Test
    fun answersAreToldApart() {
        assertEquals("", ModemHelper.answer("ok", "write"))
        assertEquals("29331", ModemHelper.answer("ok 29331", "stat"))
        assertNull(ModemHelper.answer("none", "stat"))
        failure("err 13 not an RF card file").let {
            assertEquals(StudioError.Kind.REFUSED, it.kind)
            assertEquals("read: 13 not an RF card file", it.detail)
        }
        assertEquals(StudioError.Kind.NO_ANSWER, failure("err 0 no answer from the modem").kind)
        assertEquals(StudioError.Kind.NO_ANSWER, failure("okay").kind)
        assertEquals(StudioError.Kind.NO_ANSWER, failure("").kind)
    }

    @Test
    fun hexGoesBothWays() {
        val bytes = ByteArray(256) { it.toByte() }
        assertArrayEquals(bytes, ModemHelper.fromHex(ModemHelper.toHex(bytes)))
        assertEquals("0f10", ModemHelper.toHex(bytes, 15, 17))
        assertThrows(StudioError::class.java) { ModemHelper.fromHex("0") }
        assertThrows(StudioError::class.java) { ModemHelper.fromHex("0g") }
    }
}

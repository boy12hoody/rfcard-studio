package im.hiroki.rfcardstudio.rfcard

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ChinaPhoneTest {

    @Test
    fun theProjectNumberNamesTheHardware() {
        assertEquals("PJZ110", ChinaPhone.model("23821", "CPH2653"))
        assertEquals("PLK110", ChinaPhone.model(" 24831\n", "CPH2747"))
        assertEquals("CPH2747", ChinaPhone.model("24863", "CPH2747"))
        assertEquals("CPH2653", ChinaPhone.model(null, "CPH2653"))
        assertTrue(ChinaPhone.hardware("PJZ110"))
        assertFalse(ChinaPhone.hardware("CPH2653"))
    }

    @Test
    fun aChinaSimIsOneOfMcc460InEitherSlot() {
        assertTrue(ChinaPhone.sim("46000"))
        assertTrue(ChinaPhone.sim("46692,46011"))
        assertTrue(ChinaPhone.sim(",46001"))
        assertFalse("Taiwan", ChinaPhone.sim("46692,46697"))
        assertFalse("Hong Kong and Macau", ChinaPhone.sim("45400,45501"))
        assertFalse("an MNC that reads 460", ChinaPhone.sim("31460,50460"))
        assertFalse(ChinaPhone.sim(null))
        assertFalse(ChinaPhone.sim(","))
    }

    @Test
    fun noSimIsReadWhileTheModemRestarts() {
        assertTrue(ChinaPhone.simsRead("46692,"))
        assertFalse(ChinaPhone.simsRead(","))
        assertFalse(ChinaPhone.simsRead(""))
        assertFalse(ChinaPhone.simsRead(null))
    }

    @Test
    fun onlyChinaHardwareWithAChinaSimKeepsToNewBands() {
        assertTrue(ChinaPhone.newBandsOnly("PLK110", "46000,46000"))
        assertTrue("international firmware on China hardware", ChinaPhone.newBandsOnly(ChinaPhone.model("24831", "CPH2747"), "46692,46001"))
        assertFalse("China hardware abroad", ChinaPhone.newBandsOnly("PJZ110", "46692,46697"))
        assertFalse("international hardware with a China SIM", ChinaPhone.newBandsOnly("CPH2747", "46000"))
        assertFalse("no SIM", ChinaPhone.newBandsOnly("PLK110", null))
    }
}

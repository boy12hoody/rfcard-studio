package im.hiroki.rfcardstudio.modem

import im.hiroki.rfcardstudio.rfcard.RfCardSubband
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PhoneHardwareTest {
    @Test
    fun hardwareFollowsTheProjectNumber() {
        // The phone the sub-bands were tried on: China OnePlus 13 hardware (23821) on international firmware.
        assertEquals("PJZ110", PhoneHardware.model("23821", "CPH2653"))
        assertEquals("PJZ110", PhoneHardware.model("23821", "PJZ110"))
        // A native OxygenOS OnePlus 13 is other hardware.
        assertEquals("CPH2653", PhoneHardware.model("23894", "CPH2653"))
        assertEquals("CPH2653", PhoneHardware.model(null, "CPH2653"))
        assertEquals("PLR110", PhoneHardware.model("24855", "PLR110"))
    }

    @Test
    fun onlyTheTriedHardwareInstalls() {
        assertTrue(PhoneHardware.subbandVerified("PJZ110"))
        assertFalse(PhoneHardware.subbandVerified("CPH2653"))
        assertFalse(PhoneHardware.subbandVerified("PLK110"))
        assertFalse(PhoneHardware.subbandVerified("PMB110"))
    }

    @Test
    fun upperHalfGoesThrough28aOnTheOnePlus13AndB20OnThe15() {
        assertEquals(RfCardSubband.UpperPort.LOWER, PhoneHardware.upperB28Port("PJZ110"))
        assertEquals(RfCardSubband.UpperPort.B20, PhoneHardware.upperB28Port("PLK110"))
        assertEquals(RfCardSubband.UpperPort.DONOR, PhoneHardware.upperB28Port("PLR110"))
        assertEquals(RfCardSubband.UpperPort.DONOR, PhoneHardware.upperB28Port("CPH2653"))
    }

    @Test
    fun chinaHardwareTakesTheUpperHalfAsSecondary() {
        assertTrue(PhoneHardware.china(PhoneHardware.model("23821", "CPH2653")))
        assertTrue(PhoneHardware.china("PLK110"))
        // The OnePlus 15: the China hardware, whatever the firmware, not the international one.
        assertTrue(PhoneHardware.china(PhoneHardware.model("24831", "CPH2747")))
        assertFalse(PhoneHardware.china(PhoneHardware.model("24863", "CPH2747")))
        assertEquals("PLZ110", PhoneHardware.model("25821", "PLZ110"))
        assertFalse(PhoneHardware.china(PhoneHardware.model("23894", "CPH2653")))
    }
}

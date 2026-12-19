package im.hiroki.rfcardstudio.modem

import im.hiroki.rfcardstudio.rfcard.RfCardSubband
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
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

    /** The lines of [PhoneHardware.BAR_PROBE] that matter, as an unlocked OnePlus 13 with KernelSU in its kernel gave them (2026-12-19). */
    private val unlockedBuiltIn = """
        androidboot.verifiedbootstate = "orange"
        androidboot.veritymode = "enforcing"
        androidboot.vbmeta.device_state = "unlocked"
        console=ttynull bootconfig loglevel=6 oplusboot.verifiedbootstate=orange

        version: 35196
        flags: 0x20
        lkm: false
        bundled: false
        late_load: false
        runtime_mode: built-in
    """.trimIndent()

    @Test
    fun rootFromTheStartIsNotBarred() {
        assertNull(PhoneHardware.bar(unlockedBuiltIn))
        assertNull(PhoneHardware.bar(unlockedBuiltIn.replace("lkm: false", "lkm: true").replace("built-in", "lkm")))
        // Magisk or APatch, or a ksud that has no `debug info`: only the bootloader's word.
        assertNull(PhoneHardware.bar("androidboot.vbmeta.device_state = \"unlocked\"\nandroidboot.verifiedbootstate = \"orange\"\n"))
        // Nothing read at all decides nothing.
        assertNull(PhoneHardware.bar(null))
        assertNull(PhoneHardware.bar(""))
    }

    @Test
    fun kernelSuLoadedAfterTheStartIsBarred() {
        // ksud prints both lines; either is enough.
        assertEquals(PhoneHardware.Bar.LATE_LOAD, PhoneHardware.bar(unlockedBuiltIn.replace("late_load: false", "late_load: true")))
        assertEquals(PhoneHardware.Bar.LATE_LOAD, PhoneHardware.bar(unlockedBuiltIn.replace("runtime_mode: built-in", "runtime_mode: late-load")))
        // A temporary root on a locked phone: the late load is what is said.
        val locked = unlockedBuiltIn.replace("\"unlocked\"", "\"locked\"").replace("\"orange\"", "\"green\"")
        assertEquals(PhoneHardware.Bar.LATE_LOAD, PhoneHardware.bar(locked.replace("late_load: false", "late_load: true").replace("built-in", "late-load")))
    }

    @Test
    fun aLockedBootloaderIsBarred() {
        // bootconfig's form, with root that says nothing of a late load (a fork's ksud, or a locked phone's boot chain gone around).
        assertEquals(PhoneHardware.Bar.LOCKED, PhoneHardware.bar(unlockedBuiltIn.replace("\"unlocked\"", "\"locked\"").replace("\"orange\"", "\"green\"")))
        // The command line's form, on kernels before bootconfig.
        assertEquals(PhoneHardware.Bar.LOCKED, PhoneHardware.bar("ro quiet androidboot.vbmeta.device_state=locked androidboot.verifiedbootstate=green\n"))
        assertNull(PhoneHardware.bar("ro quiet androidboot.vbmeta.device_state=unlocked androidboot.verifiedbootstate=orange\n"))
        // Without the device state, a green boot state is a locked phone's; OPLUS's own key is not asked.
        assertEquals(PhoneHardware.Bar.LOCKED, PhoneHardware.bar("androidboot.verifiedbootstate = \"green\"\n"))
        assertNull(PhoneHardware.bar("oplusboot.verifiedbootstate=green\nandroidboot.verifiedbootstate = \"orange\"\n"))
        // The device state decides where both are there.
        assertNull(PhoneHardware.bar("androidboot.verifiedbootstate = \"green\"\nandroidboot.vbmeta.device_state = \"unlocked\"\n"))
    }
}

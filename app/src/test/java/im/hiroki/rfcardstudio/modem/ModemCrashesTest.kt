package im.hiroki.rfcardstudio.modem

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ModemCrashesTest {
    /** The OnePlus 13 on 2026-12-17: the app's restart, then two crashes of the modem's own; the first line's form is the same. */
    private val log = """
        [ 2943.812345] qcom_q6v5_pas 4080000.remoteproc-mss: fatal error received: err_inject_crash.c:416:Crash injected via Diag
        [ 3021.666601] qcom_q6v5_pas 4080000.remoteproc-mss: fatal error received: rf_nr5g_scout_cfg.c:1287:Assertion (req_cfg_p->is_active == FALSE) failed. slot 0xe28ab768 already taken
        [ 3022.000000] qcom_q6v5_pas 3000000.remoteproc-adsp: fatal error received: something.c:1:else
        [ 3033.296536] qcom_q6v5_pas 4080000.remoteproc-mss: fatal error received: rf_nr5g_scout_cfg.c:1287:Assertion (req_cfg_p->is_active == FALSE) failed. slot 0xe26baa60 already taken
        [ 3033.296649] qcom_q6v5_pas 4080000.remoteproc-mss: 4080000.remoteproc-mss subsystem failure reason: rf_nr5g_scout_cfg.c:1287
    """.trimIndent()

    @Test
    fun countsTheModemsOwnCrashes() {
        val crashes = ModemCrashes.parse(log)
        assertEquals(listOf(2943.812345, 3021.666601, 3033.296536), crashes.map { it.at })
        assertTrue(crashes[0].injected)
        assertEquals(2, ModemCrashes.ownAfter(crashes, 0.0).size)
        assertEquals(1, ModemCrashes.ownAfter(crashes, 3021.666601).size)
        assertTrue(ModemCrashes.ownAfter(crashes, 0.0).all { it.reason.startsWith("rf_nr5g_scout_cfg.c:1287") })
    }

    @Test
    fun readsNothingIntoOtherLines() {
        assertEquals(emptyList<ModemCrashes.Crash>(), ModemCrashes.parse(""))
        assertEquals(emptyList<ModemCrashes.Crash>(), ModemCrashes.parse("dmesg: Permission denied"))
        // A caller id between the time and the source, as some kernels print.
        assertEquals(1, ModemCrashes.parse("[   12.500000][  T123] subsys-pil-tz 4080000.qcom,mss: fatal error received: x.c:1:y").size)
    }
}

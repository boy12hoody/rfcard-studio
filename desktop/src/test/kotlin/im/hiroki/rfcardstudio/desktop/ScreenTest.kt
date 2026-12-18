package im.hiroki.rfcardstudio.desktop

import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.unit.Density
import im.hiroki.rfcardstudio.diag.Connection
import im.hiroki.rfcardstudio.diag.DiagClient
import im.hiroki.rfcardstudio.diag.DiagLink
import im.hiroki.rfcardstudio.diag.Efs
import im.hiroki.rfcardstudio.diag.EfsOpener
import im.hiroki.rfcardstudio.diag.FakeModem
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.prefs.Preferences

/**
 * Draws the window off screen at each stage of a round and saves the pictures to build/screens/, to look at: nothing
 * here can tell whether a layout reads well. RFCARD_FIXTURES as in [StudioTest].
 */
class ScreenTest {

    private fun shot(name: String, state: UiState, dark: Boolean, width: Int = 1240, height: Int = 840) {
        val scene = ImageComposeScene(width * 2, height * 2, Density(2f)) { StudioScreen(state, Actions(), "1.4.4", dark) }
        try {
            // A few frames: the first one lays out, later ones settle what was measured late.
            repeat(3) { scene.render(it * 16_000_000L) }
            val png = scene.render(64_000_000L).encodeToData()!!.bytes
            val file = File("build/screens/$name.png").apply { parentFile.mkdirs() }
            file.writeBytes(png)
            assertTrue(png.size > 10_000)
        } finally {
            scene.close()
        }
    }

    @Test
    fun drawsEveryStage() {
        val configured = (System.getProperty("RFCARD_FIXTURES") ?: System.getenv("RFCARD_FIXTURES")).orEmpty().trim()
        assumeTrue("RFCARD_FIXTURES is not set", configured.isNotEmpty())
        val fixtures = File(configured)
        val modem = FakeModem().apply { files["/rfc/rffe_scan/rffe_scan.dat"] = File(fixtures, "rffe_scan.dat").readBytes() }
        val opener = object : EfsOpener {
            override fun <T> use(connection: Connection, block: (Efs) -> T): T {
                val link = object : DiagLink by modem {
                    override fun close() = Unit
                }
                return DiagClient(link, 3_000).use { client -> block(Efs(client).also { it.hello() }) }
            }
        }
        val data = Files.createTempDirectory("rfcard-studio-screens").toFile()
        val store = Preferences.userRoot().node("im/hiroki/rfcardstudio/desktop-test-${System.nanoTime()}")
        fun Studio.settle(): UiState {
            Thread.sleep(50)
            while (state.value.step != null) Thread.sleep(20)
            return state.value
        }
        try {
            val studio = Studio(store, opener, data)
            shot("1-start-zh", studio.state.value.copy(settings = Settings(language = "zh-Hant")), dark = true)
            shot("1-start-en-adb", studio.state.value.copy(settings = Settings(language = "en", way = Way.ADB, cardsFrom = CardsFrom.PHONE)), dark = false)
            shot("6-ftm-asked-zh", studio.state.value.copy(settings = Settings(language = "zh-Hant"), ftm = Ftm.ASKED), dark = true)
            shot("6-ftm-closed-en", studio.state.value.copy(settings = Settings(language = "en"), notice = Notice.FtmClosed), dark = false)
            studio.change(Settings(folder = File(fixtures, "mbn-all").path, language = "zh-Hant", options = Options(useBuiltInPack = true)))
            studio.check()
            shot("2-read-zh", studio.settle(), dark = true)
            studio.build()
            val built = studio.settle()
            shot("3-built-zh", built, dark = true)
            shot("6-ftm-on-zh", built.copy(ftm = Ftm.ON), dark = true)
            shot("3-built-zh-tall", built, dark = true, height = 1500)
            shot("3-built-en-light", built.copy(settings = built.settings.copy(language = "en")), dark = false)
            shot("3-built-zh-narrow", built, dark = true, width = 980, height = 700)
            studio.writeModified()
            shot("4-written-zh", studio.settle(), dark = true)
            shot("5-busy-failed-zh", built.copy(step = Step.WRITING, notice = Notice.Failed(Problem.NO_PORT, "no USB device shows a DIAG interface (class FF, subclass FF, protocol 30)")), dark = true)
        } finally {
            store.removeNode()
            data.deleteRecursively()
        }
    }
}

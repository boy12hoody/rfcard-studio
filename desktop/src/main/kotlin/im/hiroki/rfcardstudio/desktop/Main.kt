package im.hiroki.rfcardstudio.desktop

import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.application
import androidx.compose.ui.window.rememberWindowState
import kotlinx.coroutines.delay
import java.awt.FileDialog
import java.awt.Frame
import java.io.File
import javax.swing.JFileChooser

internal val VERSION: String = System.getProperty("rfcardstudio.version") ?: "dev"

/** With arguments it is the command line ([Cli]); without, the window. */
fun main(args: Array<String>) {
    if (args.isNotEmpty()) Cli.main(args)
    application {
        val studio = remember { Studio() }
        val state by studio.state.collectAsState()
        Window(onCloseRequest = ::exitApplication, title = "RFCard Studio", state = rememberWindowState(size = DpSize(1240.dp, 840.dp))) {
            val actions = remember(studio) {
                Actions(
                    change = studio::change, check = studio::check, build = studio::build, pick = studio::pick,
                    writeModified = studio::writeModified, writeStock = studio::writeStock, remove = studio::remove, discard = studio::discard,
                    export = { chooseFolder(window, null)?.let(studio::export) },
                    chooseFolder = {
                        val settings = studio.state.value.settings
                        chooseFolder(window, settings.folder)?.let { studio.change(settings.copy(folder = it.path)) }
                    },
                    dismissNotice = studio::dismissNotice,
                    enterFtm = studio::enterFtm, ftmScreenSeen = studio::ftmScreenSeen, ftmNormalBoot = studio::ftmNormalBoot, leaveFtm = studio::leaveFtm,
                )
            }
            StudioScreen(state, actions, VERSION)
            // -Drfcardstudio.smoke=usb|adb (./gradlew :desktop:run -Psmoke=adb): reads the phone once that way, as the
            // button does, says what it found, and ends. adb also reads the card files off the phone.
            System.getProperty("rfcardstudio.smoke")?.let { way ->
                LaunchedEffect(Unit) {
                    val settings = studio.state.value.settings
                    studio.change(if (way == "adb") settings.copy(way = Way.ADB, cardsFrom = CardsFrom.PHONE) else settings.copy(way = Way.USB))
                    studio.check()
                    delay(300)
                    while (studio.state.value.step != null) delay(100)
                    val seen = studio.state.value
                    println("smoke: card ${seen.phone?.card}, cards ${seen.phone?.cards?.files?.size}, in place ${seen.phone?.cards?.inPlace?.javaClass?.simpleName}${seen.phone?.cards?.let { c -> (c.inPlace as? im.hiroki.rfcardstudio.rfcard.RfCardInspect.InPlace.Modified)?.contents?.counts?.let { " $it" }.orEmpty() + " sub-bands ${c.subBands}" }.orEmpty()}, problem ${(seen.notice as? Notice.Failed)?.let { "${it.problem} ${it.detail}" } ?: seen.phone?.cardsProblem?.message}")
                    exitApplication()
                }
            }
        }
    }
}

/** The system's own folder dialog where Java has one (macOS), else Swing's. */
private fun chooseFolder(owner: Frame, start: String?): File? {
    if (System.getProperty("os.name").orEmpty().startsWith("Mac")) {
        System.setProperty("apple.awt.fileDialogForDirectories", "true")
        try {
            val dialog = FileDialog(owner).apply {
                start?.takeIf { it.isNotBlank() }?.let { directory = it }
                isVisible = true
            }
            return dialog.file?.let { File(dialog.directory, it) }
        } finally {
            System.setProperty("apple.awt.fileDialogForDirectories", "false")
        }
    }
    val chooser = JFileChooser(start?.takeIf { it.isNotBlank() }).apply { fileSelectionMode = JFileChooser.DIRECTORIES_ONLY }
    return if (chooser.showOpenDialog(owner) == JFileChooser.APPROVE_OPTION) chooser.selectedFile else null
}

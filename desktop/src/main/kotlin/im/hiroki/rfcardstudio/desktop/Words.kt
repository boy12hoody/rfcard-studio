package im.hiroki.rfcardstudio.desktop

import im.hiroki.rfcardstudio.rfcard.LeftOut
import java.util.Locale

/**
 * What the window says, in English and in Traditional Chinese (Taiwan). Where the Android app says the same thing, the
 * words are its own (the strings.xml files under app/src/main/res).
 */
internal class Words(val hant: Boolean, private val windows: Boolean = System.getProperty("os.name").orEmpty().startsWith("Windows")) {
    private fun t(en: String, zh: String) = if (hant) zh else en

    /**
     * Windows opens a USB interface only through a driver, and gives the DIAG interface none by itself (it carries no
     * WINUSB descriptor, as adb's does). Zadig puts WinUSB on it.
     */
    private val zadig = t(
        "Windows gives the DIAG interface no driver by itself. With Zadig (zadig.akeo.ie): tick Options › List All Devices, pick the phone's entry whose USB ID ends in 00 (its Interface 0), choose WinUSB, press Install Driver, then try again here. Take care not to pick another device.",
        "Windows 不會自己替 DIAG 介面裝驅動程式。請用 Zadig（zadig.akeo.ie）：在 Options 勾選 List All Devices，選 USB ID 第三格是 00 的那一項（手機的 Interface 0），驅動程式選 WinUSB，按 Install Driver，再回來重試。小心別選到其他裝置。",
    )

    val connection = t("Connection", "連線")
    val wayUsb = t("DIAG port, no root", "DIAG 埠（免 root）")
    val wayUsbNote = t(
        "The phone has to show its DIAG interface: factory test mode (adb reboot ftm, where the firmware still allows it), or a USB setting that includes diag.",
        "手機要先開出 DIAG 介面：進工程測試模式（韌體還允許的話，用 adb reboot ftm），或 USB 設定含 diag。",
    )
    val port = t("Port", "連接埠")
    val portNote = t("auto, or VID:PID, COM5, /dev/ttyUSB0", "auto，或 VID:PID、COM5、/dev/ttyUSB0")
    val wayAdb = t("adb, rooted phone", "adb（已 root 的手機）")
    val wayAdbNote = t(
        "Runs the phone's own diag_socket_log through adb. Turn on USB debugging and allow root for the shell. The USB setting stays as it is.",
        "透過 adb 執行手機內建的 diag_socket_log。請開啟 USB 偵錯，並允許 Shell 取得 root。USB 設定不會變動。",
    )
    val ftmEnter = t("Enter factory test mode…", "進入工程測試模式…")
    val ftmEnterNote = t(
        "For a phone without root: restarts it with adb reboot ftm, to see whether its firmware still opens the DIAG port that way.",
        "給沒有 root 的手機：用 adb reboot ftm 重新啟動，看這版韌體還能不能這樣開出 DIAG 埠。",
    )
    val askFtm = t("Restart the phone into factory test mode?", "要讓手機重新啟動、進入工程測試模式嗎？")
    val askFtmText = t(
        "The phone restarts at once. If it comes up in test mode, Android does not start; you leave it from here («Leave test mode»), or by holding the power and volume-up keys for about ten seconds.",
        "手機會馬上重新啟動。進入測試模式後 Android 不會啟動；要離開時按這裡的「離開測試模式」，或長按電源鍵和音量上鍵約十秒。",
    )
    val confirmRestart = t("Restart", "重新啟動")
    val ftmAskedTitle = t("What does the phone show now?", "手機現在顯示什麼？")
    val ftmAskedNote = t("The restart was sent. Wait until the phone has come up again.", "已送出重新啟動的指令，請等手機開好再選。")
    val ftmSeen = t("A dark screen with a line of Simplified Chinese", "黑底畫面，上面有一行簡體中文")
    val ftmSeenNote = t("It is in test mode. Continue: the DIAG port is opened and the phone is read.", "已經進入測試模式。接續操作會開啟 DIAG 埠並讀取手機。")
    val ftmSeenButton = t("Continue", "接續操作")
    val ftmNormal = t("Android, as always", "跟平常一樣開機進到 Android")
    val ftmNormalNote = t("This firmware does not enter test mode from adb.", "這版韌體不能用 adb 進入測試模式。")
    val ftmNormalButton = t("It restarted normally", "手機正常開機了")
    val ftmLeave = t("Leave test mode (restart the phone)", "離開測試模式（重新啟動手機）")
    val ftmOnNote = t(
        "The phone is in factory test mode. When you are done, restart it from here; what was written takes effect then.",
        "手機在工程測試模式。做完之後按這裡重新啟動手機，寫入的變更會在開機時生效。",
    )
    val ftmClosed = t("This firmware does not enter test mode from adb", "這版韌體不能用 adb 進入測試模式")
    val ftmClosedHelp = t(
        "With root on the phone, use the Android app, or choose «adb, rooted phone» here.",
        "手機有 root 的話，請改用 Android App，或在這裡選「adb（已 root 的手機）」。",
    )
    val ftmLeft = t("The phone is restarting", "手機正在重新啟動")
    val cardFiles = t("RF card files", "RF card 檔案")
    val fromPhone = t("Read from the phone", "從手機讀取")
    val fromFolder = t("From a folder", "從資料夾讀取")
    val folderNone = t("No folder chosen", "還沒選資料夾")
    val choose = t("Choose…", "選擇…")
    val folderNote = t(
        "The unpacked modem image of the firmware the phone runs. The cards (rf_config_*.mbn) are searched for below it.",
        "手機目前韌體的 modem 映像檔解開後的資料夾，會在裡面尋找 rf_config_*.mbn。",
    )
    val changeSetup = t("Change", "變更")
    val read = t("Read the phone", "讀取手機")
    val checkAgain = t("Check again", "重新檢查")

    val labelNone = t("Not read yet", "尚未讀取")
    val labelStock = t("Original", "原廠")
    val labelModified = t("Extended", "已擴充")
    val labelPreview = t("Preview", "預覽")
    val labelProblem = t("Problem", "有問題")
    val noteNone = t("Connect the phone and read it.", "接上手機後按「讀取手機」。")
    val notePreview = t("Preview only. The modem still uses its current settings.", "尚未寫入，數據機仍使用目前的設定。")
    val inPlaceNone = t("The modem uses the file it shipped with. Nothing has been changed.", "數據機用的是原廠檔案，還沒有改過。")
    val inPlaceHalf = t("Only one of the two files is in place, so the modem ignores it. Write again, or remove it.", "兩個檔案只有一個在，數據機不會採用。請重新寫入，或把它移除。")
    val inPlaceStock = t(
        "The original pair is in place as an override. Nothing changes; it only shows that the phone accepts one.",
        "目前放的是原廠內容的覆寫檔。功能不變，只用來確認手機會採用覆寫檔。",
    )
    val inPlaceModified = t("The modem reads the extended card.", "數據機正在使用加了組合的版本。")
    val inPlaceSubbands = t(
        "The modem reads a pair the Android app wrote, with the B28 / n28 sub-bands. This program does not build sub-bands: writing from here replaces it with a pair without them.",
        "數據機正在使用 Android App 寫入的版本，帶有 B28／n28 子頻段。桌面版不處理子頻段：從這裡寫入，會換成不含子頻段的版本。",
    )
    val inPlaceUnreadable = t(
        "An override is in place that this program did not make or cannot read. If there is no signal, remove it.",
        "目前的覆寫檔不是這個程式寫的，或內容讀不懂。如果沒有訊號，請把它移除。",
    )
    val inPlaceUnknown = t("An override is in place. Without the card files its contents cannot be told.", "手機上有覆寫檔。沒有卡片檔案，看不出它的內容。")
    val inPlaceUnknownNone = t("No override is in place.", "手機上沒有覆寫檔。")
    val restartDue = t("The modem has not read the change yet. Restart the phone.", "數據機還沒讀到這次的變更，請重新啟動手機。")

    val options = t("Combo options", "組合選項")
    val optionEndc = "EN-DC"
    val optionEndcNote = t("Use LTE and 5G together.", "同時使用 LTE 和 5G。")
    val optionNrca = t("NR-CA (5G SA)", "NR-CA（5G SA）")
    val optionNrcaNote = t("Combine multiple 5G carriers, such as two on n78.", "同時使用多個 5G 載波，例如兩個 n78。")
    val optionUlCa = t("Uplink CA", "上行 CA")
    val optionUlCaNote = t("Upload on two LTE bands at once.", "同時用兩個 LTE 頻段上傳。")
    val optionLowerMimo = t("Fewer antennas where needed", "必要時減少天線數")
    val optionLowerMimoNote = t("Use two antennas on bands that cannot use four. This is common on B7.", "部分頻段無法使用四根天線時，改用兩根。B7 常有這種情況。")
    val builtIn5g = t("Built-in 5G combos", "內建 5G 組合")
    fun builtInNote(cards: Int) = t(
        "From $cards cards of the POCO F8 Ultra / Redmi K90 Pro Max. Only used when you select “All”.",
        "取自 POCO F8 Ultra／Redmi K90 Pro Max 的 $cards 張卡。只在「全部合併」時加入。",
    )
    val builtInNeeds5g = t("Turn on EN-DC or NR-CA first.", "請先開啟 EN-DC 或 NR-CA。")
    val build = t("Find combos", "尋找組合")

    val sources = t("Source cards", "來源卡")
    val sourcesNote = t(
        "“All” starts with the card that gives most and adds what the others have beyond it.",
        "「全部合併」會先選出能新增最多組合的卡，再從其他卡補齊。",
    )
    val sourcesAll = t("All", "全部合併")
    fun sourceMatch(same: Int, all: Int) = t("$same of this phone's $all RF front-end chips match this card.", "這支手機的 $all 顆 RF 前端晶片，有 $same 顆跟這張卡相同。")
    val endcNone = t("The phone's own card has no EN-DC combos, so none are added.", "手機原本的卡沒有 EN-DC 組合，所以不加 EN-DC。")
    fun endcSkipped(card: String) = t("EN-DC combos from $card are left out: they did not pass the checks.", "$card 的 EN-DC 組合沒通過檢查，沒有加入。")
    val nrcaNone = t("The phone's own card has no NR-CA combos, so none are added.", "手機原本的卡沒有 NR-CA 組合，所以不加 NR-CA。")
    fun nrcaSkipped(card: String) = t("NR-CA combos from $card are left out: they did not pass the checks.", "$card 的 NR-CA 組合沒有通過檢查，沒有加入。")
    val resultNone = t("None of these combos can be added on this phone.", "這些組合都沒辦法加到這支手機上。")
    val resultSame = t("The phone already has exactly this.", "手機上已經是這個版本。")
    val notWritten = t("Not written yet", "還沒寫入手機")
    val write = t("Write", "寫入")
    val discard = t("Discard", "捨棄")
    val export = t("Save files…", "儲存檔案…")
    val exportNote = t("Saves the pair as it goes to /rfc/, for another tool to write.", "把要放進 /rfc/ 的兩個檔案存到電腦，給其他工具寫入。")
    val leftOut = t("Variants left out", "略過的變體")
    fun leftOutLine(count: Int, why: String) = t("$count × $why", "$count 筆：$why")
    fun leftOutText(kind: LeftOut) = when (kind) {
        LeftOut.NO_PATH -> t("this phone has no such receive or transmit path", "這支手機沒有對應的收發路徑")
        LeftOut.NEVER_PAIRED -> t("the original card never uses these paths together", "原廠卡從來不會同時使用這些路徑")
        LeftOut.SHARED -> t("bands or carriers would share the same hardware", "頻段或載波會搶用同一組硬體")
        LeftOut.PATH_SET -> t("the antennas do not add up on this phone", "天線配置跟這支手機不符")
        LeftOut.NO_ROUTE -> t("the source card has no clear route for it", "來源卡沒有明確的路由")
        LeftOut.NOT_BUILT -> t("this kind of 5G carrier is not supported (class B, or uplink only)", "不支援這種 5G 載波（B 類，或只有上行）")
        LeftOut.THERE_ALREADY -> t("already there", "已經有了")
        LeftOut.OTHER -> t("other reasons", "其他原因")
    }

    val restoreTitle = t("Undo", "復原")
    val restoreNote = t("Removing the override brings the original back. The modem's own file is never touched.", "移除覆寫檔就會回到原廠狀態。數據機本身的檔案不會被更動。")
    val remove = t("Remove the override", "移除覆寫檔")
    val stockNote = t(
        "First time on this phone? Write the original contents as an override first. If the signal comes back after a restart, the phone accepts overrides.",
        "第一次在這支手機上用？可以先寫入原廠內容試試。重新啟動後訊號有回來，就表示手機會採用覆寫檔。",
    )
    val writeStock = t("Try with the original contents", "先用原廠內容測試")

    val askModified = t("Write the new combos?", "要寫入新的組合嗎？")
    val askStock = t("Write the original contents?", "要寫入原廠內容嗎？")
    val askRemove = t("Remove the override?", "要移除覆寫檔嗎？")
    val askEffect = t(
        "The change takes effect when the phone restarts. This program restarts neither the phone nor the modem.",
        "手機重新啟動後才會生效。這個程式不會重新啟動手機，也不會重新啟動數據機。",
    )
    val askUndo = t(
        "If the signal does not come back, connect the phone again and remove the override. That works without signal.",
        "如果訊號沒有回來，再接上電腦移除覆寫檔即可，沒有訊號也能操作。",
    )
    val confirmWrite = t("Write", "寫入")
    val confirmRemove = t("Remove", "移除")
    val cancel = t("Cancel", "取消")
    val close = t("Close", "關閉")

    fun done(what: Notice.What) = when (what) {
        Notice.What.MODIFIED -> t("New combos written", "已寫入新的組合")
        Notice.What.STOCK -> t("Original contents written", "已寫入原廠內容")
        Notice.What.REMOVED -> t("Override removed", "已移除覆寫檔")
    }
    val doneRestartPhone = t("Restart the phone for it to take effect.", "請重新啟動手機，變更才會生效。")
    val doneNotSynced = t(
        "The modem did not confirm that it saved the files. If the change is gone after a restart, write again.",
        "數據機沒有確認檔案已存妥。重新啟動後如果變更不見了，請再寫入一次。",
    )
    fun doneKept(folder: String) = t("What was in place before is kept in $folder", "原本的覆寫檔已存到 $folder")
    fun saved(folder: String) = t("Saved to $folder", "已儲存到 $folder")

    fun step(step: Step) = when (step) {
        Step.CHECKING -> t("Reading the phone…", "正在讀取手機狀態…")
        Step.BUILDING -> t("Trying every RF card as a source. About ten seconds…", "正在比對 RF card，約需 10 秒…")
        Step.WRITING -> t("Writing, then reading back to check…", "正在寫入，並讀回核對…")
        Step.REMOVING -> t("Removing the override…", "正在移除覆寫檔…")
        Step.SAVING -> t("Saving…", "正在儲存…")
        Step.FTM_ENTERING -> t("Looking for the phone and restarting it…", "正在尋找手機並重新啟動…")
        Step.FTM_OPENING -> t("Opening the DIAG port…", "正在開啟 DIAG 埠…")
        Step.FTM_LEAVING -> t("Restarting the phone…", "正在重新啟動手機…")
    }

    fun failure(problem: Problem) = when (problem) {
        Problem.NO_PORT -> t("No DIAG port found", "找不到 DIAG 埠")
        Problem.NO_ADB -> t("adb was not found", "找不到 adb")
        Problem.NO_PHONE -> t("adb sees no phone", "adb 沒有看到手機")
        Problem.SEVERAL_PHONES -> t("More than one phone is connected", "接了不只一支手機")
        Problem.UNAUTHORIZED -> t("The phone has not allowed this computer", "手機還沒允許這台電腦偵錯")
        Problem.NO_ROOT -> t("No root through adb", "adb 拿不到 root")
        Problem.NO_DIAG_TOOL -> t("This phone has no diag_socket_log", "這支手機沒有 diag_socket_log")
        Problem.NO_ANSWER -> t("The modem did not answer", "數據機沒有回應")
        Problem.REFUSED -> t("The modem refused", "數據機拒絕了這個操作")
        Problem.NO_CARD -> t("Cannot tell which RF card is in use", "無法判斷使用中的 RF card")
        Problem.NO_FOLDER -> t("Choose the folder with the phone's RF card files", "請選擇放 RF card 檔案的資料夾")
        Problem.NO_CARD_FILES -> t("No RF card files found", "找不到 RF card 檔案")
        Problem.CARD_FILE_MISSING -> t("The file of the RF card in use is missing", "找不到使用中 RF card 的檔案")
        Problem.WRITE_UNDONE -> t("Writing failed. The files were removed again.", "寫入失敗，已把寫到一半的檔案移除。")
        Problem.WRITE_LEFT -> t("Writing failed, and some files could not be removed", "寫入失敗，而且有檔案移除不掉")
        Problem.OTHER -> t("Something went wrong", "發生錯誤")
        Problem.FTM_NO_PHONE -> t("adb does not see the phone in test mode", "adb 看不到測試模式裡的手機")
        Problem.FTM_NO_DIAG -> t("The DIAG port did not open", "DIAG 埠開不起來")
    }

    fun help(problem: Problem): String? = when (problem) {
        Problem.NO_PORT -> t(
            "The phone has to be in factory test mode, or have a USB setting that includes diag.",
            "手機要在工程測試模式，或 USB 設定含 diag。",
        ) + " " + if (windows) zadig else t("On Linux, name the /dev/ttyUSB port if a driver has taken the interface.", "Linux 上如果驅動程式已經接走這個介面，請填 /dev/ttyUSB 埠。")
        Problem.NO_ADB -> t("Install Android's platform-tools.", "請安裝 Android platform-tools。")
        Problem.NO_PHONE -> t("Check the cable and the driver, and that USB debugging is on.", "請檢查傳輸線和驅動程式，並確認手機已開啟 USB 偵錯。")
        Problem.FTM_NO_PHONE -> t(
            "Test mode can be left without adb: hold the power and volume-up keys for about ten seconds.",
            "沒有 adb 也能離開測試模式：長按電源鍵和音量上鍵約十秒。",
        )
        Problem.FTM_NO_DIAG -> (if (windows) "$zadig " else "") + t(
            "If the phone would not take the USB setting, its firmware does not allow it without root: leave test mode, and with root on the phone use the Android app.",
            "如果是手機不接受 USB 設定，表示這版韌體沒有 root 就不讓你這樣做：請離開測試模式，手機有 root 的話改用 Android App。",
        )
        Problem.SEVERAL_PHONES -> t("Leave only one connected.", "請只留一支。")
        Problem.UNAUTHORIZED -> t("Accept the USB debugging prompt on the phone.", "請在手機上允許 USB 偵錯。")
        Problem.NO_ROOT -> t(
            "Allow root for the shell in the root manager (Magisk, KernelSU, APatch).",
            "請在 root 管理 App（Magisk、KernelSU、APatch）允許 Shell 取得 root。",
        )
        Problem.NO_DIAG_TOOL -> t("Use the DIAG port instead.", "請改用 DIAG 埠。")
        Problem.CARD_FILE_MISSING, Problem.NO_CARD_FILES -> t("The files have to be those of the firmware the phone runs.", "檔案要來自手機目前的韌體。")
        Problem.WRITE_LEFT -> t("Remove the override before you restart the phone.", "重新啟動手機之前，請先移除覆寫檔。")
        else -> null
    }

    val lteCa = "LTE CA"
    val enDc = "EN-DC"
    val nrCa = "NR-CA"
    fun listCount(count: Int) = t("$count band combos", "$count 種頻段組合")
    val onlyAdded = t("Added only", "只看新增")
    val clearBands = t("Clear", "清除")
    val emptyKind = t("No combos in this category.", "沒有這類組合。")
    val noMatch = t("No combo has all of these bands.", "沒有同時包含這些頻段的組合。")
    val rangeLow = t("Below 1 GHz", "1 GHz 以下")
    val rangeMid = "1.4–2.2 GHz"
    val rangeHigh = "2.3–2.7 GHz"
    val rangeCBand = t("3.3 GHz and up", "3.3 GHz 以上")

    val startTitle = t("Add band combos to a Qualcomm phone's RF card", "替 Qualcomm 手機的 RF card 加上頻段組合")
    val startSteps = listOf(
        t("Choose how the phone is reached, on the left.", "在左邊選擇連線方式。"),
        t("Read the phone: it names the RF card in use.", "讀取手機，確認使用中的 RF card。"),
        t("Find combos: every other card of the phone is tried as a source.", "尋找組合：手機的其他卡都會拿來當來源比對。"),
        t("Write, then restart the phone yourself.", "寫入後，自己重新啟動手機。"),
    )

    val about = t("About", "關於")
    fun aboutVersion(version: String) = t("Version $version", "版本 $version")
    val aboutTested = t(
        "Tried on macOS with one phone: a OnePlus 13 with RF card 0542. The Windows and Linux builds start and find their parts, but no phone has been tried with them. Whether a network uses the added combos is up to the carrier.",
        "目前只在 macOS 搭配一支手機試過：OnePlus 13，RF card 0542。Windows 和 Linux 版確認過能啟動、找得到各個元件，但還沒接手機測過。網路會不會用到新增的組合，由電信業者決定。",
    )
    val aboutLicense = t(
        "Free software under the GNU GPL v3.0, with no warranty.",
        "自由軟體，採 GNU GPL v3.0 授權，不提供任何擔保。",
    )
    val language = t("Language", "語言")
    val languageAuto = t("System", "跟隨系統")

    companion object {
        /** [language] "" follows the system: Traditional Chinese where it is the system's, English everywhere else. */
        fun of(language: String, system: Locale = Locale.getDefault()): Words = when (language) {
            "en" -> Words(false)
            "zh-Hant" -> Words(true)
            else -> Words(system.language == "zh" && (system.script == "Hant" || (system.script.isEmpty() && system.country in setOf("TW", "HK", "MO"))))
        }
    }
}

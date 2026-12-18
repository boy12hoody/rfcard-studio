# RFCard Studio

[English](README.md)

> [!CAUTION]
> **僅限 Qualcomm（高通）晶片的手機。** 聯發科（天璣）、Samsung Exynos、Google Tensor 等其他晶片的手機無法使用。

讓已 root 的 Qualcomm 手機多出更多 LTE CA、EN-DC 和 NR-CA（5G SA）頻段組合，來源就是手機裡本來就有的 RF card。另有[電腦版](#電腦版macoswindowslinux)，手機不用 root 就開得出 DIAG 埠時也能用。

<img src="docs/screenshot.png" alt="OnePlus 13 上的 RFCard Studio：RF card 0542 有 186 組 LTE CA、238 組 EN-DC，頻段排在卡片底邊，新增的組合畫成彩色載波條" width="320">

手機的數據機韌體裡有幾十張 RF card，每種電路板配置一張，數據機會用符合硬體的那一張。中國版手機的卡，列出的頻段組合往往比國際版少很多。這個 App 會讀出全部的卡，找出你這張缺少的組合，只留下硬體走得通的，再寫到數據機會優先讀取的位置。數據機本身的檔案不會被更動，移除覆寫檔就恢復原狀。

其他卡有的組合全部拿來用，LTE CA、上行 CA、EN-DC 都一樣，不限哪個國家的頻段；四天線接不起來的頻段降成兩天線。在 OnePlus 13（RF card 0542）上，LTE CA 從 132 組變成 783 組，EN-DC 從 64 組變成 434 組。

> [!WARNING]
> 目前實際寫入過兩支手機：OnePlus 13（RF card 0542），以及刷國際版 ROM（CPH2747）的國行 OnePlus 15（卡 0305）。覆寫檔如果有問題，手機可能沒有訊號，要移除後才會恢復；沒有訊號時也能在 App 裡移除。寫入前請先讓 App 備份數據機分割區。網路會不會用到新增的組合，由電信業者決定。

## 手機

組合數是手機本身的卡做完前 → 後，用 1.4.9 和下面列的韌體產生，不含內建 5G 組合。

| 手機 | 晶片 | 實際寫入 | 卡 | LTE CA | EN-DC | NR-CA |
|---|---|---|---|---|---|---|
| OnePlus 13 | SM8750 | 有，正常使用 | 0542 | 132 → 761 | 64 → 434 | 66 → 1679 |
| OnePlus 15 | SM8850 | 國際版 ROM 有；國行 ROM 的 n41 待解 | 0305 | 139 → 1307 | 76 → 588 | 113 → 1500 |
| OnePlus 15R／Ace 6T | SM8850 | 沒有 | 還不知道 | | | |
| OnePlus 16 | SM8975 | 沒有 | 0601 | 157 → 449 | 82 → 585 | 133 → 599 |
| POCO F8 Ultra／Redmi K90 Pro Max | SM8850 | 沒有 | 1315（1.4.2） | 1378 → 2240 | 1771 → 2002 | 817 → 1411 |

### OnePlus 13

國行硬體刷國際版 ROM（CPH2653）。下面每一版都用 43 張卡離線驗證過。

- 1.1.3 以前：只找 12 組台灣用的組合（LTE CA 186、EN-DC 238），寫入後正常使用。
- 1.2.2（LTE CA 797、EN-DC 500）：網路一設定到某些組合，數據機就反覆重啟。有些路由讓兩個頻段共用同一組接收器，原廠卡從來不會這樣接。
- 1.2.4：拿掉這些路由（EN-DC 425），12/16 寫入後正常運作。
- 1.2.5：每個頻段各用一個接收 PLL，接得起來的 EN-DC 組合都建出來（500），12/16 寫入後正常運作。
- 1.3.0：加入 NR-CA（5G SA，n78C 和 n78A + n78A 搭配其他頻段）：EN-DC 64 → 509，NR-CA 66 → 1696。12/17 寫入後數據機正常回來。
- 1.4.0：可以另外從其他手機的卡片加 EN-DC 和 NR-CA 組合（只加這兩種）。用 POCO F8 Ultra／Redmi K90 Pro Max 韌體（SM8850，xiaomi.eu OS3.0.310.0）的 34 張卡：EN-DC 509 → 656，NR-CA 1696 → 2068，LTE CA 不變。12/17 寫入後數據機正常回來。
- 1.4.2：1.4.1 以前有些 EN-DC 組合，網路一設定到就會讓數據機當機：兩個頻段用到同一個發射元件，或是 n78 被指到只有另一支手機才有的接收器。1.4.2 拿掉這些組合：EN-DC 509 → 434；加上其他手機的卡片是 EN-DC 656 → 530、NR-CA 2068 → 2036。12/17 寫入後沒有再當機。
- 1.4.5：不再從其他手機的卡片加入這支手機沒有的發射功率等級：NR-CA 2036 → 2025。
- 1.4.9：路徑編號照兩個位元組讀。0542 自己的路徑只到 220，但 43 張卡裡有 26 張的路徑超過 255，它們的組合原本只用低位元組翻譯。LTE CA 和 NR-CA 的列也不再讓兩個頻段走同一個發射元件，EN-DC 原本就不會：LTE CA 783 → 761，開啟內建 5G 組合時 NR-CA 2025 → 1998。前一版有 62 列這樣的 LTE 路由，其中 10 列是 B1 + B3 + B8，B3 和 B8 在同一個元件上。12/17 數據機當機四次，訊息裡正是這三個頻段（`trm_rf_alloc.cpp:1696`，bands 0x85），很可能就是這些路由，沒有確認。

### OnePlus 15

**國際版 ROM：可用。** 國行硬體刷國際版 ROM（CPH2747，OxygenOS 16），卡 0305，12/18 用 1.4.9 寫入：LTE CA 139 → 1179，EN-DC 76 → 543，NR-CA 105 → 1220（OxygenOS 16 的 0305 跟 17 的不一樣）。在中華電信聚合 B7 + B7 + B3 + B3，原廠 0305 沒有這個組合。

**國行 ROM（PLK110）在中國移動 SA：n41 待解。**

- 1.4.4 以前開啟內建 5G 組合時，手機只連得上 n28，連不上 n41。那個版本多了兩筆 n41 + n28 組合，宣告的發射功率等級要兩顆 n41 功率放大器。
- 1.4.5 不再加入這類組合，但手機還是連不上 n41，寫入後數據機當機五次；關閉內建 5G 組合時不會。
- 1.4.8 以前每一版的路徑編號都只取低位元組。0305 有 418 條路徑、最大編號 970，所以 n41 的發射路徑 316 被寫成 60（B8 的接收路徑），n79 的接收路徑 490 被寫成 234（B3 的發射路徑），不開內建組合的版本裡有 1,093 處。對照手機硬體的檢查也是拿低位元組去查。0305 有兩條 n41 發射路徑，分在兩個發射元件上。
- 1.4.9 兩個位元組都讀。這是不是那支手機當機的原因，還沒有確認：不開內建組合的版本也有同樣寫錯的路由，卻沒有當機；當機訊息（`trm_rf_alloc.cpp:2441`，bands 0x80 0x0 0x0）只指出一個頻段，看不出是哪一個。國行 ROM 還沒試過 1.4.9。

PLK110_17.0.2.301 的 0305，61 張卡離線驗證全部通過：

| 版本 | LTE CA | EN-DC | NR-CA | 開啟內建 5G 組合 |
|---|---|---|---|---|
| 1.4.2 | 139 → 1097 | 76 → 510 | 113 → 1060 | |
| 1.4.5 | | | | EN-DC 569，NR-CA 1227 |
| 1.4.9 | 139 → 1307 | 76 → 588 | 113 → 1500 | EN-DC 631，NR-CA 1690 |

### 其他

- **OnePlus 15R／Ace 6T（PLR110）：** 20 張卡離線驗證全部通過。其中 6 張（0350、0355、0700–0703）本身沒有 EN-DC 組合，只會加 LTE CA。國行實際載入哪張卡還不知道。
- **OnePlus 16（PYB110）：** 1.1.1 起支援，10 張卡離線驗證全部通過。路由描述子改成 10 位元組的新格式，照新格式讀。國行實際載入哪張卡還不知道。
- **POCO F8 Ultra／Redmi K90 Pro Max（myron）：** 1.4.1 起支援，直接用手機自己的卡片，不用另外放檔案。1.4.0 以前找不到這支手機的卡片（放在另一個分割區），1315、1316 也加不了 EN-DC。34 張卡離線驗證全部通過（國行韌體是 33 張）。卡 1322（1.4.2）：LTE CA 374 → 641，EN-DC 155 → 385，NR-CA 348 → 694。手機實際載入哪張卡還不知道。沒有 B28／n28 子頻段選項：它的卡片本來就全部拆好了。

離線驗證的做法：用官方韌體裡的 RF card（PLK110_17.0.2.301、PLR110_16.0.10.500，數據機 MPSS.KI.1.0-02874.5 的 PYB110，OnePlus 13 則是 CPH2653，myron 是 xiaomi.eu OS3.0.310.0），每張卡輪流當成手機本身的卡，其他卡都當來源，單張和合併都跑。每份產出都通過 App 的檢查，App 產生的檔案也跟 Python 工具逐位元相同。除了 OnePlus 13 和上面那支 OnePlus 15，其他都還沒有實際寫入手機，數據機接不接受這些檔案，要上機才知道。國行卡做完的組合數，仍比同一支手機的國際版卡原廠內建的少（0542 做完 783 組，0550 原廠 1,445 組），數據機處理過這種大小的表；拿國際版卡當手機本身的卡，做完會超過所有原廠卡。

## 使用方式

需要 root（Magisk、KernelSU 或 APatch）、Qualcomm 數據機，以及 Android 12 以上。

1. 打開 App，允許 root。卡片上顯示的是數據機目前使用的內容。
2. 按「尋找組合」，這一步不會寫入任何東西。點總數切換 LTE CA、EN-DC 或 NR-CA。點頻段可篩選組合，右邊的格狀按鈕可展開所有頻段。
3. 按「寫入並重新啟動數據機」。App 會先把數據機分割區備份到 `Download/RFCardStudio`。備份內含 IMEI 和校正資料，請勿外流。

要復原：右上角設定 →「移除覆寫檔」。

**出問題時。** 寫入後數據機如果當機，提示會寫出當了幾次，以及數據機自己記下的原因。1.4.8 起，這個提示和設定最下面都有「儲存報告」，會在 `Download/RFCardStudio` 產生一個 zip，可以直接傳送。
內容有數據機當機的原因（核心記錄；OPLUS 韌體另有自己的紀錄，重新開機後還在）、手機型號和韌體版本、目前所在的頻段、已寫入的覆寫檔。不含 IMEI、電話號碼和基地台識別碼。

**國行機型的 B28 上半段（28B）。** 國行電路板上沒有 28B 專用的元件。1.4.6 起，國行一加 13 的 LTE 28B 改走 28A 自己的元件，收、發都可以。
預設只把 28B 當輔助載波，數據機也不會停在電信商的 28B 頻點上；打開「允許 28B 當主載波」，手機就能拿這些頻點當主載波。
台灣大的 9560 實測可用：12/18 手機停在 9560 上，通話、數據都正常；接著邊走邊用，在 9560 的 12 個基地臺之間換手 20 次，每一個都有數據。
基地臺的隨機接取要放在 28A 元件發得到的位置，目前看到一個基地臺（PCI 429）放得比較高，手機送出去沒有回應。
國行一加 15 的 28B 經 B20 的接收埠收訊，只當輔助載波（還沒實測）。能放進下半段（28A）的頻點都留在 28A。需要 KernelSU，也要重新啟動手機；做法見 [docs/rf-card-override.md](docs/rf-card-override.md)。

**內建 5G 組合。** 在設定開啟「內建 5G 組合」，再按「尋找組合」。選「全部合併」時，App 會先用這支手機的卡，再從 POCO F8 Ultra／Redmi K90 Pro Max 的 34 張卡補上 EN-DC 和 NR-CA 組合。LTE CA 只用這支手機的卡。1.4.5 起，另一支手機的 NR-CA 組合如果宣告了這支手機的卡片都沒有的發射功率等級，就不會加入。
POCO F8 Ultra／Redmi K90 Pro Max 本身已有這些卡，OnePlus 16 的路由格式不同，這兩款都不會顯示開關。

App 從 1.4.1 起內建組合與路由清單（`app/src/main/assets/myron-5g.txt`）。這份清單由 [`five_g_pack.py`](https://github.com/jason5545/qcom-rfcard-efs-override/blob/main/tools/five_g_pack.py)
從 xiaomi.eu OS3.0.310.0 的 RF card 整理而來，產出結果和直接使用原始卡片檔案逐位元組相同。
App 會將路由換成這支手機的路徑，並套用相同的檢查。這些組合原本用於其他硬體。
SM8850 卡片裡同一個 NR 頻段有兩個上行載波的組合（例如 n78C 上行），在 SM8750 手機上的編碼是否相同，還沒有證實。

App 有繁體中文、简体中文、日本語和 English，沒有要求任何權限，也不會連上網路。

## 電腦版（macOS、Windows、Linux）

`desktop/` 是同一個產生器，改成從電腦經傳輸線操作數據機。連線方式有兩種：

- **DIAG 埠（免 root）。** 手機自己開出 DIAG 介面時，程式直接從 USB 接上去。手機在工程測試模式（韌體還允許的話，用 `adb reboot ftm`），或 USB 設定含 `diag` 時，才會有這個介面。這種連法要另外準備 RF card 檔案：手機目前韌體的 modem 映像檔解開後的資料夾（卡片在 `image/modem_pr/mcfg/configs/mcfg_ddr/rf/`，程式會往下尋找，直接選最上層也行）。「進入工程測試模式…」按鈕會代勞第一步：先用 adb 找手機，找到就送 `adb reboot ftm`，再問你手機顯示什麼。看到黑底加一行簡體中文，就是進了測試模式，程式會讓手機把 DIAG 介面開到 USB 上並讀取手機，做完再按「離開測試模式」重新啟動。手機如果跟平常一樣開機，表示這版韌體已經不支援，要有 root 才行（用 Android App，或這裡的 adb 連線）。
- **adb（已 root 的手機）。** 透過 `adb reverse`，讓手機內建的 `/vendor/bin/diag_socket_log` 把 DIAG 埠接到電腦，卡片檔案也直接從手機讀。USB 設定不會變動。

電腦版可以尋找組合、顯示組合、寫入並讀回核對、移除覆寫檔，也能把兩個檔案存到電腦給其他工具寫入。取代或移除之前，會先把手機上原有的覆寫檔存一份到電腦。它不會重新啟動任何東西，變更要等你自己重新啟動手機才生效。B28／n28 子頻段、SM8650 的舊式卡片、數據機分割區備份，這三項只有 Android App 有。

安裝檔在 [Releases 頁面](https://github.com/jason5545/rfcard-studio/releases)，1.4.5 起跟 Android App 放在同一個版本、用同一個版本號：macOS 是 DMG（Apple Silicon，有 Developer ID 簽章並經 Apple 公證），Windows 是 MSI（x64），Linux 是 DEB（amd64），三份都內附 adb。Windows 的安裝檔沒有簽章，執行時 SmartScreen 會先擋下來，按「其他資訊」再按「仍要執行」。從原始碼執行：

```sh
./gradlew :desktop:run                      # 開啟視窗，需要 JDK 25
./gradlew :desktop:run --args="ports"       # 列出接著的 DIAG 介面、序列埠、adb 看到的手機
./gradlew :desktop:run --args="scan"        # 經 DIAG 埠讀出使用中的 RF card；已 root 的手機在前面加 --adb
./gradlew :desktop:packageDmg -PbundleAdb   # 或 packageMsi、packageDeb：打包成目前這個系統的安裝檔，內附 adb
```

自動找到的埠不對時，用 `--port` 指定：`VID:PID[:介面編號]`、序列埠（`COM5`、`/dev/ttyUSB0`，Windows 的 Qualcomm 驅動程式和 Linux 的 `option` 驅動程式會把 DIAG 介面變成序列埠），或 `tcp:主機:埠號`。

**Windows。** 用 `-PbundleAdb` 打包的安裝檔內附 adb（Google 的版本，取自 platform-tools），電腦上沒有 adb 時程式才會用它。Windows 8.1 以上不用另外裝 adb 驅動：手機的 adb 介面帶有 Microsoft 的 WINUSB 描述元時，Windows 會自己裝好，OnePlus 13 就有（從手機讀出來：相容 ID 是 `WINUSB`，另有 adb 的裝置介面 GUID）。它的 DIAG 介面沒有這個描述元，Windows 不會自動裝驅動：要走 DIAG 埠，請用 [Zadig](https://zadig.akeo.ie/) 把 WinUSB 裝到那個介面（Options 勾選 List All Devices，選 USB ID 第三格是 00 的那一項，驅動程式選 WinUSB，按 Install Driver）；程式找到介面卻開不了的時候，也會顯示這段說明。如果裝的是 Qualcomm 自己的驅動程式，介面會變成 COM 埠，填在「連接埠」。已 root 的手機走 adb 連線，兩樣都不用。

實測範圍（2026/12/18，macOS，OnePlus 13 CPH2653，韌體 16.0.10.600，RF card 0542）：

| 項目 | 結果 |
|---|---|
| 兩種連線 | 都讀得到掃描檔、現有的覆寫檔和 `/rfc/` 目錄，兩邊讀到的內容跟 Python 工具逐位元組相同 |
| 寫入 | 在 `/rfc/` 寫入一個測試檔，讀回、同步、再刪除：1,500 位元組的兩種連線都通過，60,000 位元組的（比卡片檔大）經 adb 通過。視窗還沒有把卡片的覆寫檔實際寫進手機 |
| 視窗 | 經 adb 讀到這支手機：卡 0542、43 張卡，以及 Android App 寫入的覆寫檔（LTE CA 783、EN-DC 530、NR-CA 2,035） |
| 免 root | 還沒證實：測試時是用 root 把 DIAG 介面開出來的（見下方） |
| Windows、Linux | 還沒接手機測過。Desktop workflow 會在 Windows、macOS、Linux 各打包一份並啟動打包好的程式：列得出 USB 介面和序列埠，能向 adb 查詢手機，內附的 adb 也能執行 |
| 序列埠 | 還沒測過 |

**免 root。** 測試時是用 root 把 DIAG 介面開出來的（`setprop sys.usb.config diag,adb`），之後的操作都沒用到 root。這版韌體執行 `adb reboot ftm` 後，螢幕顯示已進入 AT 電流測試，但開機模式的屬性仍是 normal，USB 也沒有出現 DIAG 介面；在那個狀態下，沒有 root 的 shell 能不能把 USB 切成 diag，還沒試過（這支手機的 adb shell 本身就是 root）。XDA 上有人回報 OnePlus 15 的新韌體已經進不了這個模式。所以沒有 root 的手機開不開得出 DIAG 介面，要看韌體。

## 運作原理

檔案格式、每條路由要通過的檢查、來源卡怎麼合併，都寫在 [docs/rf-card-override.md](docs/rf-card-override.md)（英文）。產生器是 [qcom-rfcard-efs-override](https://github.com/jason5545/qcom-rfcard-efs-override) 的 Kotlin 移植，輸出逐位元相同。

建置方式和目錄說明請看 [README.md](README.md#building)。

## 出處與授權

採用 [GNU General Public License v3.0](LICENSE)。這個專案原本是 reyzzxx 的行動網路監測 App [Efira](https://github.com/reyzzxx/efira) 的 fork，跟數據機溝通的部分就是從那裡來的。保有完整 Efira 功能的版本在標籤 [`full-efira-fork`](../../tree/full-efira-fork)。頻段數字使用 [Barlow Condensed](https://github.com/jpt/barlow) 字型（SIL Open Font License）。

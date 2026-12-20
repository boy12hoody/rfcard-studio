# RFCard Studio

[繁體中文](README.zh-TW.md)

> [!CAUTION]
> **Qualcomm phones only.** Phones with a MediaTek (Dimensity), Samsung Exynos, Google Tensor or other non-Qualcomm
> chip cannot use this app.

Gives a rooted Qualcomm phone more LTE CA, EN-DC and NR-CA (5G SA) band combos, taken from the RF cards the phone already carries. There is a [desktop app](#desktop-app-macos-windows-linux) too, which also works where a phone shows its DIAG port without root.

<img src="docs/screenshot.png" alt="RFCard Studio on a OnePlus 13: RF card 0542 with 186 LTE CA and 238 EN-DC combos, the bands as contacts along the card's edge, and the added combos as coloured carrier strips" width="320">

A phone's modem firmware holds dozens of RF cards, one per board layout, and uses the one that matches the hardware.
The China model's card often lists far fewer band combos than the international one. This app reads all of them,
finds the combos your card lacks, keeps only those your hardware has the paths for, and writes the result where the
modem looks first. The modem's own file is never touched: remove the override and everything is as it was.

It takes every combo the other cards have, LTE CA, uplink CA and EN-DC alike, wherever in the world they are used,
and lowers a band to two antennas where four do not fit. On a OnePlus 13 (card 0542) that is 132 → 783 LTE CA and
64 → 434 EN-DC combos.

> [!WARNING]
> Written to two phones so far: a OnePlus 13 with RF card 0542, and a China OnePlus 15 running the international ROM
> (CPH2747) with card 0305. A bad override can leave the phone without signal until
> you remove it, which works from the app without signal. Let the app back up the modem partitions first. Whether a
> network uses the added combos is up to the carrier.
>
> On China hardware flashed with the international ROM, do not relock the bootloader: a relocked one no longer reaches
> fastboot, and if the phone then fails to start, only EDL (9008) is left, which takes an authorised tool.

And, as threads on XDA have always opened:

```c
#include <std_disclaimer.h>
/*
 * Your warranty is now void.
 *
 * I am not responsible for bricked devices, dead SD cards,
 * thermonuclear war, or you getting fired because the alarm app failed. Please
 * do some research if you have any concerns about what this app does
 * before writing with it! YOU are choosing to make these modifications.
 */
```

## Phones

Counts are the phone's own card before → after, built by 1.4.9 from the firmware named below, without the built-in 5G combos.

| Phone | Chip | Written to a phone | Card | LTE CA | EN-DC | NR-CA |
|---|---|---|---|---|---|---|
| OnePlus 13 | SM8750 | Yes, runs normally | 0542 | 132 → 761 | 64 → 434 | 66 → 1679 |
| OnePlus 15 | SM8850 | Yes on the international ROM; China ROM: n41 open | 0305 | 139 → 1307 | 76 → 588 | 113 → 1500 |
| OnePlus 15R / Ace 6T | SM8850 | No | not known | | | |
| OnePlus 16 | SM8975 | No | 0601 | 157 → 449 | 82 → 585 | 133 → 599 |
| POCO F8 Ultra / Redmi K90 Pro Max | SM8850 | No | 1315 (1.4.2) | 1378 → 2240 | 1771 → 2002 | 817 → 1411 |

### OnePlus 13

China hardware on the international ROM (CPH2653). Every version below was checked offline on all 43 cards.

- Up to 1.1.3: twelve Taiwan combos only (186 LTE CA, 238 EN-DC). Written, ran normally.
- 1.2.2 (797 LTE CA, 500 EN-DC): the modem crash-looped whenever the network set up some of its combos. Some rows gave two bands one receiver, which no stock row does.
- 1.2.4: those rows left out (425 EN-DC). Written on 12/16, runs normally.
- 1.2.5: each band on an RX PLL of its own, so every EN-DC combo that fits is built (500). Written on 12/16, runs normally.
- 1.3.0: adds NR-CA (5G SA, n78C and n78A + n78A next to the other bands): 64 → 509 EN-DC, 66 → 1696 NR-CA. Written on 12/17, the modem came back.
- 1.4.0: can also take EN-DC and NR-CA combos, and only those, from another phone's cards. With the 34 cards of the POCO F8 Ultra / Redmi K90 Pro Max firmware (SM8850, xiaomi.eu OS3.0.310.0): 509 → 656 EN-DC, 1696 → 2068 NR-CA, LTE CA unchanged. Written on 12/17, the modem came back.
- 1.4.2: up to 1.4.1 some EN-DC combos crashed the modem when the network set them up: two bands transmitted on one device, or n78 was given a receiver only the other phone has. 1.4.2 leaves those out: 509 → 434 EN-DC; with the other phone's cards 656 → 530 EN-DC and 2068 → 2036 NR-CA. Written on 12/17, no crash since.
- 1.4.5: no transmit power class from another phone's cards that this phone's cards do not have: 2036 → 2025 NR-CA.
- 1.4.9: a path number is read as the two bytes it is. 0542's own paths end at 220, but 26 of the 43 cards have paths above 255, and their combos had been translated by the low byte alone. Two bands of an LTE CA or NR-CA row no longer transmit through one device, as in EN-DC already: 783 → 761 LTE CA, 2025 → 1998 NR-CA with the built-in 5G combos. The build before held 62 such LTE rows, ten of them B1 + B3 + B8 with B3 and B8 on one device. The modem had crashed four times on 12/17 with those three bands (`trm_rf_alloc.cpp:1696`, bands 0x85); these rows were likely why, not confirmed.

### OnePlus 15

**International ROM: works.** A China OnePlus 15 on the international ROM (CPH2747, OxygenOS 16), card 0305, written with 1.4.9 on 12/18: 139 → 1179 LTE CA, 76 → 543 EN-DC, 105 → 1220 NR-CA (OxygenOS 16's 0305 is not the same as 17's). On Chunghwa Telecom it aggregates B7 + B7 + B3 + B3, a combo 0305 does not ship with.

**China ROM (PLK110) on China Mobile SA: n41 open.**

- Up to 1.4.4, with the built-in 5G combos on, the phone connected on n28 only, not on n41. That build held two more n41 + n28 combos whose transmit power class takes two n41 power amplifiers.
- 1.4.5 leaves such combos out. The phone still would not connect on n41, and its modem crashed five times after the write; with the built-in 5G combos off it did not.
- Every build up to 1.4.8 took only the low byte of a path number. 0305 has 418 paths up to 970, so n41's transmit path 316 was written as 60 (B8's receive path) and n79's receive path 490 as 234 (B3's transmit path): 1,093 such places in the build without the built-in combos. The checks against the phone's hardware looked up the low byte too. 0305 has two n41 transmit paths, on two transmit devices.
- 1.4.9 reads both bytes. Whether this is what crashed that phone is not confirmed: the build without the built-in combos had the same wrong rows and did not crash, and the crash message (`trm_rf_alloc.cpp:2441`, bands 0x80 0x0 0x0) names one band without saying which. 1.4.9 has not been tried on the China ROM yet.
- 1.4.10: on China hardware with a China SIM in it, with the built-in 5G combos on, the app offers a test when the modem crashes by itself after a write (and from the settings at any time). With the person's consent it writes a baseline without the combos in question, adds them back by halves, restarts the modem twice for each batch and watches for a crash and for each SIM coming back to its band, then keeps what showed nothing wrong and saves a record that can be sent. Of the 233 combos the built-in ones gave 0305 on 1.4.9, 230 are of bands its own cards combine too, in 64 groups by their bands, and they bring 43 band groups those cards do not have; which of them the modem crashed on is not found, and this is how the app asks the phone. Not run on a phone with a China SIM yet.

0305 on PLK110_17.0.2.301, all 61 cards checked offline:

| Version | LTE CA | EN-DC | NR-CA | With the built-in 5G combos |
|---|---|---|---|---|
| 1.4.2 | 139 → 1097 | 76 → 510 | 113 → 1060 | |
| 1.4.5 | | | | 569 EN-DC, 1227 NR-CA |
| 1.4.9 | 139 → 1307 | 76 → 588 | 113 → 1500 | 631 EN-DC, 1690 NR-CA |
| 1.4.10 | | | | the same; the test starts from 591 EN-DC, 1500 NR-CA |

### Others

- **OnePlus 15R / Ace 6T (PLR110):** all 20 cards checked offline. Six (0350, 0355, 0700–0703) have no EN-DC combos of their own and get LTE CA only. Which card the China model loads is not known yet.
- **OnePlus 16 (PYB110):** supported from 1.1.1, all 10 cards checked offline. Its route descriptors have a new 10-byte layout, read on their own terms. Which card the China model loads is not known yet.
- **POCO F8 Ultra / Redmi K90 Pro Max (myron):** supported from 1.4.1 with the phone's own cards, no files to add. Up to 1.4.0 the app did not find them (they are in a partition of their own) and could not add EN-DC to 1315 and 1316. All 34 cards checked offline (33 in the China firmware). Card 1322 on 1.4.2: 374 → 641 LTE CA, 155 → 385 EN-DC, 348 → 694 NR-CA. Which card a phone loads is not known yet. No B28 / n28 sub-band option: all its cards split those bands already.

Checked offline means: with the RF cards from the official firmware (PLK110_17.0.2.301, PLR110_16.0.10.500, and PYB110
with modem MPSS.KI.1.0-02874.5; the OnePlus 13's from CPH2653; myron's from xiaomi.eu OS3.0.310.0), each card in turn as the phone's own and every other card as a source, alone and
merged. Every build passes the app's checks, and the app's files are byte for byte those of the Python tools. Apart
from the OnePlus 13 and the OnePlus 15 above, nothing was written to a phone, so whether the modem there takes the files
is not known yet. The China cards end up with fewer
combos than the same phone's international cards ship with (0542: 783 against 1,445 on 0550), so the modem has
handled tables that size before; an international card as the phone's own ends up above any stock card.

## Using it

You need root (Magisk, KernelSU or APatch), a Qualcomm modem and Android 12 or later.

1. Open the app and allow it root. The card shows what the modem uses now.
2. Tap **Find combos**. Nothing is written yet. Tap a total to switch between LTE CA, EN-DC and NR-CA. Tap bands to filter the list, or use the grid button to see all bands.
3. Tap **Write and restart the modem**. A backup of the modem partitions goes to `Download/RFCardStudio` first. Keep
   it private: it holds the IMEI and the radio calibration.

To go back: settings (top right) → **Remove the override**.

**When something goes wrong.** If the modem crashes after a write, the notice says how often and why, in the modem's own
words. From 1.4.8 **Save a report**, on that notice and at the end of settings, puts a zip in `Download/RFCardStudio` that can
be sent as it is: why the modem crashed (the kernel's log, and on OPLUS firmware its own record, which outlasts a restart),
the phone's model and firmware, the bands it is on, and the override in place. No IMEI, phone number or cell identity.

**B28's upper half (28B) on China models.** China boards have no 28B part of their own. From 1.4.6 the China OnePlus 13
runs LTE's 28B through 28A's own part, receiving and transmitting. By default 28B is a secondary carrier and the modem
keeps off the operator's 28B channels; with **Allow 28B as the main carrier** on, the phone uses them as its main carrier
too. On Taiwan Mobile's 9560 this works: on 12/18 the phone stayed on it with voice and data, then on the move changed
cells 20 times among 12 cells on 9560 with data going through on every one. A cell has to put its random access where
28A's part transmits; one cell seen so far (PCI 429) puts it higher and does not answer. That has only come up
with B28 locked alone, which is a lab test rather than daily use (some 10-20 Mbps). In daily use, 12/18 to 12/20,
with the switch on and no band locked, the main carrier was B1, B3 or 5G SA, and 9560 was paired with it as a secondary
at normal signal strength and quality. The China OnePlus 15 receives
28B through band 20's port and uses it as a secondary carrier only (not measured). Channels that fit in the lower half
(28A) stay there. It needs KernelSU and a restart of the phone; see [docs/rf-card-override.md](docs/rf-card-override.md).
From 1.4.11 this is not offered where KernelSU was loaded after the phone started (a temporary root) or the bootloader is
locked: the calibration module has to run while the phone starts. A module installed before can still be removed.

**Built-in 5G combos.** Turn on **Built-in 5G combos** in settings and tap **Find combos**. The **All** build uses
the phone’s own cards first, then adds EN-DC and NR-CA combos from the 34 cards of the POCO F8 Ultra / Redmi K90 Pro Max.
LTE CA uses the phone’s own cards only. From 1.4.5 an NR-CA combo of the other phone is left out when it states a
transmit power class none of this phone’s cards has. The switch is hidden on the source phone itself and on the OnePlus 16, which
uses a different route format.

**Testing the built-in 5G combos (1.4.10).** On China hardware with a China SIM in it (an operator code that begins
with 460), a modem that crashes by itself after a write with the built-in combos brings up an offer to find the
combos behind it; **Test the built-in 5G combos** in settings asks for the same. Nothing runs without consent, and the
offer says at length what the test does and costs. The test:

1. writes a baseline: the build with only those built-in combos whose bands the phone's own cards do not combine, made
   of band groups those cards have, so nothing the phone's own cards give is changed (3 of 233 on the China OnePlus
   15's 0305, 27 of 415 on the China OnePlus 13's 0542), and restarts the modem twice. If the modem crashes by itself
   on it, or no SIM registers, there is no baseline: nothing is tried and what was in place before goes back;
2. gives the rest back by halves, in groups by their bands (64 on 0305, 88 on 0542). For each batch the modem is
   restarted twice and watched for a crash nobody asked for and for each SIM coming back to the technology and NR band
   it was on. A batch that passes stays; one that fails is split; a group that fails by itself is left out. A trial that
   could not be watched decides nothing and is tried once more;
3. tries each group it left out again by itself, to tell a group that never runs from two that do not go together;
4. leaves the build of what passed, and saves a record: `report.txt`, `experiment.json` and a README that says how to
   read them. The app asks whether to send it; it uploads nothing.

With nothing wrong that is four restarts, about five minutes; one bad group among 64 takes some fifteen trials. Each
restart is about a minute without signal on both SIMs. What the test left out stays out of later builds while the China
SIM is in. A result means that nothing wrong was seen at that place on that network: the app cannot see whether the
network used a combo, and a crash that needs a particular cell does not show at home.

Run once, on 12/19, on a China OnePlus 13 (card 0542, Taiwan SIMs, taken for a China SIM by a switch that is not in the
release): the baseline and then all 88 groups passed in four restarts of 80 s each, and the build left in place was byte
for byte the one from before the test. The halving, the check of a group by itself and going on after a break have run
against a simulated phone only.

Since 1.4.1 the app includes a list of combos and routes (`app/src/main/assets/myron-5g.txt`) extracted from xiaomi.eu
OS3.0.310.0 with [`five_g_pack.py`](https://github.com/jason5545/qcom-rfcard-efs-override/blob/main/tools/five_g_pack.py).
The output matches builds from the original cards byte for byte. The app translates the routes to the phone’s paths and
checks them like any other card’s, though they were designed for different hardware. Two uplink carriers in one NR band (n78C uplink, say) from an SM8850 card are
not confirmed to be encoded the same way on an SM8750 phone.

The app is in English, 繁體中文, 简体中文 and 日本語, and has no permissions: it never goes online.

## How it works

[docs/rf-card-override.md](docs/rf-card-override.md) describes the files, the checks every route passes, and how the
source cards are merged. The generator is a Kotlin port of
[qcom-rfcard-efs-override](https://github.com/jason5545/qcom-rfcard-efs-override), byte for byte the same output.

| Path | Contents |
|---|---|
| [`core/…/rfcard`](core/src/main/kotlin/im/hiroki/rfcardstudio/rfcard) | Reading RF cards and building the override; the Android app and the desktop app share it |
| [`app/…/modem`](app/src/main/java/im/hiroki/rfcardstudio/modem) | Android: root, the modem's file system, backup, restart |
| [`app/…/ui`](app/src/main/java/im/hiroki/rfcardstudio/ui) | Android: the interface (Jetpack Compose) |
| [`helper`](helper) | Android: the root helper in C. It can write only `/rfc/NNNN_0_res.dat` and `_0_cmn.dat` |
| [`desktop/…/diag`](desktop/src/main/kotlin/im/hiroki/rfcardstudio/diag) | Desktop: DIAG over USB, a serial port or adb, and the modem's file system over it |
| [`desktop/…/desktop`](desktop/src/main/kotlin/im/hiroki/rfcardstudio/desktop) | Desktop: the window (Compose Multiplatform) and a command line |

## Desktop app (macOS, Windows, Linux)

`desktop/` is the same generator with the modem at the other end of a cable. It reaches the modem in one of two ways:

- **DIAG port, no root.** The phone shows its DIAG interface by itself and the program claims it over USB. A phone
  shows it in factory test mode (`adb reboot ftm`, where the firmware still allows it) or with a USB setting that
  includes `diag`. The RF card files then come from a folder: the unpacked modem image of the firmware the phone
  runs (`image/modem_pr/mcfg/configs/mcfg_ddr/rf/`; the folder is searched, so the image's top folder will do).
  «Enter factory test mode…» does the first for you: it looks for a phone with adb, restarts it with `adb reboot ftm`
  and asks what the phone shows. A dark screen with a line of Simplified Chinese is the test mode: the program then
  has the phone put its DIAG interface on USB and reads it, and «Leave test mode» restarts it when you are done. A
  phone that comes up as always has firmware that no longer does this, and needs root (the Android app, or the adb
  way here).
- **adb, rooted phone.** The phone's own `/vendor/bin/diag_socket_log` connects the DIAG port to the computer through
  `adb reverse`, and the card files are read off the phone. The USB setting stays as it is.

It finds combos, shows them, writes the pair and reads it back, removes it again, and saves the pair as files for
another tool. Before it replaces or removes a pair it copies the one in place to the computer. It restarts nothing:
a change takes effect when you restart the phone. It does not do the B28 / n28 sub-bands, SM8650's older cards or
the partition backup; those are the Android app's.

The packages are on the [releases page](https://github.com/jason5545/rfcard-studio/releases), from 1.4.5 in the same
release as the Android app and under its version number (1.4.10 and 1.4.11 changed nothing in this program and have the Android app
alone: the packages of 1.4.9 are the latest): a DMG for macOS (Apple Silicon, signed with a Developer ID and notarized by Apple), an MSI for
Windows (x64) and a DEB for Linux (amd64). Each carries adb. The Windows package is not signed: SmartScreen asks
before it runs the installer («More info», then «Run anyway»). From the source:

```sh
./gradlew :desktop:run                      # the window; needs JDK 25
./gradlew :desktop:run --args="ports"       # what is plugged in: DIAG interfaces, serial ports, adb's phones
./gradlew :desktop:run --args="scan"        # the RF card in use, over the DIAG port; --adb before it for a rooted phone
./gradlew :desktop:packageDmg -PbundleAdb   # or packageMsi, packageDeb: a package for the system it runs on, with adb inside
```

`--port` names a port other than the one found: `VID:PID[:interface]`, a serial port (`COM5`, `/dev/ttyUSB0`:
what Qualcomm's Windows driver and Linux's `option` driver make of the DIAG interface) or `tcp:HOST:PORT`.

**Windows.** A package built with `-PbundleAdb` carries adb (Google's build, out of platform-tools), which the program
uses where the computer has none of its own. adb needs no driver on Windows 8.1 and later for a phone whose adb
interface carries Microsoft's WINUSB descriptor; the OnePlus 13's does (read off the phone: compatible ID `WINUSB`
and adb's device interface GUID). Its DIAG interface carries none, so Windows gives that no driver by itself: for
the DIAG port, put WinUSB on that interface with [Zadig](https://zadig.akeo.ie/) (Options › List All Devices, the
phone's entry whose USB ID ends in 00, WinUSB, Install Driver); the program says so when it finds the interface and
cannot open it. With Qualcomm's own driver instead, the interface is a COM port to name under Port. A rooted phone
through adb needs neither.

What was tried (2026-12-18, macOS, OnePlus 13 CPH2653 on 16.0.10.600, RF card 0542):

| | |
|---|---|
| Both ways to the modem | Read the scan, the pair in place and `/rfc/`; the two ways give the same bytes as the Python tools |
| Writing | A probe file under `/rfc/` written, read back, synced and removed again: 1,500 bytes both ways, and 60,000 bytes (more than a card file) through adb. The window has not written a card's pair to a phone yet |
| The window | Read this phone through adb: card 0542, 43 cards, and the pair the Android app wrote (783 LTE CA, 530 EN-DC, 2,035 NR-CA) |
| Without root | Not shown: the DIAG interface was switched on with root for the test (below) |
| Windows, Linux | No phone was tried there. The Desktop workflow builds the package on Windows, macOS and Linux and starts what it built: the program lists the USB interfaces and serial ports, asks adb for its phones and runs the adb that came with it |
| Serial ports | Not tried |

**Without root.** The DIAG interface was switched on with root for the test (`setprop sys.usb.config diag,adb`); from there on nothing used root. On this firmware `adb reboot ftm` brought up a screen saying the AT current test had been entered, yet the boot mode still read normal and USB showed no DIAG interface; whether a shell without root can switch it on there was not tried (this phone's shell is root). People report that newer OnePlus 15 firmware no longer enters the mode at all. So whether a phone without root can show its DIAG interface depends on its firmware.

## Building

JDK 21 (JDK 25 for the desktop app), the Android SDK with platform 37, and the NDK.

```bash
./gradlew assembleDebug       # app/build/outputs/apk/debug/
./gradlew test testDebugUnitTest   # core, desktop and the app; RFCARD_FIXTURES=<folder> adds the tests against real cards
tools/verify-cards.sh PLR110  # every RF card of a firmware as the phone's own, plus a Python sample; see the script
cd helper && cc -I test/host -DNO_LIBDIAG -o /tmp/helper_test test/helper_test.c && /tmp/helper_test
```

## Credits and licence

[GNU General Public License v3.0](LICENSE). This began as a fork of [Efira](https://github.com/reyzzxx/efira) by
reyzzxx, a mobile network monitor; the part that talks to the modem comes from there. The fork with all of Efira is at
the tag [`full-efira-fork`](../../tree/full-efira-fork). Band numbers are set in
[Barlow Condensed](https://github.com/jpt/barlow) (SIL Open Font License).

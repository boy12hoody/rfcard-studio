# RFCard Studio

[繁體中文](README.zh-TW.md)

> [!CAUTION]
> **Qualcomm phones only.** Phones with a MediaTek (Dimensity), Samsung Exynos, Google Tensor or other non-Qualcomm
> chip cannot use this app.

Gives a rooted Qualcomm phone more LTE CA, EN-DC and NR-CA (5G SA) band combos, taken from the RF cards the phone already carries.

<img src="docs/screenshot.png" alt="RFCard Studio on a OnePlus 13: RF card 0542 with 186 LTE CA and 238 EN-DC combos, the bands as contacts along the card's edge, and the added combos as coloured carrier strips" width="320">

A phone's modem firmware holds dozens of RF cards, one per board layout, and uses the one that matches the hardware.
The China model's card often lists far fewer band combos than the international one. This app reads all of them,
finds the combos your card lacks, keeps only those your hardware has the paths for, and writes the result where the
modem looks first. The modem's own file is never touched: remove the override and everything is as it was.

It takes every combo the other cards have, LTE CA, uplink CA and EN-DC alike, wherever in the world they are used,
and lowers a band to two antennas where four do not fit. On a OnePlus 13 (card 0542) that is 132 → 783 LTE CA and
64 → 434 EN-DC combos.

> [!WARNING]
> Written to one phone only: a OnePlus 13 with RF card 0542. A bad override can leave the phone without signal until
> you remove it, which works from the app without signal. Let the app back up the modem partitions first. Whether a
> network uses the added combos is up to the carrier.

## Phones

| Phone | Chip | Status |
|---|---|---|
| OnePlus 13 | SM8750 | Card 0542: 132 → 783 LTE CA, 64 → 500 EN-DC, checked offline, all 43 cards. Up to 1.1.3 the app looked for twelve Taiwan combos only; that build (186 LTE CA, 238 EN-DC) was written and ran on the phone. The 1.2.2 build (797 LTE CA, 500 EN-DC) crash-looped the modem whenever the network set up some of its combos: some of its rows gave two bands one receiver, which no stock row does. 1.2.4 leaves those rows out (425 EN-DC); its build was written on 12/16 and runs normally. 1.2.5 builds the EN-DC combos it can with each band on an RX PLL of its own (500); written on 12/16, runs normally. 1.3.0 adds NR-CA (5G SA, n78C and n78A + n78A next to the other bands): 64 → 509 EN-DC, 66 → 1696 NR-CA, checked offline on all 43 cards; written on 12/17, the modem came back. 1.4.0 can also take EN-DC and NR-CA combos, and only those, from another phone's cards: with the 34 cards of the POCO F8 Ultra / Redmi K90 Pro Max firmware (SM8850, xiaomi.eu OS3.0.310.0), 509 → 656 EN-DC and 1696 → 2068 NR-CA, LTE CA unchanged; checked offline on all 43 cards, written on 12/17, the modem came back. Up to 1.4.1 some EN-DC combos crashed the modem when the network set them up: two bands transmitted on one device, or n78 was given a receiver only the other phone has. 1.4.2 leaves those out: 509 → 434 EN-DC, with the other phone's cards 656 → 530 and 2068 → 2036 NR-CA; checked offline on all 43 cards, written on 12/17, no crash since |
| OnePlus 15 (PLK110) | SM8850 | Checked offline, all 61 cards. China card 0305: 139 → 1097 LTE CA, 76 → 510 EN-DC, 113 → 1060 NR-CA (1.4.2) |
| OnePlus 15R / Ace 6T (PLR110) | SM8850 | Checked offline, all 20 cards. Six (0350, 0355, 0700–0703) have no EN-DC combos of their own and get LTE CA only. Which card the China model loads is not known yet |
| OnePlus 16 (PYB110) | SM8975 | Supported from 1.1.1. Checked offline, all 10 cards. Its route descriptors have a new 10-byte layout, read on their own terms. Card 0601: 157 → 427 LTE CA, 82 → 545 EN-DC, 133 → 587 NR-CA (1.3.0). Which card the China model loads is not known yet |
| POCO F8 Ultra / Redmi K90 Pro Max (myron) | SM8850 | Supported from 1.4.1, with the phone's own cards: no files to add. Up to 1.4.0 the app did not find them (they are in a partition of their own) and could not add EN-DC to 1315 and 1316. Checked offline, all 34 cards (33 in the China firmware). Card 1315: 1378 → 2240 LTE CA, 1771 → 2002 EN-DC, 817 → 1411 NR-CA; card 1322: 374 → 641, 155 → 385, 348 → 694 (1.4.2). Which card a phone loads is not known yet. No B28 / n28 sub-band option: all its cards split those bands already |

Checked offline means: with the RF cards from the official firmware (PLK110_17.0.2.301, PLR110_16.0.10.500, and PYB110
with modem MPSS.KI.1.0-02874.5; the OnePlus 13's from CPH2653; myron's from xiaomi.eu OS3.0.310.0), each card in turn as the phone's own and every other card as a source, alone and
merged. Every build passes the app's checks, and the app's files are byte for byte those of the Python tools. Nothing
was written to a phone, so whether the modem there takes the files is not known yet. The China cards end up with fewer
combos than the same phone's international cards ship with (0542: 783 against 1,445 on 0550), so the modem has
handled tables that size before; an international card as the phone's own ends up above any stock card.

## Using it

You need root (Magisk, KernelSU or APatch), a Qualcomm modem and Android 12 or later.

1. Open the app and allow it root. The card shows what the modem uses now.
2. Tap **Find combos**. Nothing is written yet. Tap a total to switch between LTE CA, EN-DC and NR-CA. Tap bands to filter the list, or use the grid button to see all bands.
3. Tap **Write and restart the modem**. A backup of the modem partitions goes to `Download/RFCardStudio` first. Keep
   it private: it holds the IMEI and the radio calibration.

To go back: settings (top right) → **Remove the override**.

**B28's upper half (28B) on China models.** On the China OnePlus 13 it receives but cannot transmit, so the app offers it as a
secondary carrier only, and tells the modem not to settle on the operator's channels there. From 1.4.4 the main antenna
receives 28B too, through band 20's port (measured on the China OnePlus 13; the China OnePlus 15 gets the same, untested), and
channels that fit in the lower half (28A) stay there. It needs KernelSU and a restart of the phone; see [docs/rf-card-override.md](docs/rf-card-override.md).

**Built-in 5G combos.** Turn on **Built-in 5G combos** in settings and tap **Find combos**. The **All** build uses
the phone’s own cards first, then adds EN-DC and NR-CA combos from the 34 cards of the POCO F8 Ultra / Redmi K90 Pro Max.
LTE CA uses the phone’s own cards only. The switch is hidden on the source phone itself and on the OnePlus 16, which
uses a different route format.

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
| [`app/…/rfcard`](app/src/main/java/im/hiroki/rfcardstudio/rfcard) | Reading RF cards and building the override |
| [`app/…/modem`](app/src/main/java/im/hiroki/rfcardstudio/modem) | Root, the modem's file system, backup, restart |
| [`app/…/ui`](app/src/main/java/im/hiroki/rfcardstudio/ui) | The interface (Jetpack Compose) |
| [`helper`](helper) | The root helper in C. It can write only `/rfc/NNNN_0_res.dat` and `_0_cmn.dat` |

## Building

JDK 21, the Android SDK with platform 37, and the NDK.

```bash
./gradlew assembleDebug       # app/build/outputs/apk/debug/
./gradlew testDebugUnitTest   # RFCARD_FIXTURES=<folder> adds the tests against real cards
tools/verify-cards.sh PLR110  # every RF card of a firmware as the phone's own, plus a Python sample; see the script
cd helper && cc -I test/host -DNO_LIBDIAG -o /tmp/helper_test test/helper_test.c && /tmp/helper_test
```

## Credits and licence

[GNU General Public License v3.0](LICENSE). This began as a fork of [Efira](https://github.com/reyzzxx/efira) by
reyzzxx, a mobile network monitor; the part that talks to the modem comes from there. The fork with all of Efira is at
the tag [`full-efira-fork`](../../tree/full-efira-fork). Band numbers are set in
[Barlow Condensed](https://github.com/jpt/barlow) (SIL Open Font License).

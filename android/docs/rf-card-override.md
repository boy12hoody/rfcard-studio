# RF card override

Info → EFS → RF card (Qualcomm, root) makes the modem read an RF card from EFS instead of from its firmware, so a
phone can advertise LTE CA combos its own card leaves out. No computer is needed: the app reads the phone's RF cards,
builds the file and writes it.

The generator (`modem/qc/rfcard/`) is a Kotlin port of
[`jason5545/qcom-rfcard-efs-override`](https://github.com/jason5545/qcom-rfcard-efs-override) (GPL-3.0): its
`tools/res_twca_routes.py` and the helpers it uses. Everything below was measured on one phone; its
`docs/findings.md` has the details.

## How to use it

1. Give the app root in the root manager (Magisk, KernelSU, SukiSU…).
2. Open **Info**. On the modem pages the floating bar may be hidden: tap an empty part of the screen to show it,
   then tap Info (the fourth button).
3. Tap **EFS** in the top row, then **RF card** at the end of the second row. It shows the card in use and whether
   `/rfc/<card>_0_res.dat` and `_0_cmn.dat` are there.
4. Tap **Build**. The app reads every RF card in the modem partition and tries each as donor, which takes about
   ten seconds on a OnePlus 13. Nothing is written yet. Each donor shows how many of the phone's RF front-end
   devices it shares (`0552 · 19/21`); tap one to see its result.
5. Tap the lock in the title bar (**Unlock editing**) and take the partition backup it offers (**Back up first**).
   Keep a copy of the zip off the phone.
6. First write the **stock pair** and tap **Restart the modem** in the row that appears. If both SIMs come back,
   the phone accepts the override. Then **Write modified** and restart the modem again.
7. To go back, **Remove override** and restart the modem.

If the modem comes up without signal after a write, use step 7. The modem still answers in that state, so the
files can be removed from the app.

## What the modem reads

The modem picks an RF card (the board's RF layout: `0542` on a OnePlus 13) from the RF front-end devices it finds at
boot; `/rfc/rffe_scan/rffe_scan.dat` names it in its header. The cards ship as `rf_config_XXXX_0_0.mbn` in the modem
partition (`/vendor/firmware_mnt/image/modem_pr/mcfg/configs/mcfg_ddr/rf/` on the OnePlus 13; elsewhere the app
searches `/vendor/firmware_mnt`). Each MBN is ELF32 with an MCFG segment holding two Large-EFS items:

- `/rfc/XXXX_0_res.dat`: the LTE CA combos (RRC table), the route tables and the route descriptors;
- `/rfc/XXXX_0_cmn.dat`: common data, among it the RFFE device list.

Neither is in EFS by default. When **both** are, the modem reads them instead of the MBN's. One alone is ignored.

## The file format: one byte

| | Layout |
|---|---|
| Inside the MBN item | `07` `<meta:1>` `<raw_size:u32 LE>` `<zlib stream>` |
| What the EFS loader reads | `07` `<raw_size:u32 LE>` `<zlib stream>` |

Byte 1 is a per-card metadata byte the EFS loader never reads. Copied as it is, the loader takes bytes 1–4 as the
size, fails to parse the protobuf, and the modem comes up with no RF at all. The app drops that byte
(`RfCardMbn.toEfs`). The stock pair keeps its zlib stream untouched; the modified res is compressed again with zlib
level 6, which reproduces the stock streams byte for byte.

## What a build adds

The res is a schema-less protobuf: field 7 holds the 50-byte LTE combo records, field 5 the route tables
(fields 36/38/40/42/44 for combos of 1–5 band components), field 6 the route descriptors and mappings. A combo the
modem has no route for is never advertised, so adding a combo means adding its route too.

For each target combo, every variant of it in the donor card (UL on another component, other antennas) is matched to
the donor's route row by the components' band, UL presence, DL MIMO and UL/DL bandwidth. Each variant must match
**exactly one** row; a target the donor lacks, a variant with no row or with more than one, rejects the whole build
and the view says why. The donor's descriptors are copied as they are: the new routes are the donor card's routes.
The base card's records, rows and other fields are kept, in order; only appended to.

**UL CA.** A variant with UL on two bands has no row with that exact signature: in the donor's rows only one
component has direction code 2 (the UL path); the other keeps code 0 but carries a UL bandwidth, and the donor keeps
one such row for each UL band that can take the UL path. With «Include UL CA» on (the default), such a variant takes
all of those rows, and only when they are the clean set: each matching row has exactly one code-2 component, on a UL
band, and together they cover each UL band once. Anything else still rejects the build. Off, a target with UL CA
variants is rejected as before. On card 0550, 180 of its 184 UL CA records have exactly this shape (the other 4 put
UL twice on one band and are not taken). The stock China card 0542 has no UL CA record at all, so these are the
first UL CA routes in it.

The default targets are the six Taiwan combos the override was first built with (`8A-7A-7A-3A-3A`,
`7A-7A-3A-3A-1A`, `41C-28A-3A`, `41C-3A-1A`, `7A-3C-1A`, `8A-3C-1A`) and six B28 combos (`28A-7A-3A`,
`28A-7A-1A`, `28A-3A-1A`, `28A-7A`, `28A-3A`, `28A-1A`): card 0542 has no LTE CA with B28 at all, while FET and
TWM sites often carry B28 with B7, B3 or B1. On the OnePlus 13 with donor 0552 that is 132 → 184 LTE combos,
14 of them UL CA.

## Picking the donor

Only cards that route every variant of every target uniquely qualify. A donor's routes are laid out for the donor's
own RF front end, so among those the app prefers the card whose front end is closest to this phone's. It compares
the RFFE device list in each card's cmn with the devices the modem found on the RFFE buses
(`/rfc/rffe_scan/rffe_scan.dat`), as `tools/rffe_parse.py` of the Python repo does: a device matches exactly when
type, bus, maker, product, revision, default and assigned USID all agree. The order:

1. most devices matching exactly (the view shows it per card: "0552 · 19/21", matches of the devices the modem found);
2. fewest maker/product ids the phone has and the card lacks;
3. fewest route descriptors added, 4. fewest route mappings added, 5. the lowest card number.

When the scan cannot be read, the RFFE steps are left out and the view says why.

On the OnePlus 13 (card 0542, 43 cards), 8 cards route the six targets uniquely: 0550, 0551, 0552, 0681, 0682, 0850,
0851, 0852. 0552 comes first (19 of 21 devices exact; 0550 and 0551 have 18, 068x at most 11, 085x 8). Card 0542
with donor 0550 goes from 132 to 153 LTE CA combos, byte for byte the file the Python tool makes and the one tried on
the phone. The build with 0552 has not been tried on the phone yet.

## Flow

1. Unlock editing (the lock in the title bar). The warning offers a backup of the modem partitions first.
2. **Write stock pair**: the card's own res and cmn, only without the metadata byte. Restart the modem. If the phone
   keeps its signal, it takes the EFS override.
3. **Build**, check the summary (LTE combos before → after, descriptors, mappings, route rows added, each target's
   variants), then **Write modified**: the built res with the stock cmn. Restart the modem.

Both files are always written together and read back byte for byte; a failed write or a mismatch removes what was
written. The restart row checks first whether the kernel restarts the modem alone; where it doesn't, it says why and
the phone has to be restarted instead.

## Going back

**Remove override** deletes both files, then restart the modem: it reads its MBN again. The editor also keeps what
was there before each write under Changed. A wrong file leaves the modem up but without signal; removing the
override and restarting the modem brings it back.

## Limits

- Tried on one phone and one card only: OnePlus 13 (SM8750, OxygenOS 16.0.10.600), card 0542, donor 0550 (not yet
  0552, the donor the app now picks first there). Other phones, firmware builds and cards may behave differently.
- The phone only advertises the new combos. Whether the network actually schedules them has not been checked.
- The donor's front end differs slightly from the base card's; the route matching is a structural inference, and the
  meaning of the rest of each descriptor has not been confirmed.
- NR CA and EN-DC are left as they are.

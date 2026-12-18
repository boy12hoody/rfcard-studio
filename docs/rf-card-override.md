# RF card override

How RFCard Studio makes the modem read an RF card from its file system (EFS) instead of from its firmware, so a phone
can advertise LTE CA and EN-DC combos its own card leaves out.

The generator (`core/src/main/kotlin/im/hiroki/rfcardstudio/rfcard/`) is a Kotlin port of
[`jason5545/qcom-rfcard-efs-override`](https://github.com/jason5545/qcom-rfcard-efs-override) (GPL-3.0): its
`tools/res_twca_routes.py`, `tools/res_endc.py` and the helpers they use. Everything below was measured on one phone;
that repo's `docs/findings.md` has the details.

## What the modem reads

The modem picks an RF card (the board's RF layout: `0542` on a OnePlus 13) from the RF front-end devices it finds at
boot; `/rfc/rffe_scan/rffe_scan.dat` names it in its header. The cards ship as `rf_config_XXXX_0_0.mbn` in the modem
partition (`/vendor/firmware_mnt/image/modem_pr/mcfg/configs/mcfg_ddr/rf/` on the OnePlus 13). The POCO F8 Ultra / Redmi K90 Pro
Max has the same folder in a partition of its own, `modemfirmware`, mounted on `/vendor/modem_firmware`. Where neither has
it, the app searches both mounts. Each MBN is ELF32 with an MCFG segment holding two Large-EFS items:

- `/rfc/XXXX_0_res.dat`: the LTE CA combos (RRC table), the route tables and the route descriptors;
- `/rfc/XXXX_0_cmn.dat`: common data, among it the RFFE device list.

Neither is in EFS by default. When **both** are, the modem reads them instead of the MBN's. One alone is ignored.

SM8850 and SM8975 cards (OnePlus 15, 15R and 16, POCO F8 Ultra) also hold `/rfc/device_lut/` and `/rfc/device_settings/` files: which
settings go with which RF part. The app leaves them alone. The modem loads the MBN with an override in place as well, and
its code for these files reads the MBN's when EFS has none (findings.md, «The other files in SM8850 and SM8975
cards»); that has not been seen on such a phone yet.

The OnePlus 16 (SM8975) names its cards with a version, `rf_config_0601_0_0_0170.mbn`, and ships three of them twice:
0650, 0651 and 0660 as `_0170` and `_0173`. Both versions carry the same `/rfc/0650_0_res.dat`. In PYB110's firmware
one of each pair is a stub without a single combo or route (the modem's `mcfg_hw/rfs_config` folders list board
numbers 173–180 for another product, which suggests the stubs belong to boards that use other cards). The app takes
the version with the most LTE CA combos as the card (`RfCardPhone.pickVersion`). Which version the modem loads where
both are complete has not been seen; this firmware has no such pair.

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

For each combo of the donor card, every variant of it (UL on another component, other antennas) is matched to
the donor's route row by the components' band, UL presence, DL MIMO and UL/DL bandwidth, and must match **exactly
one**. The route descriptor is copied; the RF resource behind it (field 5.31, the card's own path numbers) is not: it
is translated to the phone card's own resources. A variant is left out, and listed with why, when its row is not
unique, when a path has no counterpart on the phone card, when two bands would share a path, an LNA input or a
receiver, or when it pairs mid/high-band paths the phone card never routes together. The rest is built. The UL QAM index in a record is
the card's own numbering too (0542 and 0850 write 1 and 3 where 055x and 068x write 2 and 5), so a donor record takes
the phone card's. The base card's records, rows and other fields are kept; new rows go in where they sort.

**Fewer antennas where needed** (on by default). A variant the phone card cannot route at four antennas is tried with the fewest
mid/high bands at two. This is how B7 combos fit card 0542.

**EN-DC combos** (on by default). Also adds the donor's EN-DC combos, of every band, translated and checked the same
way. The modem matches an EN-DC record to its route row by the descriptors, so where the phone card already has a
row for them (some cards route a combo they have no record for), the new record takes that row instead of a second
one. Where the phone card has two rows for the same descriptors (they differ in byte 11 only, and no stock record
uses such a pair), the record is left out instead. A phone card with no EN-DC combos of its own gets none, and a donor whose EN-DC step fails a check gives none;
the LTE CA combos go in either way, and the settings say which EN-DC was left out.

**UL CA.** A variant with UL on two bands has no row with that exact signature: in the donor's rows only one
component has direction code 2 (the UL path); the other keeps code 0 but carries a UL bandwidth, and the donor keeps
one such row for each UL band that can take the UL path. With «Uplink CA» on (the default), such a variant takes
all of those rows, and only when they are the clean set: each matching row has exactly one code-2 component, on a UL
band, and together they cover each UL band once. Any other UL CA variant is left out, and all of them are with the
switch off. On card 0550, 180 of its 184 UL CA records have exactly this shape (the other 4 put
UL twice on one band and are not taken). The stock China card 0542 has no UL CA record at all, so these are the
first UL CA routes in it.

**Which combos.** Every LTE CA combo of the donor cards with one to five components, and every EN-DC combo, whatever
the bands and wherever they are used: there is no list to edit. Class A, C, D and E components are read (one to four
contiguous carriers; the donors route class D and E on 60 and 80 MHz descriptors). Class B, two carriers apart in one
band, is left out: the donors route it sometimes as class C, sometimes as two class A carriers, and often neither.
Where a combo matches several of the donor's rows that differ only in byte 11 of their descriptors (01 and 02), all of
them go in, as the donor has them. What goes in is decided by the phone card's paths, as
above, not by a list. The Python tool does the same with `--targets all`. Up to 1.1.3 the app looked for twelve
combos only, and EN-DC of the Taiwan bands (LTE 1/3/7/8/28/38/41, NR 1/3/28/78): the six Taiwan combos the override
was first built with (`8A-7A-7A-3A-3A`, `7A-7A-3A-3A-1A`, `41C-28A-3A`, `41C-3A-1A`, `7A-3C-1A`, `8A-3C-1A`) and six
B28 combos (`28A-7A-3A`, `28A-7A-1A`, `28A-3A-1A`, `28A-7A`, `28A-3A`, `28A-1A`).

## Picking the donor

Every card that gives at least one variant qualifies. Single donors are listed in this order:

1. most LTE variants built;
2. most RFFE devices matching exactly (shown in the settings for a single card), comparing the RFFE device list in
   each card's cmn with the devices the modem found on the RFFE buses (`/rfc/rffe_scan/rffe_scan.dat`), as
   `tools/rffe_parse.py` of the Python repo does (a device matches exactly when type, bus, maker, product, revision,
   default and assigned USID all agree);
3. fewest maker/product ids the phone has and the card lacks;
4. fewest route descriptors added, 5. fewest route mappings added, 6. the lowest card number.

What a card adds comes before how close its front end is: every route is translated to the phone card's own
resources and checked against its cmn anyway. The other way round, the closest front end won even when it added
next to nothing. On the OnePlus 15 (card 0305) card 0307 matches 17 of 0305's 21 devices but builds one variant;
0857 matches 10 and builds 51.

**All** merges them in that order. It starts with the first card and takes from the others, in turn, only the
variants still missing. Each donor is checked against the phone card as shipped, never against what an
earlier donor added, so it holds nothing a single donor would not have been allowed. Where two donors route the same
descriptors, the first one's row stays.

With every switch on, on the OnePlus 13 (card 0542: 132 LTE, 64 EN-DC):

| Donor | LTE CA | EN-DC |
|---|---|---|
| 0850 alone | 578 | 287 |
| All (36 of the 42 other cards, 0850 first) | 783 | 500 (434 from 1.4.2) |
| All, twelve combos and Taiwan EN-DC | 184 | 223 |

Up to 1.2.3 a build could give two bands one receiver (below); the twelve-combo build that ran on the phone up to
1.1.3 had 186 / 238, and the 1.2.2 build with every combo (797 / 500) crash-looped the modem. 1.2.4 left those rows
out (783 / 425, 0850 alone 578 / 222, twelve combos 184 / 199); 1.2.5 builds the EN-DC ones it can on PLLs of their
own (below). The 500 EN-DC rows of 1.2.5 are not those of 1.2.2: none of them puts two bands on one PLL.

Python builds the same files from the same donors in the same order; a test checks the merged one.

### Receivers

The first two of a resource's 18 values say which receive devices and RX PLLs it holds, one hex digit each, 0xF
none. A digit d of v[0] is a pair of rfm devices, 2(d − 3) and 2(d − 3) + 1 (the low digit takes RX0/RX1, the high
one RX2/RX3); a digit p of v[1] is the RX PLL that tunes that pair, p − 3, and it is always 3 + (d − 3) / 2. So
there are three PLLs: devices 0–3 on PLL 0, 4–7 on PLL 1 and 8–11 on PLL 2. B3 4RX on 0542 is `67, 51` (0x43,
0x33: devices 0–3 on PLL 0); a 2RX resource `243, 243` (0xF3, 0xF3: devices 0/1 on PLL 0). TRM and RF traces on the
OnePlus 13 (stock card 2026-12-15, the 1.2.4 build 2026-12-16) print those devices and PLLs for each resource; the
firmware itself calls the route tables a PLL selection table (qcom-rfcard-efs-override findings.md, «What the
receivers are»).

One PLL is one oscillator, so it tunes one band: no stock row of the 137 cards of SM8750, SM8850 and SM8975 puts two
bands on one (96,125 LTE CA, 63,189 EN-DC and 58,530 NR-CA rows; an NR band spanning contiguous carriers reads 5.65 /
5.66, and an earlier count that read 5.61 for it found 199 EN-DC "exceptions" that are not there). With three PLLs a
row holds three bands at most, the most any stock row has. The sig_paths do not show it: on 0542 B1 2RX [148, 19]
and B41 2RX [153, 93] are both on PLL 0, on paths that never meet.

Up to 1.2.3 the check looked at paths and LNA inputs only, and lowering a band to two antennas took any of the phone
card's 2RX resources. The 1.2.2 build for 0542 had 69 LTE CA and 101 EN-DC rows with two bands on one PLL, and on the
phone the modem crash-looped (2026-12-16): nine times in three minutes with `trm_rf_alloc.cpp:1696: RF alloc
returned FALSE for bands: 0x20000 0x40000000 0x4` (B3 and two bits above band 32 that are not decoded), then once with
`rf_nr5g_scout_cfg.c:1287: … slot … already taken (rfm_dev 12)` and once with `… bands: 0x0 0x100 0x5` (B1 + B3 + B41,
bit n − 1 for band n; the build had B1 4RX `67, 51` with B41 2RX `243, 243`, both PLL 0). 1.2.4 refused those rows;
the tests check every row of every build for it.

1.2.5: an EN-DC route copied from another card keeps that card's PLLs, which on the phone card can put two bands on
one. Instead of leaving such a row out, each band may now take any of the phone card's own resources of its band,
receive count and transmit count, the first combination that passes every check. 0542 with every combo: 425 → 500
EN-DC. 7A-7A-8A+n78A with UL on B8 comes out as B8 [63, 64] + TX 66 on PLL 0, n78 on PLL 1 and B7 [55, 58] on
PLL 2; the 1.2.2 row for it had B8 and B7 both on PLL 2.

## Writing

The root helper (`helper/`) sends DIAG command packets to the modem, through the vendor's `libdiag.so` or, where that
gives no client, straight over QRTR. It can read files under `/rfc/` and write or delete only `/rfc/NNNN_0_res.dat` and
`/rfc/NNNN_0_cmn.dat`; everything else in the modem's file system is out of its reach.

1. The modem partitions (modemst1, modemst2, fsg, fsc) are copied to a zip in `Download/RFCardStudio`, if asked.
2. Both files are written together and read back byte for byte. A failed write or a mismatch removes them again.
3. The file system is synced to flash.
4. The modem is restarted by a deliberate DIAG error, where the kernel says it restarts the modem alone; elsewhere the
   phone has to be restarted. The radio then goes off and on once, so the modem searches for LTE again.

The **original contents** can be written as an override too: a first test that the phone accepts one.

## Going back

**Remove the override** deletes both files and restarts the modem, which then reads its own card again. A wrong file
leaves the modem up but without signal, and the modem still answers in that state, so this works without signal.

## Limits

- Tried on one phone and one card only: OnePlus 13 (SM8750, OxygenOS 16.0.10.600), card 0542, with the files from donor
  0850 and from all donors merged (2026-12-16), both without trouble. Other phones, firmware builds and cards may
  behave differently.
- Checked offline with `tools/verify-cards.sh`, without writing anything: OnePlus 15 (PLK110_17.0.2.301, SM8850,
  61 cards, 3,721 builds) and OnePlus 15R / Ace 6T (PLR110_16.0.10.500, SM8850, 20 cards, 400 builds), each card in
  turn as the phone's own, every other card as a donor, alone and merged. Every build passes the checks, and for every
  base the merged and best single build equal the Python tools' byte for byte.
- OnePlus 16 (SM8975, PYB110, modem `MPSS.KI.1.0-02874.5`), checked offline the same way: 10 cards, 97 builds, every
  one passes, and all of them that the Python tools rebuild (27) are byte for byte the same. See «The OnePlus 16
  layout» below. Not written to a phone: whether its modem reads an EFS override the way the SM8750 one does is not
  known.
- The phone only advertises the new combos. Whether the network actually schedules them has not been checked.
- The donor's front end differs from the base card's; the route matching is a structural inference, and the meaning of
  the rest of each descriptor has not been confirmed.
- NR CA is left as it is, and so are EN-DC combos with contiguous NR carriers.

## The OnePlus 16 layout

SM8975 keeps the RES and cmn of the earlier cards, field for field, except in two places. Both were read off the stock
cards, and `RfCardDescriptorTest` holds them to it: with the fields below, 93–100 % of each card's stock LTE CA records
and 79–100 % of its EN-DC records find a route row of their own, the rates the 12-byte cards of the OnePlus 15R reach
(92–100 % and 80–100 %; the rest are records such as class C whose row is two class A carriers). Read with the wrong
layout, none would.

- **Route descriptors are 10 bytes** (`RfDescriptor`). Band and direction stay in bytes 0–1. Byte 2 has the RX layers in
  its low nibble (2 or 4) with 0x10 on the UL component; UL and DL bandwidth move to bytes 4–5 and 6–7; byte 8 is the
  technology (2 LTE, 7 NR) shifted left by 5 with the UL class below it; byte 9 the DL class. Contiguous NR carriers
  have 0x80 in byte 2 and 2 in the low bits of byte 3; there is no 5.66. The tables the app builds (36–44 for LTE CA,
  100–106 for EN-DC) never use the extra direction bit and high code bits that tables 190–252 do.
- **cmn path chains** are field 42 instead of 44 (43 / 44 became 41 / 42). The RFFE device table is unchanged.

The RRC side (50-byte LTE records, NR band groups, EN-DC references and properties) is as before. A build never mixes
the two layouts: a donor whose descriptors are not the phone card's size is refused.

## SM8650: the older card layout (offline only)

The OnePlus 12 (SM8650, PJD110) has no `rf_config_XXXX_0_0.mbn` and no `/rfc/` DATs. Its 34 cards are ELF32 Hexagon
shared objects, `modem_pr/so/<hwid>_<x>_<y>.mbn` (511_0_0 is the Chinese card), which the modem asks the phone's
TFTP server for as `/readonly/firmware/image/modem_pr/so/%lu_%lx_%lx.mbn`. `RfCardLegacy` (a port of
qcom-rfcard-efs-override `tools/legacy_lte_ca.py`) reads the 50-byte LTE CA records and the 12-byte `bg_infos` route
descriptors through the dynamic symbol table, adds the donor records whose every component finds a descriptor the
card can express (Lower MIMO tries 2RX first), appends the new arrays after the last segment's BSS, repoints the
descriptor, the count and both symbols, and rebuilds the MBN v7 SHA-384 hash table. The OPLUS signature is kept as it
was, so the hashes no longer match what it signs.

On such a phone the app lists these cards, takes the one the RF scan names (or asks), builds from every other card,
checks the result (it parses again; arrays, hashes, every untouched byte, layout past the BSS, symbols, descriptors)
and saves it with a report to `Android/data/im.hiroki.rfcardstudio/files/legacy/`. It writes nothing to the phone:
the helper only reaches `/rfc/` in the modem's EFS, these files live on a read-only partition, and whether the modem
loads a changed, re-hashed file over TFTP has not been tried.

Checked offline with `tools/verify-cards.sh` on PJD110_11.F.57_2570_202608111410: 34 cards, 1,156 builds, no failure;
every card rebuilds byte for byte unchanged. `tools/verify/legacy_parity.py` rebuilds every accepted single-donor
build with `legacy_lte_ca.py merge --all-missing --lower-mimo`: 93 of 444 are byte for byte the same and the other
351 are refused by the Python tool, which raises on a class B, 8-antenna component (EU donors) where the app skips that
record. The targeted build of 511 from 516 (7A-3A-1A, 28A-3A; 84 → 93 LTE CA, bg_infos 205 → 206) is the Python tool's
byte for byte (`RfCardLegacyTest`).

## One transmit device for each band, and only the phone's receivers (1.4.2)

Two kinds of EN-DC row that the checks above let through crashed the OnePlus 13's modem each time Chunghwa Telecom added
n78 to them (traced on 2026-12-17, five crashes of five):

- **7A-7A-3A-3A + n78A with B3 as PCell:** B3 transmitted on path 46 and n78 on 141, both on transmit device 12
  (`rf_nr5g_scout_cfg.c:1287`, slot already taken). The device can be read from the cmn: a transmit path's chain names an
  envelope tracker, and the tracker's output number is the device (0: 12, 1: 13 on 0542). Two bands with UL must not share
  one, unless the phone card's own rows pair those same paths. 0542 has no such row; on other cards some 6 % of the rows
  with two ULs do.
- **8A-7A-3A-3A + n78A:** n78 came from the other phone's card with receivers on a fourth PLL (`A9 / 66`). The OnePlus 13
  has three (`rfdevice_trx_path_alloc.cpp:3945`). A row may use only receivers the phone card's own resources name.

A row that breaks either rule is tried again with the card's own resources, as above, and left out if none fits. 0542: 509 →
434 EN-DC, with the other phone's cards 656 → 530. Of the 656, 148 broke a rule; none of them is a combo the card shipped with.

After a restart the app now waits until the modem has stayed up for 16 s. If it crashed by itself meanwhile, the app says how
often and why, from the kernel's log.

## B28's upper half on China hardware: a secondary carrier only (1.4.2)

On the China OnePlus 13 (card 0542 with 0543's split), B28's upper half receives on one antenna and cannot transmit: 86
random accesses on Taiwan Mobile's 9560 had no answer, and the phone showed signal bars without service. The same channel
carries data as a secondary carrier under B1 or B3, and the lower half (28A) does both as before (measured 2026-12-17; qcom-rfcard-efs-override `docs/findings.md`).

So on China hardware (by `ro.boot.prjname`) the sub-band switch is replaced by «Use 28B as a secondary carrier
only». It builds the same split, and writes the automatically selected channels to the modem's
`/nv/item_files/modem/lte/rrc/efs/blacklist_freq_list` and `..._Subscription01` (32-bit EARFCNs, no header; read when the
modem starts). Cell selection then passes over them; secondary carriers are not affected.

- Both SIM slots get one list: no operator can be transmitted to there, so nothing has to be redone when a SIM changes.
- The list combines existing upper-half entries from both slots with 9560 for a Taiwanese SIM. Without a known or existing channel, the app blocks enabling 28B. There is no manual entry.
- The list is written before the calibration module is installed, because the module also takes the 28A-only limit out, and
  is taken out when the module is removed, when the limit comes back.
- Entries for other channels in those files are kept.
- From 1.4.4 the split is fitted to a board without a 28B part, in the cmn only (`RfCardSubband.without28bPart`, the same
  files as `res_subband.py --keep-28a --b20-port`):
  - **What fits in 28A stays there.** The donor's table moves a carrier to 28B as soon as it fits there, which took Far
    EasTone's 9435 (778-783 MHz) off the parts that receive and transmit it. Now it is on 28A, as without the split. By the
    tables; not measured on the air. All China models.
  - **28B receives through B20's port** (filter 791-821 MHz, the same amplifier and switch). Measured on the China OnePlus
    13 on 2026-12-17, 9560 (783-803 MHz) as a secondary carrier, old and new twice in turn: the main antenna went from -132 /
    -134 dBm to -101 / -102, level with the other one, and 9560 carried about 153 bits per resource block where it had 80.
    Whole downloads averaged 63 and 68 Mbps with the runs overlapping. It still cannot transmit. The China OnePlus 15's cards
    (0301-0305) wire B20 and 28B the same way and get it too, not measured. The Ace 6T's have no B20.
- From 1.4.6 the China OnePlus 13 has LTE's 28B on 28A's own part instead, receiving and transmitting, as the card has
  it without the split (`RfCardSubband.UpperPort.LOWER`, `res_subband.py --keep-28a --28a-port`): paths 218 and 220 take
  the chains of 73 and 77, three bytes of the cmn. 28A's own paths, and with them 9310 and 9435, do not change.
  - Receiving, measured on 2026-12-18 at one place with 9560 as the cell camped on, one run each: -116.6 dBm on the main
    antenna and -115.8 on the other through 28A's part, -118.5 and -116.4 through B20's port. So 28A's part passes 793 MHz.
  - Transmitting: 28A's part passes 703-733 MHz, the lowest quarter of 9560's uplink (728-748 MHz). The cell there had its
    random access on resource blocks 83-88 (744-745 MHz) and answered none of 189 preambles; another cell has it on blocks
    5-10 (730 MHz), not tried yet. 28B stays a secondary carrier only, and the channel list is as before.
  - The China OnePlus 15 keeps B20's port: its 28A part was not measured.
- From 1.4.6 «Allow 28B as the main carrier» takes the channels out of both slots' lists and restarts the modem, and
  puts them back when switched off. It is for trying a cell: with it on, the phone may camp on 9560 and have no service.
  Writing a pair with it on writes no list either.
- Only the OnePlus 13 was measured. The other China models in `PhoneHardware` are treated alike, untested.
- Not tested: idle reselection and a handover ordered by the network to a listed channel.

# RF card override

How RFCard Studio makes the modem read an RF card from its file system (EFS) instead of from its firmware, so a phone
can advertise LTE CA and EN-DC combos its own card leaves out.

The generator (`app/src/main/java/im/hiroki/rfcardstudio/rfcard/`) is a Kotlin port of
[`jason5545/qcom-rfcard-efs-override`](https://github.com/jason5545/qcom-rfcard-efs-override) (GPL-3.0): its
`tools/res_twca_routes.py`, `tools/res_endc.py` and the helpers they use. Everything below was measured on one phone;
that repo's `docs/findings.md` has the details.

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
the donor's route row by the components' band, UL presence, DL MIMO and UL/DL bandwidth, and must match **exactly
one**. The route descriptor is copied; the RF resource behind it (field 5.31, the card's own path numbers) is not: it
is translated to the phone card's own resources. A variant is left out, and listed with why, when its row is not
unique, when a path has no counterpart on the phone card, when two bands would share a path or an LNA input, or when
it pairs mid/high-band paths the phone card never routes together. The rest is built. The UL QAM index in a record is
the card's own numbering too (0542 and 0850 write 1 and 3 where 055x and 068x write 2 and 5), so a donor record takes
the phone card's. The base card's records, rows and other fields are kept; new rows go in where they sort.

**Fewer antennas where needed** (on by default). A variant the phone card cannot route at four antennas is tried with the fewest
mid/high bands at two. This is how B7 combos fit card 0542.

**EN-DC combos** (on by default). Also adds the donor's EN-DC combos of the Taiwan bands, translated and checked the
same way. The modem matches an EN-DC record to its route row by the descriptors, so where the phone card already has a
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

The default targets are the six Taiwan combos the override was first built with (`8A-7A-7A-3A-3A`,
`7A-7A-3A-3A-1A`, `41C-28A-3A`, `41C-3A-1A`, `7A-3C-1A`, `8A-3C-1A`) and six B28 combos (`28A-7A-3A`,
`28A-7A-1A`, `28A-3A-1A`, `28A-7A`, `28A-3A`, `28A-1A`): card 0542 has no LTE CA with B28 at all, while FET and
TWM sites often carry B28 with B7, B3 or B1.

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

With the default targets and switches on the OnePlus 13 (card 0542: 132 LTE, 64 EN-DC):

| Donor | LTE CA | EN-DC |
|---|---|---|
| 0550, 0551, 0552 | 160 | 191 |
| 0850 | 172 | 157 |
| All (0850, then 0852, 0552, 0682, 0680) | 186 | 238 |

The merged file holds everything in the 0850 one, with the same routes; a test checks that.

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
- OnePlus 16 (SM8975, `MPSS.KI.1.0`) is not supported: its route descriptors are 10 bytes instead of 12, and its card
  files carry a version (`rf_config_0601_0_0_0170.mbn`), some cards in two.
- The phone only advertises the new combos. Whether the network actually schedules them has not been checked.
- The donor's front end differs from the base card's; the route matching is a structural inference, and the meaning of
  the rest of each descriptor has not been confirmed.
- NR CA is left as it is, and so are EN-DC combos with contiguous NR carriers.

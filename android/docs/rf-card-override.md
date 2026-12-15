# RF card override

Info → EFS → RF card (Qualcomm, root) makes the modem read an RF card from EFS instead of from its firmware, so a
phone can advertise LTE CA combos its own card leaves out. No computer is needed: the app reads the phone's RF cards,
builds the file and writes it.

The generator (`modem/qc/rfcard/`) is a Kotlin port of
[`jason5545/qcom-rfcard-efs-override`](https://github.com/jason5545/qcom-rfcard-efs-override) (GPL-3.0): its
`tools/res_twca_routes.py` and the helpers it uses. Everything below was measured on one phone; its
`docs/findings.md` has the details.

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

The default targets are six Taiwan combos: `8A-7A-7A-3A-3A`, `7A-7A-3A-3A-1A`, `41C-28A-3A`, `41C-3A-1A`,
`7A-3C-1A`, `8A-3C-1A`. The donor is picked among the phone's other cards: one that routes every variant uniquely and
adds the fewest descriptors (ties: the lowest card number). On the OnePlus 13, card 0542 with donor 0550 goes from 132
to 153 LTE CA combos, byte for byte the file the Python tool makes.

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

- Tried on one phone and one card only: OnePlus 13 (SM8750, OxygenOS 16.0.10.600), card 0542, donor 0550. Other
  phones, firmware builds and cards may behave differently.
- The phone only advertises the new combos. Whether the network actually schedules them has not been checked.
- The donor's front end differs slightly from the base card's; the route matching is a structural inference, and the
  meaning of the rest of each descriptor has not been confirmed.
- NR CA and EN-DC are left as they are.

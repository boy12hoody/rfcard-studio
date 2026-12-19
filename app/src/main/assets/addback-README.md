# RFCard Studio: test of the built-in 5G combos

This archive is the record of one test that RFCard Studio ran on one phone, at the request of the person who owns
it. It was saved on the phone and sent by that person; the app uploads nothing by itself.

- `report.txt`: the same record for reading, with the phone's state and the modem's crash history.
- `experiment.json`: the record as data (format 1, below).
- `XXXX_0_res.dat`, `XXXX_0_cmn.dat`: the RF card override in place when the archive was saved, as it is in the
  modem's file system (`/rfc/`).

It holds no phone number, no IMEI or other device identifier, and no cell identity. Of the networks it holds the
SIMs' operator codes (MCC and MNC), the technology and bands each SIM's data was registered on, and the role and
bandwidth of the carriers Android showed.

## What is being tested

RFCard Studio (https://github.com/jason5545/rfcard-studio, GPL-3.0) writes an override of a Qualcomm phone's RF
card: the combos (LTE CA, EN-DC, NR-CA) the phone's own card lacks, taken from the phone's other cards. Its
"built-in 5G combos" add EN-DC and NR-CA combos from another phone's cards (POCO F8 Ultra / Redmi K90 Pro Max),
with the routes translated to the phone's own RF paths.

On China-market hardware with a China SIM, a OnePlus 15 (card 0305) on China Mobile SA crashed in
`trm_rf_alloc.cpp` («RF alloc returned FALSE for bands: 0x80 0x0 0x0») with those combos written and not without
them. Nothing read from the cards tells which combo it is. So the app finds out on the phone:

1. **Groups.** The build with `fiveGNewBandsOnly` takes from the other phone's cards only combos of bands the phone's
   own cards do not combine, made of band groups those cards have; it changes nothing the phone's own cards give.
   What the full build holds beyond it falls into groups by band set (`n28+n41`, `b3+n41`): `header.groups`.
2. **Baseline.** The build with none of the groups is written and the modem restarted twice. If the modem crashes
   by itself, or no SIM registers, or the two restarts register differently, there is no baseline: nothing is
   tried, and what was in place before the test is written back (`restore`).
3. **Trials by halves.** All groups are given back at once. A build that passes is kept; a batch that fails is
   split in two; a group that fails by itself is left out. Each trial is one `steps` entry.
4. **Alone.** A group left out is tried again by itself on the baseline (at most four of them): `step` `alone`.
5. **Final.** The build of what passed is left in place; unless it was the last one watched, it is written and
   watched once more (`final`).

## How a trial is judged

After each write the app restarts the modem (a crash it injects itself, which is not counted) and watches: the
kernel log for a modem crash nobody asked for, and Android's telephony state for what each SIM's data registers on.

- `PASSED`: no crash in two restarts, and each SIM back on the technology it was on at the baseline (and, for NR,
  the same bands). **This means only that nothing wrong was seen at that place, on that network, in those minutes.**
  The network need not have configured any of the combos tried.
- `FAILED`, cause `CRASH`: the modem crashed by itself.
- `FAILED`, cause `REGISTRATION`: twice a SIM did not come back to the baseline, and the build without the batch,
  written again right after, did.
- `INCONCLUSIVE`: the modem could not be watched, the registration could not be read, or the build without the
  batch did not come back to the baseline either (the conditions changed). The same build is tried once more; a
  second inconclusive trial in a row, or the fourth of the test, ends it. An inconclusive trial decides nothing.

## Fields of experiment.json

- `format`: 1.
- `header`: `app` (version, commit, source), `phone` (hardware model, firmware, baseband, chip; no identifier),
  `sim_operators`, `card`, `switches`, `pack`, `donors` (the phone's own cards in the order they were merged),
  `builds` (SHA-256 of the card's own res, of what was in place before, of the full build and of the baseline),
  `groups` (`bands`, `endc` and `nrca` record counts, `names`), `began`.
- `steps`: in the order they were done. `number`, `time` (UTC), `step` (`baseline`, `batch`, `alone`, `final`,
  `restore`), `kept` (the groups in the build besides the batch), `batch`, `applied` (every group the build gave
  back; `null` for `restore`), `sha256` (of the res written), `restarts` (one entry a restart: `crashes`, the reasons of
  crashes nobody asked for; `serving`; `carriers`; `problem`; `seconds`), `verdict`, `basis` (why, in words).
- `result`: `reason` (`completed`, or why it stopped), `verified` (the build left in place was watched running as the
  last thing done), `baseline`, `kept`, `out` (`group`, `cause`, `with`: what was kept when it failed; `alone`: how it did
  by itself), `undecided`, `trials`, `ended`. `null` while a test has not ended.

## What it cannot tell

- **A group in `out` failed together with the groups in its `with`.** That is all that was seen. With `alone`
  `FAILED` it also failed by itself on the baseline; with `alone` `PASSED` it ran by itself, so it and something in
  `with` do not go together, and which of them is at fault is not known. The order of the trials decides which of two
  such groups is left out.
- A crash that needs a particular cell, band or traffic to show does not show in a test at one place. A OnePlus 13
  ran the same override for hours at home and crashed on the way to work, on one operator's B1 cells.
- Android does not say which bands are aggregated (these phones report band 0 for every carrier), so whether a combo
  was in use during a trial is not known.
- A registration that differs from the baseline may be the network's choice. The re-check of the kept build tells
  the two apart only as far as one more restart can.

## Reproducing a build offline

The same builds come out of https://github.com/jason5545/qcom-rfcard-efs-override, byte for byte, from the firmware's
RF card files (`modem_pr/mcfg/configs/mcfg_ddr/rf/rf_config_XXXX_0_0.mbn`):

    python3 tools/res_twca_routes.py rf_config_<card>_0_0.mbn <donors in header.donors order> \
        --output-dir out --targets all --ul-ca --lower-mimo --endc --nrca \
        --endc-nrca-donor data/myron-5g.txt --donor-new-bands-only --donor-whole-bands <applied groups>

with the switches as `header.switches` has them. `efs_sha256` in `out/summary.json` is the step's `sha256` unless the
sub-bands were on, which change the res afterwards.

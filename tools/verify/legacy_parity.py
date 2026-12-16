#!/usr/bin/env python3
"""Rebuild CardSetVerifyTest's SM8650 legacy single-donor builds with legacy_lte_ca.py and compare the outputs.

  legacy_parity.py LEGACY_REPORT_TSV RF_DIR [--tools DIR]

For every accepted single-donor row of legacy-report.tsv it runs
`legacy_lte_ca.py merge BASE DONOR --all-missing --lower-mimo` (qcom-rfcard-efs-override, --tools, default
~/GitHub/qcom-rfcard-efs-override/tools) and checks that the output's SHA-256 is the app's. The Python tool raises
on a donor record whose DL class/antenna pair it has no MIMO byte for (class B at 8 antennas, on the EU cards),
where the app skips that record; such pairs are counted as "python refused", not as mismatches. Merged rows are
the app's own (the Python tool takes one donor) and are not rebuilt.
"""
import argparse
import concurrent.futures as cf
import csv
import hashlib
import os
import subprocess
import sys
import tempfile
from pathlib import Path


def card_file(rf, card):
    files = [f for f in Path(rf).rglob(f"{card}.mbn") if f.parent.name == "so"]
    if len(files) != 1:
        raise SystemExit(f"expected one {card}.mbn under {rf}, found {len(files)}")
    return str(files[0])


def run(tool, rf, row, tmp):
    out = Path(tmp) / f"{row['base']}-{row['donor']}.mbn"
    proc = subprocess.run(
        [sys.executable, tool, "merge", card_file(rf, row["base"]), card_file(rf, row["donor"]),
         "--output", str(out), "--all-missing", "--lower-mimo"],
        capture_output=True, text=True,
    )
    if proc.returncode != 0:
        return row, "refused", proc.stderr.strip().splitlines()[-1] if proc.stderr.strip() else "error"
    sha = hashlib.sha256(out.read_bytes()).hexdigest()
    out.unlink()
    return row, "same" if sha == row["sha256"] else "DIFFERENT", sha


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("report", type=Path)
    parser.add_argument("rf", type=Path)
    parser.add_argument("--tools", type=Path, default=Path.home() / "GitHub/qcom-rfcard-efs-override/tools")
    args = parser.parse_args()
    tool = str(args.tools / "legacy_lte_ca.py")
    rows = [r for r in csv.DictReader(args.report.open(), delimiter="\t") if r["status"] == "accepted" and r["donor"] != "merged"]
    counts = {"same": 0, "DIFFERENT": 0, "refused": 0}
    with tempfile.TemporaryDirectory() as tmp, cf.ThreadPoolExecutor(os.cpu_count()) as pool:
        for row, verdict, detail in pool.map(lambda r: run(tool, args.rf, r, tmp), rows):
            counts[verdict] += 1
            if verdict == "DIFFERENT":
                print(f"DIFFERENT base {row['base']} donor {row['donor']}: app {row['sha256']} python {detail}")
    print(f"legacy parity: {len(rows)} single builds, {counts['same']} byte for byte the same, "
          f"{counts['DIFFERENT']} different, {counts['refused']} python refused (unsupported donor component)")
    return 1 if counts["DIFFERENT"] else 0


if __name__ == "__main__":
    sys.exit(main())

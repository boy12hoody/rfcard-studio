#!/usr/bin/env python3
"""Rebuild a sample of CardSetVerifyTest's builds with the Python tools and compare the EFS files.

  python_parity.py REPORT_TSV RF_DIR [--tools DIR] [--bases N | --bases 0305,0350 | --bases all] [--singles]

For each chosen base it rebuilds the merged build (in the order the report gives) and the best single donor's build
with res_twca_routes.py (qcom-rfcard-efs-override, --tools, default ~/GitHub/qcom-rfcard-efs-override/tools) and
checks that the EFS SHA-256 matches the app's. --bases N (default 6) takes N bases spread from the smallest to the
largest card; --singles adds every accepted single donor of those bases. Python builds of the big cards take minutes,
which is why this is a sample and the app's own check (CardSetVerifyTest) covers every pair.
"""
import argparse
import concurrent.futures as cf
import csv
import json
import os
import subprocess
import sys
import tempfile
from pathlib import Path

# The app's build: every combo the donors have, LTE CA, EN-DC and NR-CA alike (RfCardGenerator targets = null).
TARGETS = ["all"]
FLAGS = ["--ul-ca", "--lower-mimo", "--endc", "--nrca"]


def card_file(rf, card):
    """The card's MBN below rf. Of several versions (SM8975: rf_config_0650_0_0_0170.mbn and _0173.mbn) the one with
    the most LTE combos, then the highest version, as the app picks it (RfCardPhone.pickVersion)."""
    files = sorted(Path(rf).rglob(f"rf_config_{card}_0_0*.mbn"))
    if len(files) == 1:
        return str(files[0])
    def combos(f):
        try:
            return len(read_card(f)["records"])
        except Exception:
            return -1
    return str(max(files, key=lambda f: (combos(f), f.name)))


def python_build(tools, rf, base, donors, work, more=(), more_dir=None, new_only=False, whole=()):
    out = Path(work) / (f"{base}-{'-'.join(donors) if len(donors) < 4 else f'merged{len(donors)}'}{'-more' if more else ''}"
                        f"{'-new' if new_only else ''}{'-some' if whole else ''}")
    path = lambda c: card_file(rf, c)
    cmd = [sys.executable, str(Path(tools) / "res_twca_routes.py"), path(base), *map(path, donors),
           "--output-dir", str(out), "--targets", *TARGETS, *FLAGS]
    if more:
        cmd += ["--endc-nrca-donor", *([more_dir] if os.path.isfile(more_dir) else (card_file(more_dir, c) for c in more))]
        if new_only:
            cmd.append("--donor-new-bands-only")
        if whole:
            cmd += ["--donor-whole-bands", *whole]
    r = subprocess.run(cmd, capture_output=True, text=True)
    summary = out / "summary.json"
    if r.returncode or not summary.is_file():
        return None, (r.stderr.strip().splitlines() or [f"exit {r.returncode}"])[-1]
    return json.loads(summary.read_text())["efs_sha256"], None


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("report")
    ap.add_argument("rf")
    ap.add_argument("--tools", default=str(Path.home() / "GitHub/qcom-rfcard-efs-override/tools"))
    ap.add_argument("--bases", default="6")
    ap.add_argument("--singles", action="store_true")
    ap.add_argument("--more", help="RFCARD_VERIFY_MORE's folder: rebuilds the merged+more rows too")
    args = ap.parse_args()
    sys.path.insert(0, args.tools)
    global read_card
    from res_cht5cc import read_card

    rows = list(csv.DictReader(open(args.report), delimiter="\t"))
    by_base = {}
    for r in rows:
        by_base.setdefault(r["base"], []).append(r)
    if args.bases == "all":
        bases = sorted(by_base)
    elif args.bases.isdigit():
        size = lambda b: int(next((r["lte_before"] for r in by_base[b] if r["lte_before"]), 0))
        ordered = sorted((b for b in by_base if any(r["status"] == "accepted" for r in by_base[b])), key=size)
        n = min(int(args.bases), len(ordered))
        bases = sorted({ordered[round(i * (len(ordered) - 1) / max(n - 1, 1))] for i in range(n)})
    else:
        bases = args.bases.split(",")

    jobs = []
    for b in bases:
        mine = by_base[b]
        merged = next((r for r in mine if r["donor"] == "merged" and r["status"] == "accepted"), None)
        if merged:
            jobs.append((b, merged["note"].removeprefix("order ").split(","), merged["efs_sha256"], "merged"))
        plus = next((r for r in mine if r["donor"] == "merged+more" and r["status"] == "accepted"), None)
        if plus and args.more:
            order, more = plus["note"].removeprefix("order ").split("; more ")
            jobs.append((b, order.split(","), plus["efs_sha256"], "merged+more", more.split(",")))
        new = next((r for r in mine if r["donor"] == "merged+new" and r["status"] == "accepted"), None)
        if new and args.more:
            order, more = new["note"].removeprefix("order ").split("; more ")
            jobs.append((b, order.split(","), new["efs_sha256"], "merged+new", more.split(",")))
        some = next((r for r in mine if r["donor"] == "merged+some" and r["status"] == "accepted"), None)
        if some and args.more:
            order, more, whole = some["note"].removeprefix("order ").split("; ")[:3]
            jobs.append((b, order.split(","), some["efs_sha256"], "merged+some", more.removeprefix("more ").split(","),
                         whole.removeprefix("whole ").split(",")))
        singles = sorted((r for r in mine if r["status"] == "accepted"
                          and r["donor"] not in ("merged", "merged+more", "merged+new", "merged+some")),
                         key=lambda r: int(r["rank"]))
        for r in singles if args.singles else singles[:1]:
            jobs.append((b, [r["donor"]], r["efs_sha256"], f"single {r['donor']} (rank {r['rank']})"))
    print(f"{len(jobs)} Python builds for bases {', '.join(bases)}", flush=True)

    same = diff = 0
    with tempfile.TemporaryDirectory() as work, cf.ProcessPoolExecutor(os.cpu_count()) as pool:
        # A job is (base, donors, app sha, what[, more cards[, band sets given back whole]]).
        futs = {pool.submit(python_build, args.tools, args.rf, j[0], j[1], work, j[4] if len(j) > 4 else (), args.more,
                            j[3] in ("merged+new", "merged+some"), j[5] if len(j) > 5 else ()):
                (j[0], j[3], j[2]) for j in jobs}
        for fut in cf.as_completed(futs):
            b, what, sha = futs[fut]
            py, error = fut.result()
            if py == sha:
                same += 1
            else:
                diff += 1
                print(f"DIFF base {b} {what}: app {sha[:16]} python {py[:16] if py else error}", flush=True)
    print(f"parity: {same} same, {diff} different")
    sys.exit(1 if diff else 0)


if __name__ == "__main__":
    main()

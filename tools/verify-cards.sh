#!/usr/bin/env bash
# Checks the generator on every RF card of a firmware (CardSetVerifyTest), then rebuilds a sample with the Python
# tools to compare (tools/verify/python_parity.py). Nothing is written to a phone.
#
#   tools/verify-cards.sh SOURCE [--region R] [--bases 0305,0350] [--parity N|all|none] [--tools DIR] [--more DIR|PACK]
#
# SOURCE is one of:
#   a folder that holds rf_config_XXXX_0_0.mbn (searched below it, so an unpacked modem.img works too), or, for
#   SM8650 (OnePlus 12), the legacy ELF cards in modem_pr/so/<hwid>_<x>_<y>.mbn;
#   a modem.img (unpacked with 7zz into ~/.cache/rfcard-studio/modem/);
#   an OPLUS model such as PLR110 or CPH2747: its latest full OTA is looked up with oplus-ota
#   (https://github.com/fishing-agents/oplus-ota; set OPLUS_OTA if it is not on PATH) and only the modem partition is
#   fetched, with HTTP range requests, into ~/.cache/rfcard-studio/firmware/MODEL/OTA_VERSION/.
#   --region picks the OTA region (CN, EU, GLO, IN, ...; oplus-ota asks for CN when it is left out), so CPH2581
#   needs --region GLO or EU; the cache folder is then MODEL-REGION.
#
# --bases limits the phone cards checked (default: every card). --parity N rebuilds the merged and best single build
# of N bases spread by card size with res_twca_routes.py (default 4; "all" for every base, "none" to skip); --tools
# names qcom-rfcard-efs-override/tools (default ~/GitHub/qcom-rfcard-efs-override/tools).
# --more DIR adds, for each base, the merged build with DIR's cards (another firmware's) as EN-DC / NR-CA only cards, as
# the app's "Cards from another phone" switch builds it; Python parity rebuilds those too. It may also be a file of
# five_g_pack.py, such as the app's own app/src/main/assets/myron-5g.txt.
# The report goes to app/build/cardset-verify/NAME/ (summary.txt, report.tsv).
set -euo pipefail

repo="$(cd "$(dirname "$0")/.." && pwd)"
here="$repo/tools/verify"
cache="${XDG_CACHE_HOME:-$HOME/.cache}/rfcard-studio"
bases="" parity="4" region="" more="" tools="$HOME/GitHub/qcom-rfcard-efs-override/tools"

[ $# -ge 1 ] || { awk 'NR == 1 { next } !/^#/ { exit } { sub(/^# ?/, ""); print }' "$0"; exit 2; }
source="$1"; shift
while [ $# -gt 0 ]; do
  case "$1" in
    --region) region="$2"; shift 2 ;;
    --bases) bases="$2"; shift 2 ;;
    --parity) parity="$2"; shift 2 ;;
    --tools) tools="$2"; shift 2 ;;
    --more) more="$(cd "$(dirname "$2")" && pwd)/$(basename "$2")"; shift 2 ;;
    *) echo "unknown option $1" >&2; exit 2 ;;
  esac
done

unpack() { # modem.img -> folder
  local img="$1" dir="$2"
  if [ ! -d "$dir/image" ]; then
    mkdir -p "$dir"
    7zz x -y -o"$dir" "$img" >/dev/null
  fi
}

if [ -d "$source" ]; then
  rf="$(cd "$source" && pwd)"; name="$(basename "$rf")"
elif [ -f "$source" ]; then
  sha="$(shasum -a 256 "$source" | cut -c1-12)"
  rf="$cache/modem/$sha"; name="modem-$sha"
  unpack "$source" "$rf"
else
  model="$source"; ota="${OPLUS_OTA:-oplus-ota}"
  command -v "$ota" >/dev/null || { echo "oplus-ota not found: set OPLUS_OTA or install it (pipx install oplus-ota)" >&2; exit 1; }
  info="$("$ota" query "$model" ${region:+--region "$region"} --json)" ||
    { echo "oplus-ota query failed; if it names other regions, pass one with --region" >&2; exit 1; }
  json="${info#*\{}"; json="{$json"
  version="$(printf '%s' "$json" | python3 -c 'import json,sys; j=json.load(sys.stdin); print(j["version"])')"
  otaver="$(printf '%s' "$json" | python3 -c 'import json,sys; j=json.load(sys.stdin); print(j["ota_version"])')"
  url="$(printf '%s' "$json" | python3 -c 'import json,sys; j=json.load(sys.stdin); print(j["url"])')"
  dir="$cache/firmware/$model${region:+-$region}/$otaver"
  echo "$model: $version ($otaver)"
  if [ ! -f "$dir/modem.img" ]; then
    mkdir -p "$dir"
    python3 -I "$here/remote_payload.py" "$url" extract modem -o "$dir"
  fi
  rf="$dir/modem"; name="$model-$version"
  unpack "$dir/modem.img" "$rf"
fi

out="$repo/app/build/cardset-verify/$name"
rm -rf "$out"
echo "checking $rf"
status=0
(cd "$repo" && RFCARD_VERIFY="$rf" RFCARD_VERIFY_BASES="$bases" RFCARD_VERIFY_OUT="$out" RFCARD_VERIFY_MORE="$more" \
  ./gradlew -q :app:testDebugUnitTest --tests '*CardSetVerifyTest*' --rerun) >/dev/null 2>&1 || status=$?
if [ -f "$out/summary.txt" ] || [ -f "$out/legacy-summary.txt" ]; then
  for f in summary.txt legacy-summary.txt; do [ -f "$out/$f" ] && cat "$out/$f"; done
else
  echo "the check did not run; see app/build/reports/tests/testDebugUnitTest/index.html" >&2; exit 1
fi

# SM8650 legacy cards (modem_pr/so): rebuild the targeted reference and every single build legacy_lte_ca.py accepts.
if [ -f "$out/legacy-report.tsv" ] && [ "$parity" != "none" ] && [ "$parity" != "0" ]; then
  if [ -f "$tools/legacy_lte_ca.py" ]; then
    python3 "$here/legacy_parity.py" "$out/legacy-report.tsv" "$rf" --tools "$tools" || status=1
  else
    echo "legacy_lte_ca.py not found at $tools; legacy parity skipped" >&2
  fi
fi

if [ -f "$out/report.tsv" ] && [ "$parity" != "none" ] && [ "$parity" != "0" ]; then
  if [ -d "$tools" ]; then
    python3 "$here/python_parity.py" "$out/report.tsv" "$rf" --tools "$tools" --bases "$parity" ${more:+--more "$more"} || status=1
  else
    echo "Python tools not found at $tools; parity skipped" >&2
  fi
fi
exit $status

#!/bin/zsh
# The desktop app for macOS as others can open it: built with adb inside, signed with the team's Developer ID and
# notarized by Apple, packed as a DMG.
#
#   zsh tools/release-desktop-macos.sh     the version is appVersion in desktop/build.gradle.kts
#   ALLOW_DIRTY=1                          builds with uncommitted changes too (for a trial run)
#   SIGN_TEAM=XXXXXXXXXX                   another team than the default below
#
# Signing and notarizing go through Xcode with the developer account signed in there (-allowProvisioningUpdates), so
# no Developer ID certificate and no notary password are on this machine. The app does not come out of an Xcode
# archive, so one is made around it by hand; Xcode signs every executable inside, inside out.
#
# Apple's notary opens jars and refuses a macOS library it finds unsigned in one. jSerialComm carries its libraries
# that way, so the one for this machine is taken out beside the others, where Xcode signs it, and the app is told
# where it is (jSerialComm.library.path); the jar keeps the other systems' files only.
#
# Out: desktop/build/release/RFCardStudio-<version>-macOS-<arch>.dmg and SHA256SUMS.txt. Nothing is uploaded to
# GitHub and nothing is installed on this Mac.
set -euo pipefail
W="$(cd "$(dirname "$0")/.." && pwd)"
V="$(sed -n 's/^val appVersion = "\(.*\)"$/\1/p' "$W/desktop/build.gradle.kts")"
TEAM="${SIGN_TEAM:-MW4GWYGX56}"
NAME="RFCard Studio"
BUNDLE_ID="im.hiroki.rfcardstudio.desktop"
case "$(uname -m)" in
  arm64) ARCH=arm64; JSC_ARCH=aarch64 ;;
  *) ARCH=x86_64; JSC_ARCH=x86_64 ;;
esac
OUT="$W/desktop/build/release"
BUILT="$W/desktop/build/compose/binaries/main/app/$NAME.app"
AR="$OUT/RFCardStudio.xcarchive"
APP="$AR/Products/Applications/$NAME.app"
LSREGISTER=/System/Library/Frameworks/CoreServices.framework/Frameworks/LaunchServices.framework/Support/lsregister
die() { print -r -- "error: $*" >&2; exit 1; }

[[ -n $V ]] || die "no appVersion in desktop/build.gradle.kts"
if [[ -z ${ALLOW_DIRTY:-} && -n $(git -C "$W" status --porcelain) ]]; then
  die "uncommitted changes (a release is built from a commit; ALLOW_DIRTY=1 for a trial run)"
fi
rm -rf "$OUT" "$BUILT" && mkdir -p "$OUT"

echo "==> build $V"
(cd "$W" && ./gradlew -q :desktop:createDistributable -PbundleAdb)
[[ -f "$BUILT/Contents/app/resources/adb/adb" ]] || die "the app has no adb inside"

echo "==> archive"
mkdir -p "$AR/Products/Applications"
ditto "$BUILT" "$APP"
# The packaging leaves adb without its executable bit and the app sets it when it first needs adb; in a signed app
# under /Applications that is better done here.
chmod 755 "$APP/Contents/app/resources/adb/adb"

# jSerialComm's macOS libraries out of its jar, this machine's beside the jars.
python3 -I - "$APP/Contents/app" "$JSC_ARCH" <<'PY'
import glob, os, sys, zipfile
folder, arch = sys.argv[1], sys.argv[2]
jars = glob.glob(os.path.join(folder, "jSerialComm-*.jar"))
assert len(jars) == 1, jars
jar = jars[0]
kept = jar + ".tmp"
with zipfile.ZipFile(jar) as source, zipfile.ZipFile(kept, "w", zipfile.ZIP_DEFLATED) as target:
    library = source.read(f"OSX/{arch}/libjSerialComm.jnilib")
    for entry in source.infolist():
        if not entry.filename.startswith("OSX/"):
            target.writestr(entry, source.read(entry.filename))
os.replace(kept, jar)
with open(os.path.join(folder, "libjSerialComm.jnilib"), "wb") as out:
    out.write(library)

# No jar may still hold a macOS binary: Mach-O by its first bytes. A fat one starts like a Java class; what follows is
# its number of architectures, where a class has its version (45 at least).
THIN = {bytes.fromhex(m) for m in ("feedface", "feedfacf", "cefaedfe", "cffaedfe")}
left = []
for path in sorted(glob.glob(os.path.join(folder, "*.jar"))):
    with zipfile.ZipFile(path) as archive:
        for entry in archive.infolist():
            if entry.is_dir():
                continue
            with archive.open(entry) as stream:
                first = stream.read(8)
            head = first[:4]
            fat = head == bytes.fromhex("cafebabe") and len(first) == 8 and int.from_bytes(first[4:], "big") < 40
            if head in THIN or fat or entry.filename.endswith((".dylib", ".jnilib")):
                left.append(f"{os.path.basename(path)}: {entry.filename}")
if left:
    sys.exit("a macOS binary is still inside a jar:\n  " + "\n  ".join(left))

config = glob.glob(os.path.join(folder, "*.cfg"))
assert len(config) == 1, config
text = open(config[0]).read()
assert text.count("[JavaOptions]\n") == 1
open(config[0], "w").write(text.replace("[JavaOptions]\n", "[JavaOptions]\njava-options=-DjSerialComm.library.path=$APPDIR\n"))
PY

# The app's files changed, so its seal is made again, with what the Java runtime needs under the hardened runtime.
# Xcode takes these entitlements over when it signs with the Developer ID.
cat > "$OUT/entitlements.plist" <<PLIST
<?xml version="1.0" encoding="UTF-8"?>
<!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">
<plist version="1.0">
<dict>
  <key>com.apple.security.cs.allow-jit</key><true/>
  <key>com.apple.security.cs.allow-unsigned-executable-memory</key><true/>
  <key>com.apple.security.cs.disable-library-validation</key><true/>
</dict>
</plist>
PLIST
codesign --force --options runtime -s - "$APP/Contents/app/libjSerialComm.jnilib"
codesign --force --options runtime --entitlements "$OUT/entitlements.plist" -s - "$APP"

cat > "$AR/Info.plist" <<PLIST
<?xml version="1.0" encoding="UTF-8"?>
<!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">
<plist version="1.0">
<dict>
  <key>ApplicationProperties</key>
  <dict>
    <key>ApplicationPath</key><string>Applications/$NAME.app</string>
    <key>Architectures</key><array><string>$ARCH</string></array>
    <key>CFBundleIdentifier</key><string>$BUNDLE_ID</string>
    <key>CFBundleShortVersionString</key><string>$V</string>
    <key>CFBundleVersion</key><string>$V</string>
    <key>SigningIdentity</key><string>-</string>
    <key>Team</key><string>$TEAM</string>
  </dict>
  <key>ArchiveVersion</key><integer>2</integer>
  <key>CreationDate</key><date>$(date -u +%Y-%m-%dT%H:%M:%SZ)</date>
  <key>Name</key><string>$NAME</string>
  <key>SchemeName</key><string>$NAME</string>
</dict>
</plist>
PLIST
cat > "$OUT/ExportOptions.plist" <<PLIST
<?xml version="1.0" encoding="UTF-8"?>
<!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">
<plist version="1.0">
<dict>
  <key>method</key><string>developer-id</string>
  <key>signingStyle</key><string>automatic</string>
  <key>teamID</key><string>$TEAM</string>
  <key>destination</key><string>upload</string>
</dict>
</plist>
PLIST

echo "==> Developer ID signature, upload to the notary"
xcodebuild -exportArchive -archivePath "$AR" -exportOptionsPlist "$OUT/ExportOptions.plist" \
  -exportPath "$OUT/upload" -allowProvisioningUpdates > "$OUT/export.log" 2>&1 || { tail -20 "$OUT/export.log"; die "signing or upload failed"; }

echo "==> waiting for the notary (5 to 15 minutes as a rule)"
ok=0
for i in {1..60}; do
  rm -rf "$OUT/notarized"
  if xcodebuild -exportNotarizedApp -archivePath "$AR" -exportPath "$OUT/notarized" > "$OUT/notarized.log" 2>&1; then ok=1; break; fi
  if grep -q 'Error: Invalid' "$OUT/notarized.log"; then
    for f in "$AR"/Submissions/*/notarization-log.json(N); do
      python3 -I -c 'import json,sys
for i in json.load(open(sys.argv[1])).get("issues") or []: print("  ", i.get("severity"), i.get("path"), i.get("message"))' "$f"
    done
    die "the notary refused it (reasons above, the whole record under $AR/Submissions/)"
  fi
  sleep 30
done
(( ok )) || { tail -5 "$OUT/notarized.log"; die "no answer from the notary within 30 minutes"; }

echo "==> checks"
N="$OUT/notarized/$NAME.app"
codesign --verify --deep --strict "$N"
xcrun stapler validate "$N"
spctl -a -vv -t exec "$N" 2>&1 | tee "$OUT/spctl.txt"
grep -q 'source=Notarized Developer ID' "$OUT/spctl.txt" || die "Gatekeeper does not see a notarized Developer ID app"
codesign -d --entitlements - "$N" 2>/dev/null | grep -q 'com.apple.security.cs.allow-jit' || die "the signature lost the Java runtime's entitlements"
[[ $(/usr/libexec/PlistBuddy -c 'Print :CFBundleShortVersionString' "$N/Contents/Info.plist") == "$V" ]] || die "the version is not $V"
# What was signed is started: it lists the ports (which loads the serial library from beside the jars) and runs its adb.
"$N/Contents/MacOS/$NAME" ports | tee "$OUT/ports.txt"
grep -q '^Serial ports that look like DIAG' "$OUT/ports.txt" || die "the signed app did not get as far as the serial ports"
grep -q 'adb that came with the app: .*Android Debug Bridge' "$OUT/ports.txt" || die "the signed app's adb did not run"

echo "==> DMG"
ST="$OUT/stage"; mkdir -p "$ST"
ditto "$N" "$ST/$NAME.app"
ln -s /Applications "$ST/Applications"
DMG="$OUT/RFCardStudio-$V-macOS-$ARCH.dmg"
hdiutil create -quiet -volname "$NAME $V" -srcfolder "$ST" -ov -format UDZO "$DMG"
(cd "$OUT" && shasum -a 256 "${DMG:t}" > SHA256SUMS.txt && cat SHA256SUMS.txt)

# The copies made on the way go, and out of LaunchServices: with one bundle id registered several times the system
# may open the wrong copy.
find "$OUT" -name "$NAME.app" -type d -prune | while read -r a; do "$LSREGISTER" -u "$a" 2>/dev/null || true; done
"$LSREGISTER" -u "$BUILT" 2>/dev/null || true
rm -rf "$AR" "$OUT/upload" "$OUT/notarized" "$ST"
echo "done: $DMG"

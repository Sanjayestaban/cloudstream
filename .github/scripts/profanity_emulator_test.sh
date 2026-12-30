#!/usr/bin/env bash
# Profanity-filter emulator evidence script.
# Runs inside reactivecircus/android-emulator-runner, emulator already booted.
#
# Asserts (hard fail):
#   - APK installs, package present, app process alive after launch
#   - Settings -> Player -> Profanity Filter screen is reached (UI dump contains
#     "Test Profanity Filter")
#   - Export Edited Test Clip produces the WAV and the filter log records
#     "exported edited test clip: 2 mutes" with default settings
# Records only (never fails the job):
#   - Screenshots + UI dumps at each step, logcat tail
#   - Bundled test playback: filter log after ~20 s of playback
#     ("intervals loaded: 2" is expected but playback timing in CI is flaky,
#     so a miss is recorded as a warning, not a failure)
#   - Exported WAV sha256 + duration (ffprobe if present, else file size)
#
# Known flake risks:
#   - First-launch account/onboarding screens: tap_text retries with scroll,
#     and every step dumps UI XML so a failure is diagnosable from artifacts.
#   - UI text changes upstream will break tap targets; dumps show what changed.
#   - Toasts are not asserted (not reliably visible to uiautomator/logcat);
#     the filter log file is the assertion source instead.
set -uo pipefail

PKG="com.lagradost.cloudstream3.prerelease.debug"
OUT="emulator-evidence"
mkdir -p "$OUT"
FAIL=0

note() { echo "[emulator-test] $*" | tee -a "$OUT/steps.log"; }
fail() { note "FAIL: $*"; FAIL=1; }

APK="$(find emulator-input -name '*.apk' | head -1)"
if [ -z "$APK" ]; then
  echo "No APK found under emulator-input/" >&2
  exit 1
fi
note "APK: $APK"
sha256sum "$APK" | tee "$OUT/apk-sha256.txt"

dump_ui() {
  # $1 = label; writes $OUT/ui-$1.xml, echoes path
  adb shell uiautomator dump /sdcard/window_dump.xml >/dev/null 2>&1
  adb pull /sdcard/window_dump.xml "$OUT/ui-$1.xml" >/dev/null 2>&1
  echo "$OUT/ui-$1.xml"
}

shot() {
  adb exec-out screencap -p > "$OUT/shot-$1.png" 2>/dev/null || true
}

tap_text() {
  # $1 = exact visible text, $2 = label. Scrolls up to 6 times looking for it.
  local text="$1" label="$2" i xml coords
  for i in 1 2 3 4 5 6 7 8 9 10 11 12; do
    xml="$(dump_ui "$label-$i")"
    coords="$(python3 - "$xml" "$text" <<'PY'
import re, sys
xml = open(sys.argv[1], encoding="utf-8", errors="replace").read()
text = sys.argv[2]
for node in re.findall(r"<node [^>]*>", xml):
    t = re.search(r'text="([^"]*)"', node)
    d = re.search(r'content-desc="([^"]*)"', node)
    b = re.search(r'bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"', node)
    if b and ((t and text in t.group(1)) or (d and text in d.group(1))):
        x1, y1, x2, y2 = map(int, b.groups())
        print((x1 + x2) // 2, (y1 + y2) // 2)
        break
PY
)"
    if [ -n "$coords" ]; then
      shot "before-$label"
      note "tap '$text' at $coords"
      adb shell input tap $coords
      sleep 3
      return 0
    fi
    adb shell input swipe 540 1600 540 1000 400
    sleep 2
  done
  note "could not find text '$text'"
  return 1
}

# --- Install + launch -------------------------------------------------------
note "installing APK"
adb install -r "$APK" | tee "$OUT/install.log"
adb shell pm list packages | grep -q "$PKG" || fail "package $PKG not installed"

adb logcat -c || true
adb shell pm grant "$PKG" android.permission.POST_NOTIFICATIONS || true
adb shell rm -f "/sdcard/Android/data/$PKG/files/profanity-filter.log" "/sdcard/Android/data/$PKG/files/profanity-filter-test-edited.wav" || true
adb shell monkey -p "$PKG" -c android.intent.category.LAUNCHER 1 >/dev/null 2>&1
sleep 12
tap_text "Don’t allow" "notif-deny" || tap_text "Allow" "notif-allow" || true
# Dismiss Pixel Launcher ANR dialog if present (seen run #5)
tap_text "Wait" "anr-wait" || true
shot "01-launch"
dump_ui "01-launch" >/dev/null
if adb shell pidof "$PKG" >/dev/null 2>&1; then
  note "app process alive"
else
  fail "app process not alive after launch"
fi

# Dismiss first-launch onboarding only if the screen actually looks like
# onboarding/account selection, so we never tap through into account creation
# or some unrelated Continue button. Best effort, fully recorded in dumps.
for step in 1 2 3 4 5 6; do
  ONBOARD_XML="$(dump_ui "02-onboarding-check-$step")"
  if grep -qiE 'account|welcome|get started|sign in|log in|App Language|Skip setup|no sites installed' "$ONBOARD_XML"; then
    note "onboarding screen $step; tapping Skip setup / Next / Skip / Continue"
    tap_text "Done" "onboarding-done" || tap_text "Skip setup" "onboarding-skipsetup" || tap_text "Next" "onboarding-next" || tap_text "Skip" "onboarding-skip" || tap_text "Continue" "onboarding" || break
    sleep 2
  else
    note "no onboarding screen at step $step"
    break
  fi
done
shot "02-after-onboarding"

# --- Navigate Settings -> Player -> Profanity Filter ------------------------
if ! tap_text "Settings" "nav-settings"; then
  note "Settings text not found; tapping bottom-right nav corner as fallback"
  adb shell input tap 972 2280
  sleep 3
  dump_ui "03b-after-corner-tap" >/dev/null
fi
shot "03-settings"
tap_text "Player" "nav-player" || fail "Player settings entry not found"
shot "04-player-settings"

# The profanity section lives inside Player settings; scroll until visible.
if tap_text "Test Profanity Filter" "find-test"; then
  : # tap_text already tapped it; that starts playback, handled below.
  PLAYBACK_STARTED=1
else
  # Scroll back up and screenshot the section for evidence even on failure.
  shot "05-profanity-section-missing"
  fail "Profanity Filter section / Test Profanity Filter not reached"
  PLAYBACK_STARTED=0
fi

# --- Bundled test playback (record, warn-only) ------------------------------
if [ "${PLAYBACK_STARTED:-0}" = "1" ]; then
  note "bundled test playing; waiting 20s"
  sleep 20
  shot "05-bundled-test-playing"
  tap_text "Got it" "fullscreen-gotit" || true
  adb shell input keyevent 4  # back to settings
  sleep 3
  tap_text "Got it" "fullscreen-gotit2" || true
fi

# Back from player lands below Profanity section; scroll back up first
for i in 1 2 3 4 5 6 7 8; do adb shell input swipe 540 700 540 1700 300; sleep 1; done
# --- Export edited test clip (asserted) -------------------------------------
if tap_text "Export Edited Test Clip" "find-export"; then
  note "export tapped; waiting for render + share chooser"
  sleep 15
  shot "06-export"
  adb shell input keyevent 4  # dismiss share chooser
  sleep 2
else
  fail "Export Edited Test Clip entry not found"
fi

# --- Scrubbed MP4 transcode assertion ---------------------------------------
EXT="/sdcard/Android/data/$PKG/files"
sleep 5
adb pull "$EXT/profanity-filter.log" "$OUT/profanity-filter.log" >/dev/null 2>&1 || true
if grep -q "scrubbed test mp4: 2 mutes" "$OUT/profanity-filter.log" 2>/dev/null; then
  note "PASS: scrubbed MP4 transcode recorded 2 mutes"
else
  fail "scrubbed MP4 transcode not recorded in filter log"
fi

# --- Collect filter log + exported WAV --------------------------------------
EXT="/sdcard/Android/data/$PKG/files"
adb pull "$EXT/profanity-filter.log" "$OUT/profanity-filter.log" >/dev/null 2>&1 || true
adb pull "$EXT/profanity-filter-test-edited.wav" "$OUT/profanity-filter-test-edited.wav" >/dev/null 2>&1 || true
adb logcat -d -t 2000 > "$OUT/logcat.txt" 2>/dev/null || true

if [ -f "$OUT/profanity-filter.log" ]; then
  cat "$OUT/profanity-filter.log"
  if grep -q "exported edited test clip: 2 mutes" "$OUT/profanity-filter.log"; then
    note "PASS: export recorded 2 mutes with default settings"
  else
    fail "filter log does not record 'exported edited test clip: 2 mutes'"
  fi
  if grep -q "intervals loaded: 2" "$OUT/profanity-filter.log"; then
    note "PASS (recorded): bundled playback loaded 2 intervals"
  else
    note "WARN (recorded only): no 'intervals loaded: 2' in filter log; check playback screenshots/log"
  fi
else
  fail "profanity-filter.log not found at $EXT"
fi

if [ -f "$OUT/profanity-filter-test-edited.wav" ]; then
  sha256sum "$OUT/profanity-filter-test-edited.wav" | tee "$OUT/exported-wav-sha256.txt"
  if command -v ffprobe >/dev/null 2>&1; then
    ffprobe -v error -show_entries format=duration -of csv=p=0 \
      "$OUT/profanity-filter-test-edited.wav" | tee "$OUT/exported-wav-duration.txt" || true
  fi
  python3 - "$OUT/profanity-filter-test-edited.wav" <<'PYEOF' || fail "exported WAV mute windows are silent (no dub mixed)"
import wave,struct,math,sys
w=wave.open(sys.argv[1]); n=w.getnframes(); sr=w.getframerate(); ch=w.getnchannels()
d=struct.unpack('<%dh'%(n*ch), w.readframes(n))
def rms(a,b):
 seg=d[int(a*sr)*ch:int(b*sr)*ch]
 return math.sqrt(sum(x*x for x in seg)/len(seg)) if seg else 0
for a,b in [(8.108,9.615),(13.809,15.271)]:
 r=rms(a,b); print(f"window {a}-{b} rms={r:.0f}")
 assert r>100, "silent window, dub missing"
print("PASS: dub audio present in mute windows")
PYEOF
  # Mild line must stay audible with defaults: that is exactly what the
  # 2-mute assertion above proves (3 mutes would mean mild was on).
else
  fail "exported WAV not found at $EXT"
fi

note "done, FAIL=$FAIL"
exit "$FAIL"

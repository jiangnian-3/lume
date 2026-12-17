#!/usr/bin/env bash
# Install the manga release APK in an API 33 emulator, open a real Baozi chapter,
# enable guided panels in both reader modes, and save one UI tree + logcat per frame.
set -Eeuo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$ROOT"
mkdir -p evidence/frames evidence/states
exec > >(tee -a evidence/test-runner.log) 2>&1

PACKAGE_NAME="com.lume.app"
TITLE_URL="https://www.webmota.com/comic/yirenzhixia-dongmantang"
TITLE_HINT="一人之下"
GUIDED_REGEX='^(引导式分镜阅读|Guided panel view)$'
SETTINGS_REGEX='^(设置|Settings)$'
READ_REGEX='^(阅读|Read)$'
WEBTOON_REGEX='^(条漫|Webtoon)$'
PAGED_REGEX='^(从右向左|RTL)$'
TAP_ZONES_REGEX='^(点按左右边缘翻页|Tap left / right edge to turn pages)$'
PAGED_READING_RTL=0
PAGED_TAP_ZONES=0
# The first guided content page has up to 18 camera stops in the live Baozi
# fixture; collect enough taps to reach its final stop instead of truncating it.
FRAME_COUNT="${FRAME_COUNT:-19}"
CURRENT_XML="evidence/current-ui.xml"
APK=""

fail() {
  echo "FAIL: $*" >&2
  return 1
}

dump_ui() {
  local destination="${1:-$CURRENT_XML}"
  local temporary="${destination}.tmp"
  local attempt
  mkdir -p "$(dirname "$destination")"
  for attempt in 1 2 3; do
    rm -f "$temporary"
    if adb shell uiautomator dump /sdcard/lume-window.xml >/dev/null 2>&1 &&
       adb pull /sdcard/lume-window.xml "$temporary" >/dev/null 2>&1 &&
       test -s "$temporary"; then
      mv -f "$temporary" "$destination"
      return 0
    fi
    sleep 0.25
  done
  rm -f "$temporary"
  return 1
}

capture() {
  local tag="$1"
  local dir="${2:-evidence/states}"
  mkdir -p "$dir"
  adb exec-out screencap -p > "$dir/$tag.png"
  dump_ui "$dir/$tag.xml" || fail "could not capture a fresh UI hierarchy for $tag"
  if ! python3 ci/ui_tree.py list "$dir/$tag.xml" --package "$PACKAGE_NAME" > "$dir/$tag.ui-summary.txt"; then
    fail "could not summarize the captured UI hierarchy for $tag"
  fi
  if [[ ! -s "$dir/$tag.ui-summary.txt" ]]; then
    printf 'NO_VISIBLE_SEMANTIC_NODES package=%s; raw UI hierarchy is in %s.xml\n' "$PACKAGE_NAME" "$tag" > "$dir/$tag.ui-summary.txt"
  fi
  if [[ "$tag" == *-frame-* ]]; then
    python3 ci/validate_guided_frame.py "$dir/$tag.png" || fail "guided frame contains no verifiable artwork: $tag"
    printf 'Filtered logcat: GuidedFrame, GuidedPanelCamera, PagedGuidedReset, PagedImageLoad, PanelSpotlight and all error priorities.\n' > "$dir/$tag.logcat.txt"
    adb logcat -d -v threadtime -s GuidedFrame:D GuidedPanelCamera:D PagedGuidedReset:D PagedImageLoad:D PanelSpotlight:D '*:E' >> "$dir/$tag.logcat.txt"
  else
    adb logcat -d -v threadtime > "$dir/$tag.logcat.txt"
  fi
  test -s "$dir/$tag.png"
  test -s "$dir/$tag.xml"
  test -s "$dir/$tag.ui-summary.txt"
  test -s "$dir/$tag.logcat.txt"
  local size
  size="$(stat -c '%s' "$dir/$tag.png")"
  echo "CAPTURE $dir/$tag.png ($size bytes)"
  if [ "$size" -lt 12000 ]; then
    fail "screenshot is implausibly small ($size bytes): $dir/$tag.png"
  fi
  if grep -Eiq 'FATAL EXCEPTION|Fatal signal [0-9]+|ANR in ' "$dir/$tag.logcat.txt"; then
    grep -Ei 'FATAL EXCEPTION|Fatal signal [0-9]+|ANR in ' "$dir/$tag.logcat.txt" > evidence/crash-summary.txt || true
    fail "crash/ANR detected; see $dir/$tag.logcat.txt"
  fi
  if ! adb shell pidof "$PACKAGE_NAME" >/dev/null 2>&1; then
    fail "process $PACKAGE_NAME is not alive after capture $tag"
  fi
}

has_text() {
  local needle="$1"
  local xml="${2:-$CURRENT_XML}"
  python3 ci/ui_tree.py has "$xml" --text "$needle"
}

has_regex() {
  local pattern="$1"
  local xml="${2:-$CURRENT_XML}"
  python3 ci/ui_tree.py has "$xml" --regex "$pattern"
}

control_is_true() {
  python3 -c 'import json,sys; d=json.load(sys.stdin); print("true" if any(d.get(k) == "true" for k in ("checked", "selected")) else "false")' <<< "$1"
}

UPDATE_DISMISSALS=0
UPDATE_PROMPT_REGEX='^(Lume .* (is available|已发布)|Lume .* (发布了|有新版本)|.*(发现新版本|新版本.*可用))$'

# The automatic updater fetches releases asynchronously, so its modal may appear after the
# deep-linked title screen is already visible. Handle it during every UI wait, not just startup.
dismiss_optional_update_if_visible() {
  if ! has_regex "$UPDATE_PROMPT_REGEX"; then
    return 1
  fi
  UPDATE_DISMISSALS=$((UPDATE_DISMISSALS + 1))
  capture "update-prompt-${UPDATE_DISMISSALS}"
  if (( UPDATE_DISMISSALS > 3 )); then
    fail "release update prompt remained after ${UPDATE_DISMISSALS} dismiss attempts"
  fi
  if has_regex '^(Later|later|稍后)$'; then
    tap_regex '^(Later|later|稍后)$' "defer optional app update"
  elif has_regex '^(Skip|skip|跳过)$'; then
    tap_regex '^(Skip|skip|跳过)$' "dismiss optional app update"
  else
    fail "update prompt is visible but exposes no supported dismiss button"
  fi
  echo "UPDATE_PROMPT_DISMISSED count=${UPDATE_DISMISSALS}"
  return 0
}

wait_for_regex() {
  local pattern="$1"
  local timeout="${2:-90}"
  local label="${3:-matching UI text}"
  local deadline=$((SECONDS + timeout))
  local attempt=0
  while (( SECONDS < deadline )); do
    attempt=$((attempt + 1))
    if dump_ui "$CURRENT_XML"; then
      if dismiss_optional_update_if_visible; then
        continue
      fi
      if has_regex "$pattern"; then
        echo "UI_READY $label after ${attempt} poll(s)"
        return 0
      fi
    fi
    sleep 2
  done
  dump_ui evidence/states/timeout.xml || true
  python3 ci/ui_tree.py list evidence/states/timeout.xml --package "$PACKAGE_NAME" > evidence/states/timeout-summary.txt 2>&1 || true
  cat evidence/states/timeout-summary.txt || true
  fail "timed out after ${timeout}s waiting for $label"
}


json_point() {
  local xml="$1"
  shift
  python3 ci/ui_tree.py pick "$xml" "$@"
}

tap_regex() {
  local pattern="$1"
  local label="${2:-$pattern}"
  dump_ui "$CURRENT_XML"
  local info x y
  info="$(json_point "$CURRENT_XML" --regex "$pattern")" || fail "cannot find tappable UI target: $label"
  x="$(python3 -c 'import json,sys; print(json.load(sys.stdin)["x"])' <<< "$info")"
  y="$(python3 -c 'import json,sys; print(json.load(sys.stdin)["y"])' <<< "$info")"
  echo "TAP label=$label point=($x,$y) ui-node=$(python3 -c 'import json,sys; d=json.load(sys.stdin); print(d["bounds"], repr(d["text"]), repr(d["content_desc"]))' <<< "$info")"
  adb shell input tap "$x" "$y" || fail "ADB tap failed for $label at ($x,$y)"
  sleep 0.5
}

ensure_visible_regex() {
  local pattern="$1"
  local label="$2"
  local deadline=$((SECONDS + 35))
  local attempt=0
  while (( SECONDS < deadline )); do
    attempt=$((attempt + 1))
    dump_ui "$CURRENT_XML"
    if has_regex "$pattern"; then
      echo "UI_VISIBLE $label after $attempt check(s)"
      return 0
    fi
    local swipe
    swipe="$(python3 ci/ui_tree.py scroll "$CURRENT_XML" --direction up --package "$PACKAGE_NAME")" || fail "cannot find scrollable UI bounds while looking for $label"
    local x1 y1 x2 y2
    x1="$(python3 -c 'import json,sys; print(json.load(sys.stdin)["x1"])' <<< "$swipe")"
    y1="$(python3 -c 'import json,sys; print(json.load(sys.stdin)["y1"])' <<< "$swipe")"
    x2="$(python3 -c 'import json,sys; print(json.load(sys.stdin)["x2"])' <<< "$swipe")"
    y2="$(python3 -c 'import json,sys; print(json.load(sys.stdin)["y2"])' <<< "$swipe")"
    echo "SCROLL label=$label from=($x1,$y1) to=($x2,$y2) derived-from=$(python3 -c 'import json,sys; print(json.load(sys.stdin)["bounds"])' <<< "$swipe")"
    adb shell input swipe "$x1" "$y1" "$x2" "$y2" 350 || fail "ADB swipe failed while revealing $label"
    sleep 0.4
  done
  fail "could not reveal $label by scrolling UIAutomator bounds"
}

tap_root_center() {
  # A reader canvas/image has no accessibility label. Derive its tap point from the largest
  # app-owned UI node in the current hierarchy; never use a fixed screen coordinate.
  dump_ui "$CURRENT_XML"
  local info x y
  info="$(python3 ci/ui_tree.py root "$CURRENT_XML" --package "$PACKAGE_NAME")" || fail "cannot derive reader tap point from app UI bounds"
  x="$(python3 -c 'import json,sys; print(json.load(sys.stdin)["x"])' <<< "$info")"
  y="$(python3 -c 'import json,sys; print(json.load(sys.stdin)["y"])' <<< "$info")"
  echo "TAP reader-root-center=($x,$y) derived-from=$(python3 -c 'import json,sys; print(json.load(sys.stdin)["bounds"])' <<< "$info")"
  adb shell input tap "$x" "$y" || fail "ADB center tap failed at ($x,$y)"
}

tap_paged_forward_from_ui_bounds() {
  # Follow the actual selected reading direction; keep the point inside the accessibility bounds.
  dump_ui "$CURRENT_XML"
  local info x y bounds
  info="$(python3 ci/ui_tree.py root "$CURRENT_XML" --package "$PACKAGE_NAME")" || fail "cannot derive paged forward tap bounds"
  bounds="$(python3 -c 'import json,sys; print(json.load(sys.stdin)["bounds"])' <<< "$info")"
  read -r x y < <(python3 - "$bounds" "$PAGED_READING_RTL" <<'PY'
import re,sys
m=re.fullmatch(r'\[(-?\d+),(-?\d+)\]\[(-?\d+),(-?\d+)\]',sys.argv[1])
if not m: raise SystemExit('invalid app bounds: '+sys.argv[1])
x1,y1,x2,y2=map(int,m.groups()); width=x2-x1; height=y2-y1
if width<3 or height<3: raise SystemExit('degenerate app bounds')
inset=max(40,width//8)
x=x1+inset if sys.argv[2]=='1' else x2-inset
if width >= 120 and not ((x < x1+width//3) if sys.argv[2]=='1' else (x > x2-width//3)):
    raise SystemExit('forward coordinate is outside the expected outer tap third')
print(x,y1+height//2)
PY
) || fail "could not derive paged forward tap from current UI bounds"
  echo "TAP paged-forward=($x,$y) rtl=$PAGED_READING_RTL tapZones=$PAGED_TAP_ZONES derived-from=$bounds"
  adb shell input tap "$x" "$y" || fail "ADB paged-forward tap failed at ($x,$y)"
}


tap_guided_step() {
  local mode="$1"
  if [[ "$mode" == "paged" ]]; then
    tap_paged_forward_from_ui_bounds
  else
    tap_root_center
  fi
  sleep 1.25
}

assert_reader_healthy() {
  dump_ui "$CURRENT_XML" || fail "could not read a fresh UI hierarchy after the reader action"
  if has_regex '(页面加载失败|Page failed to load|无法加载章节页面|Could not load chapter pages|无法从网站读取此章节|The page isn.t loaded yet)'; then
    python3 ci/ui_tree.py list "$CURRENT_XML" --package "$PACKAGE_NAME" > evidence/reader-error-ui.txt || true
    fail "the chapter or a page displayed a load error"
  fi
  if ! adb shell pidof "$PACKAGE_NAME" >/dev/null 2>&1; then
    fail "app process died during the reader flow"
  fi
}

assert_guided_panel_centered() {
  local mode="$1"
  local tag="$2"
  python3 ci/validate_guided_geometry.py "$mode" "$tag" "evidence/frames/$tag.logcat.txt" \
    || fail "guided $mode panel failed the centered, contained-frame, or zoom-cap check in $tag"
  python3 - "$mode" "$tag" "evidence/frames/$tag.logcat.txt" <<'PY' || fail "guided $mode aperture was not centered in $tag"
import re
import sys

mode, tag, path = sys.argv[1:]
lines = open(path, encoding="utf-8", errors="replace").read().splitlines()
markers = [i for i, line in enumerate(lines) if " D GuidedFrame: " in line and f"frame={tag}" in line]
if not markers:
    raise SystemExit(f"missing frame-start marker for {tag}")
frame_lines = lines[markers[-1] + 1:]
if mode == "paged":
    camera_moves = [line for line in frame_lines if " D GuidedPanelCamera: mode=paged " in line]
    if not camera_moves:
        print(f"GUIDED_CENTER_SKIPPED mode={mode} page-turn frame has no panel target")
        sys.exit(0)
    candidates = [line for line in frame_lines if " D PanelSpotlight: " in line]
    pattern = re.compile(
        r"cut=Rect\.fromLTRB\(\s*([-+0-9.eE]+),\s*([-+0-9.eE]+),\s*([-+0-9.eE]+),\s*([-+0-9.eE]+)\)"
        r".*?viewport=Size\(\s*([-+0-9.eE]+),\s*([-+0-9.eE]+)\)"
    )
else:
    candidates = [line for line in frame_lines if " D GuidedPanelCamera: mode=webtoon " in line]
    pattern = re.compile(
        r"screen=CameraRect\(left=([-+0-9.eE]+), top=([-+0-9.eE]+), right=([-+0-9.eE]+), bottom=([-+0-9.eE]+)\)"
        r" viewport=([-+0-9.eE]+)x([-+0-9.eE]+)"
    )
if not candidates:
    raise SystemExit(f"frame {tag} logged a selected panel target but no camera geometry")
match = pattern.search(candidates[-1])
if not match:
    raise SystemExit(f"could not parse latest {mode} guided-camera geometry: {candidates[-1]}")
left, top, right, bottom, width, height = map(float, match.groups())
error_x = abs((left + right) / 2 - width / 2)
error_y = abs((top + bottom) / 2 - height / 2)
tolerance_x = max(6.0, width * 0.03)
tolerance_y = max(8.0, height * 0.03)
if error_x > tolerance_x or error_y > tolerance_y:
    raise SystemExit(
        f"{mode} selected frame center error={error_x:.1f}px,{error_y:.1f}px "
        f"tolerance={tolerance_x:.1f}px,{tolerance_y:.1f}px geometry={left:.1f},{top:.1f},{right:.1f},{bottom:.1f}"
    )
print(f"GUIDED_CENTER mode={mode} tag={path.rsplit('/', 1)[-1]} error={error_x:.1f}px,{error_y:.1f}px viewport={width:.0f}x{height:.0f}")
PY
}

wait_for_baozi_popular_title() {
  local title=""
  for ((poll = 1; poll <= 60; poll++)); do
    if dump_ui "$CURRENT_XML"; then
      if dismiss_optional_update_if_visible; then
        continue
      fi
      title="$(python3 - "$CURRENT_XML" <<'PY' 2>/dev/null || true
import re
import sys
import xml.etree.ElementTree as ET

root = ET.parse(sys.argv[1]).getroot()
pattern = re.compile(r"\[(-?\d+),(-?\d+)\]\[(-?\d+),(-?\d+)\]")
titles = []
for node in root.iter("node"):
    text = (node.get("text") or "").strip()
    match = pattern.fullmatch(node.get("bounds", ""))
    if not text or not match or node.get("visible-to-user", "true") == "false":
        continue
    left, top, right, bottom = map(int, match.groups())
    # The catalog's visible title labels are inside its scroll viewport, right of the cover.
    if left >= 64 and top >= 140 and bottom <= 582 and right <= 320:
        titles.append((top, left, text))
if titles:
    print(min(titles)[2])
PY
)"
      if [[ -n "$title" ]]; then
        echo "UI_READY Baozi popular title '$title' after $poll poll(s)" >&2
        printf '%s' "$title"
        return 0
      fi
    fi
    sleep 2
  done
  python3 ci/ui_tree.py list "$CURRENT_XML" --package "$PACKAGE_NAME" > evidence/baozi-popular-timeout-ui.txt || true
  fail "timed out after 120s waiting for a visible Baozi popular title"
}

open_baozi_popular_cover() {
  echo "OPEN_BAOZI_POPULAR_AND_CAPTURE_COVER"
  adb shell am force-stop "$PACKAGE_NAME" || true
  adb shell am start -W -n "$PACKAGE_NAME/.MainActivity"
  wait_for_regex '^(菜单|Menu)$' 90 "main navigation menu"
  tap_regex '^(菜单|Menu)$' "open main menu"
  wait_for_regex '(书源|Source|Sources)' 30 "source manager menu item"
  tap_regex '(书源|Source|Sources)' "open source manager"
  ensure_visible_regex '包子漫画' "Baozi source"
  tap_regex '包子漫画' "select Baozi source"
  dump_ui "$CURRENT_XML"
  local source_info source_selected
  source_info="$(python3 ci/ui_tree.py control "$CURRENT_XML" --regex '包子漫画')" || fail "cannot read selected state for Baozi source"
  source_selected="$(control_is_true "$source_info")"
  [[ "$source_selected" == "true" ]] || fail "Baozi was not selected as the active source ($source_info)"
  adb shell input keyevent 4 || fail "ADB Back key failed while closing the source manager"
  tap_regex '(发现|Catalog|Каталог)' "open the source catalog"
  local popular_title
  popular_title="$(wait_for_baozi_popular_title)"
  sleep 5
  assert_reader_healthy
  capture "baozi-popular-cover"
  python3 ci/validate_baozi_cover.py evidence/states/baozi-popular-cover.png evidence/states/baozi-popular-cover.xml \
    || fail "Baozi popular cover screenshot contains only a placeholder or flat image"
  echo "BAOZI_POPULAR_COVER_CAPTURED source=包子漫画 title=$popular_title"
}

open_title_and_episode() {
  echo "OPEN_SOURCE_TITLE $TITLE_URL"
  adb shell am force-stop "$PACKAGE_NAME" || true
  adb shell am start -W -n "$PACKAGE_NAME/.MainActivity" -a android.intent.action.VIEW -d "$TITLE_URL"
  wait_for_regex "$TITLE_HINT" 120 "Baozi title detail"
  capture "title-detail"
  wait_for_regex "$READ_REGEX" 45 "title Read button"
  tap_regex "$READ_REGEX" "title Read button"
  wait_for_regex "$SETTINGS_REGEX" 120 "comic reader toolbar/settings"
  sleep 5
  assert_reader_healthy
  capture "episode-reader-ready"
  echo "EPISODE_READER_READY title=$TITLE_HINT"
}

configure_guided_mode() {
  local mode_regex="$1"
  local label="$2"
  # On the first launch the top reader bar is visible. If it has auto-hidden, one app-bounds
  # tap reveals it; the click target still comes from the current UI hierarchy.
  if ! dump_ui "$CURRENT_XML" || ! has_regex "$SETTINGS_REGEX"; then
    tap_root_center
    sleep 0.5
  fi
  tap_regex "$SETTINGS_REGEX" "reader settings"
  wait_for_regex '^(阅读模式|Reading mode)$' 30 "reader settings sheet"
  tap_regex "$mode_regex" "$label mode"
  dump_ui "$CURRENT_XML"
  local mode_info mode_selected
  mode_info="$(python3 ci/ui_tree.py control "$CURRENT_XML" --regex "$mode_regex")" || fail "cannot read selected state for $label mode"
  mode_selected="$(control_is_true "$mode_info")"
  if [[ "$mode_selected" != "true" ]]; then
    fail "$label mode did not expose selected=true after its selector was tapped (selected=$mode_selected)"
  fi
  if [[ "$label" == "paged" ]]; then
    if [[ "$mode_regex" == "$PAGED_REGEX" ]]; then PAGED_READING_RTL=1; else PAGED_READING_RTL=0; fi
    ensure_visible_regex "$TAP_ZONES_REGEX" "paged tap-zone switch"
    local zones_info zones_checked
    zones_info="$(python3 ci/ui_tree.py control "$CURRENT_XML" --regex "$TAP_ZONES_REGEX")" || fail "cannot read paged tap-zone switch state"
    zones_checked="$(control_is_true "$zones_info")"
    if [[ "$zones_checked" == "false" ]]; then
      tap_regex "$TAP_ZONES_REGEX" "enable edge tap zones for paging"
      dump_ui "$CURRENT_XML"
      zones_info="$(python3 ci/ui_tree.py control "$CURRENT_XML" --regex "$TAP_ZONES_REGEX")" || fail "cannot re-read paged tap-zone switch"
      zones_checked="$(control_is_true "$zones_info")"
    fi
    [[ "$zones_checked" == "true" ]] || fail "paged edge tap zones must be enabled for this forward-tap test (checked=$zones_checked)"
    PAGED_TAP_ZONES=1
    echo "PAGED_NAV_CONFIG rtl=$PAGED_READING_RTL tapZones=$PAGED_TAP_ZONES modeNode=$mode_info tapZoneNode=$zones_info"
    capture "paged-navigation-settings"
  fi
  ensure_visible_regex "$GUIDED_REGEX" "guided panel switch"
  tap_regex "$GUIDED_REGEX" "enable guided panels"
  dump_ui "$CURRENT_XML"
  local guided_info guided_checked
  guided_info="$(python3 ci/ui_tree.py control "$CURRENT_XML" --regex "$GUIDED_REGEX")" || fail "cannot read guided panel switch state after tapping it"
  guided_checked="$(control_is_true "$guided_info")"
  [[ "$guided_checked" == "true" ]] || fail "$label guided panel mode did not become selected after tapping it (selected=$guided_checked)"
  echo "GUIDED_MODE_SELECTED mode=$label control=$guided_info"
  capture "$label-settings"
  adb shell input keyevent 4 || fail "ADB Back key failed while closing reader settings"
  sleep 1
  wait_for_regex "$SETTINGS_REGEX" 30 "reader toolbar after closing settings"
  assert_reader_healthy
  sleep 2
}

capture_guided_frames() {
  local mode="$1"
  local previous=""
  local name="${mode}-frame-00"
  sleep 2
  assert_reader_healthy
  capture "$name" evidence/frames
  local frame_size
  frame_size="$(stat -c '%s' "evidence/frames/$name.png")"
  if [ "$frame_size" -lt 40000 ]; then
    fail "reader frame screenshot is too small to contain a loaded comic page ($frame_size bytes): $name"
  fi
  previous="$(sha256sum "evidence/frames/$name.png" | awk '{print $1}')"
  echo "FRAME mode=$mode index=0 file=evidence/frames/$name.png sha256=$previous"

  for ((index = 1; index <= FRAME_COUNT; index++)); do
    local tag="${mode}-frame-$(printf '%02d' "$index")"
    echo "FRAME_START tag=$tag"
    adb logcat -c || fail "could not clear logcat before $tag"
    adb shell log -p d -t GuidedFrame "frame=$tag" || fail "could not mark the start of $tag evidence"
    tap_guided_step "$mode"
    assert_reader_healthy
    capture "$tag" evidence/frames
    assert_guided_panel_centered "$mode" "$tag"
    frame_size="$(stat -c '%s' "evidence/frames/$tag.png")"
    if [ "$frame_size" -lt 40000 ]; then
      fail "reader frame screenshot is too small to contain a loaded comic page ($frame_size bytes): $tag"
    fi
    local current
    current="$(sha256sum "evidence/frames/$tag.png" | awk '{print $1}')"
    if [[ "$current" == "$previous" ]]; then
      # One extra settled capture distinguishes an 850 ms camera transition from a stalled tap.
      sleep 1.25
      capture "$tag" evidence/frames
      frame_size="$(stat -c '%s' "evidence/frames/$tag.png")"
      if [ "$frame_size" -lt 40000 ]; then
        fail "reader frame screenshot is too small to contain a loaded comic page ($frame_size bytes): $tag"
      fi
      current="$(sha256sum "evidence/frames/$tag.png" | awk '{print $1}')"
    fi
    if [[ "$current" == "$previous" ]]; then
      fail "guided $mode frame $index did not change after a UI-bounds-derived tap"
    fi
    echo "FRAME mode=$mode index=$index file=evidence/frames/$tag.png sha256=$current"
    previous="$current"
  done
}

on_exit() {
  local status=$?
  trap - EXIT
  set +e
  if command -v adb >/dev/null 2>&1 && adb get-state >/dev/null 2>&1; then
    capture "final" evidence/states
    adb logcat -b crash -d -v threadtime > evidence/crash-buffer.txt
    grep -E 'FATAL EXCEPTION|Fatal signal [0-9]+|ANR in ' evidence/states/final.logcat.txt evidence/crash-buffer.txt > evidence/crash-summary.txt
    if [ "$status" -eq 0 ] && [ -s evidence/crash-summary.txt ]; then
      status=1
      echo "FAIL: crash/ANR found in the final logcat scan"
    fi
  fi
  echo "TEST_EXIT_CODE=$status"
  exit "$status"
}
trap on_exit EXIT

APK_SOURCE="$(find app/build/outputs/apk/manga/release -maxdepth 1 -type f -name '*.apk' -print -quit 2>/dev/null || true)"
APK_TO_INSTALL="${APK_TO_INSTALL:-}"
if [ -z "$APK_SOURCE" ] || [ ! -s "$APK_SOURCE" ]; then
  fail "manga release APK was not produced"
fi
if [ -z "$APK_TO_INSTALL" ] || [ ! -s "$APK_TO_INSTALL" ]; then
  fail "ephemerally signed CI install copy was not produced"
fi
{
  echo "Commit: $(git rev-parse HEAD)"
  echo "Release source APK: $APK_SOURCE"
  echo "Release source bytes: $(stat -c '%s' "$APK_SOURCE")"
  echo "Release source SHA-256: $(sha256sum "$APK_SOURCE" | awk '{print $1}')"
  echo "Installed test copy: $APK_TO_INSTALL"
  echo "Installed test copy bytes: $(stat -c '%s' "$APK_TO_INSTALL")"
  echo "Installed test copy SHA-256: $(sha256sum "$APK_TO_INSTALL" | awk '{print $1}')"
  echo "Installed copy signature: ephemeral CI-only key; no release secret is used"
  echo "Package: $PACKAGE_NAME"
  echo "Emulator API: $(adb shell getprop ro.build.version.sdk | tr -d '\r')"
  echo "Display: $(adb shell wm size | tr -d '\r')"
  echo "Density: $(adb shell wm density | tr -d '\r')"
} | tee evidence/metadata.txt

adb wait-for-device
adb logcat -c
adb install -r "$APK_TO_INSTALL" | tee evidence/install.txt
adb shell pm grant "$PACKAGE_NAME" android.permission.POST_NOTIFICATIONS >/dev/null 2>&1 || true
adb shell am force-stop "$PACKAGE_NAME" || true
adb shell pm clear "$PACKAGE_NAME" | tee evidence/pm-clear-first.txt

open_baozi_popular_cover
open_title_and_episode
configure_guided_mode "$PAGED_REGEX" "paged"
capture_guided_frames "paged"

# Reset app state so the Webtoon run begins at the same chapter's first page/panel, rather than
# inheriting the paged run's saved reading anchor or guided cursor.
adb shell am force-stop "$PACKAGE_NAME"
adb shell pm clear "$PACKAGE_NAME" | tee evidence/pm-clear-second.txt
open_title_and_episode
configure_guided_mode "$WEBTOON_REGEX" "webtoon"
capture_guided_frames "webtoon"

# Require every camera stop on the first real content page, including the final
# panel/slice. A fixed screenshot count alone can pass while silently truncating
# the lower panels of the page.
python3 ci/validate_guided_sequence.py paged evidence/frames || fail "paged guided sequence did not capture every stop on the first content page"
python3 ci/validate_guided_sequence.py webtoon evidence/frames || fail "webtoon guided sequence did not capture every stop on the first content page"

expected_frames=$(((FRAME_COUNT + 1) * 2))
actual_frames="$(find evidence/frames -maxdepth 1 -type f -name '*-frame-*.png' | wc -l)"
if [[ "$actual_frames" -ne "$expected_frames" ]]; then
  fail "expected $expected_frames frame PNGs with matching UI/logcat, found $actual_frames"
fi
for image in evidence/frames/*-frame-*.png; do
  if [ ! -s "${image%.png}.xml" ] || [ ! -s "${image%.png}.ui-summary.txt" ] || [ ! -s "${image%.png}.logcat.txt" ]; then
    fail "frame evidence incomplete for $image"
  fi
done
echo "EVIDENCE_FRAME_COUNT=$actual_frames"

echo "PASS: Baozi source opened a live chapter; guided panel taps advanced in paged and webtoon modes."

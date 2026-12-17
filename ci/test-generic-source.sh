#!/usr/bin/env bash
# Open a title served only by the generic Baozi pack and verify its page image on API 33.
set -Eeuo pipefail
ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$ROOT"
mkdir -p evidence/generic-source
PACKAGE_NAME=com.lume.app
APK="${APK_TO_INSTALL:-}"
XML=evidence/generic-source/current.xml

fail() { echo "GENERIC_SOURCE_FAIL: $*" >&2; exit 1; }
[[ -s "$APK" ]] || fail "missing signed test APK"
adb wait-for-device
adb install -r "$APK" | tee evidence/generic-source/install.txt
adb shell pm clear "$PACKAGE_NAME" >/dev/null
adb logcat -c

dump_ui() {
  local path="${1:-$XML}"
  adb shell uiautomator dump /sdcard/lume-generic-ui.xml >/dev/null 2>&1 || return 1
  adb pull /sdcard/lume-generic-ui.xml "$path" >/dev/null 2>&1 && test -s "$path"
}
has_regex() { python3 ci/ui_tree.py has "$XML" --regex "$1" >/dev/null 2>&1; }
wait_regex() {
  local regex="$1" label="$2" i
  for ((i=1; i<=60; i++)); do
    dump_ui "$XML" || true
    dismiss_update_if_visible
    if has_regex "$regex"; then echo "GENERIC_UI_READY $label polls=$i"; return 0; fi
    sleep 2
  done
  python3 ci/ui_tree.py list "$XML" --package "$PACKAGE_NAME" > evidence/generic-source/timeout-ui.txt || true
  fail "timed out waiting for $label ($regex)"
}
tap_regex() {
  local regex="$1" label="$2" point x y
  point="$(python3 ci/ui_tree.py pick "$XML" --regex "$regex")" || fail "no tappable UI node for $label"
  read -r x y < <(python3 -c 'import json,sys; d=json.load(sys.stdin); print(d["x"], d["y"])' <<< "$point")
  echo "GENERIC_UI_TAP $label x=$x y=$y node=$point"
  adb shell input tap "$x" "$y"
}

ensure_visible_regex() {
  local regex="$1" label="$2" deadline=$((SECONDS + 35)) attempt
  for ((attempt=1; attempt<=18 && SECONDS < deadline; attempt++)); do
    dump_ui "$XML" || true
    if has_regex "$regex"; then echo "GENERIC_UI_VISIBLE $label polls=$attempt"; return 0; fi
    local swipe
    swipe="$(python3 ci/ui_tree.py scroll "$XML" --direction up --package "$PACKAGE_NAME")" \
      || fail "cannot scroll source manager while looking for $label"
    local x1 y1 x2 y2
    read -r x1 y1 x2 y2 < <(python3 -c 'import json,sys; d=json.load(sys.stdin); print(d["x1"], d["y1"], d["x2"], d["y2"])' <<< "$swipe")
    echo "GENERIC_UI_SCROLL $label from=($x1,$y1) to=($x2,$y2)"
    adb shell input swipe "$x1" "$y1" "$x2" "$y2" 350
    sleep 0.4
  done
  fail "could not reveal $label by scrolling the visible source manager"
}
dismiss_update_if_visible() {
  if has_regex '^(Lume .* (is available|已发布)|Lume .* (发布了|有新版本)|.*(发现新版本|新版本.*可用))$'; then
    capture update-prompt
    if has_regex '^(Later|later|稍后|Позже)$'; then
      tap_regex '^(Later|later|稍后|Позже)$' 'dismiss optional release prompt'
    elif has_regex '^(Skip|skip|跳过|Пропустить)$'; then
      tap_regex '^(Skip|skip|跳过|Пропустить)$' 'dismiss optional release prompt'
    else
      fail 'update prompt is visible but exposes no supported dismiss button'
    fi
    sleep 1
  fi
}
capture() {
  local name="$1"
  adb exec-out screencap -p > "evidence/generic-source/$name.png"
  dump_ui "evidence/generic-source/$name.xml" || fail "no UI dump for $name"
  adb logcat -d -v threadtime > "evidence/generic-source/$name.logcat.txt"
  test "$(stat -c '%s' "evidence/generic-source/$name.png")" -gt 12000 || fail "implausibly small screenshot: $name"
}

adb shell am force-stop "$PACKAGE_NAME" || true
adb shell am start -W -n "$PACKAGE_NAME/.MainActivity" >/dev/null
wait_regex '^(菜单|Menu)$' 'main navigation menu'
tap_regex '^(菜单|Menu)$' 'open main menu'
wait_regex '(书源|Source|Sources)' 'source manager menu item'
tap_regex '(书源|Source|Sources)' 'open source manager'
ensure_visible_regex '包子漫画（通用HTML配置）' 'bundled generic Baozi source'
tap_regex '包子漫画（通用HTML配置）' 'select generic Baozi source'
dump_ui "$XML"
source_info="$(python3 ci/ui_tree.py control "$XML" --regex '包子漫画（通用HTML配置）')" || fail 'cannot read selected state for generic Baozi source'
python3 -c 'import json,sys; d=json.load(sys.stdin); raise SystemExit(0 if d.get("checked")=="true" or d.get("selected")=="true" else 1)' <<< "$source_info" \
  || fail "generic Baozi was not selected ($source_info)"
adb shell input keyevent 4
wait_regex '^(发现|Catalog|Каталог)$' 'catalog navigation tab'
tap_regex '^(发现|Catalog|Каталог)$' 'open generic catalog'
wait_regex '一人之下' 'generic Baozi listing item'
capture catalog
python3 ci/validate_baozi_cover.py evidence/generic-source/catalog.png evidence/generic-source/catalog.xml \
  || fail 'generic Baozi catalog screenshot does not contain a real cover image'
tap_regex '一人之下' 'open generic Baozi title from its listing'
wait_regex '^(阅读|Read)$' 'generic source title Read action'
capture title-details

tap_regex '^(阅读|Read)$' 'title Read action'
wait_regex '^(设置|Settings)$' 'comic reader toolbar'
tap_regex '^(设置|Settings)$' 'reader settings'
wait_regex '^(阅读模式|Reading mode)$' 'reader mode selector'
tap_regex '^(从右向左|RTL)$' 'select paged reading mode'
adb shell input keyevent 4
wait_regex '^(设置|Settings)$' 'reader toolbar in paged mode'
for attempt in 1 2 3; do
  sleep 4
  sleep 4
  capture "reader-$attempt"
  if grep -q 'PagedImageLoad.*success' "evidence/generic-source/reader-$attempt.logcat.txt" && \
      python3 ci/validate_guided_frame.py "evidence/generic-source/reader-$attempt.png"; then
    cp "evidence/generic-source/reader-$attempt.png" evidence/generic-source/reader.png
    cp "evidence/generic-source/reader-$attempt.xml" evidence/generic-source/reader.xml
    cp "evidence/generic-source/reader-$attempt.logcat.txt" evidence/generic-source/reader.logcat.txt
    echo "GENERIC_SOURCE_EMULATOR_OK source=baozi-generic-live title=一人之下 image_load=success"
    exit 0
  fi
done
fail "generic source opened a reader but no verified page image was rendered; see evidence/generic-source/"

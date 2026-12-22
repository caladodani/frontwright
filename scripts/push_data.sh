#!/usr/bin/env bash
# Push ONLY the data folders Frontwright needs from YOUR OWN game install to a connected Android device.
# Usage: scripts/push_data.sh "/path/to/Hearts of Iron IV" [--base-only]
# Never deletes anything on the device. gfx/fonts is pushed without its CJK sub folders (chinese, japanese, korean).
set -euo pipefail
SRC="${1:-}"
if [ -z "$SRC" ] || [ ! -d "$SRC" ]; then echo "Usage: $0 <install path> [--base-only]"; exit 1; fi
DST="/sdcard/Android/data/io.cwmobile/files/gamedata"
FOLDERS=(common history map localisation/english events)
if [ "${2:-}" != "--base-only" ]; then
  FOLDERS+=(interface gfx/interface gfx/flags gfx/leaders gfx/event_pictures gfx/texticons gfx/loadingscreens gfx/maparrows map/terrain)
fi
adb get-state >/dev/null
# Git Bash: native adb.exe needs Windows style paths
tp() { if command -v cygpath >/dev/null 2>&1; then cygpath -m "$1"; else echo "$1"; fi; }
for f in "${FOLDERS[@]}"; do
  if [ ! -d "$SRC/$f" ]; then echo "Skipping missing folder: $f"; continue; fi
  parent="$(dirname "$f")"; [ "$parent" = "." ] && target="$DST" || target="$DST/$parent"
  echo "Pushing $f -> $target/"
  adb shell mkdir -p "$target"
  adb push "$(tp "$SRC/$f")" "$target/"
done
if [ "${2:-}" != "--base-only" ] && [ -d "$SRC/gfx/fonts" ]; then
  echo "Pushing gfx/fonts (top level files only) -> $DST/gfx/fonts/"
  adb shell mkdir -p "$DST/gfx/fonts"
  for file in "$SRC"/gfx/fonts/*; do
    if [ -f "$file" ]; then adb push "$(tp "$file")" "$DST/gfx/fonts/" >/dev/null; fi
  done
fi
echo "Done. Start Frontwright (press Retry if it shows the instructions screen)."

#!/bin/bash
# Which GPS/photo files on the camera's SD card are missing (or a different size) in a synced copy?
# Prints counts per folder only. Videos are listed as a total: the sync never fetches them.
#   bash tools/cardcheck.sh /media/<you>/<CARD>/HERO_IOTG /tmp/phone-footage
set -e
card=$1 copy=$2
[ -d "$card" ] && [ -d "$copy" ] || { echo "usage: bash $0 CARD/HERO_IOTG SYNCED_FOOTAGE"; exit 1; }
tmp=$(mktemp -d)
list() { (cd "$1" && find . -type f \( -iname '*.gps' -o -iname '*.jpg' -o -iname '*.jpeg' \) -printf '%p %s\n' | sort); }
list "$card" > "$tmp/card"
list "$copy" > "$tmp/copy"
echo "card: $(wc -l < "$tmp/card") GPS/photo files; synced copy: $(wc -l < "$tmp/copy")"
echo "on the card but missing or a different size in the copy (count per folder):"
comm -23 "$tmp/card" "$tmp/copy" | sed 's|/[^/]* [0-9]*$||' | sort | uniq -c | sed 's/^/  /'
[ -s "$tmp/card" ] && ! comm -23 "$tmp/card" "$tmp/copy" | grep -q . && echo "  (none: everything is synced)"
vids=$(cd "$card" && find . -type f -iname '*.mp4' -printf '%s\n' | awk '{n++; s+=$1} END {printf "%d clips, %.1f GB", n, s/1e9}')
echo "videos on the card (never synced unless requested as clips): $vids"
rm -rf "$tmp"

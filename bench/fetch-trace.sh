#!/usr/bin/env bash
# Lists or downloads one file of the Wikimedia 2019 caching dataset into data/.
#
#   bench/fetch-trace.sh text              # list available text files
#   bench/fetch-trace.sh text <filename>   # download one (~100 MB)
#   bench/fetch-trace.sh upload <filename> # download one (~1.5 GB)
set -euo pipefail

kind="${1:?usage: fetch-trace.sh text|upload [filename]}"
case "$kind" in text|upload) ;; *) echo "kind must be text or upload" >&2; exit 2 ;; esac
base="https://analytics.wikimedia.org/published/datasets/caching/2019/$kind/"

if [ $# -lt 2 ]; then
  curl -fsSL "$base" | grep -o 'href="[^"?/][^"]*"' | cut -d'"' -f2
  exit 0
fi

file="$2"
case "$file" in */*|..*) echo "filename only, no paths" >&2; exit 2 ;; esac

root="$(cd "$(dirname "$0")/.." && pwd)"
mkdir -p "$root/data"
curl -fL --retry 3 -C - -o "$root/data/$file" "$base$file"
echo "saved data/$file"

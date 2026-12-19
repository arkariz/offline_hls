#!/usr/bin/env bash
# Verifies that R8 kept the constructors offline_hls needs at runtime.
# Usage: tool/check_release_dex.sh <path-to-apk>
set -euo pipefail

# Checks: "<class descriptor>|<method name>|<signature>". Add more entries here.
CHECKS=(
  'Landroidx/work/impl/WorkDatabase_Impl;|<init>|()V'
  'Lcom/arkarizdev/offline_hls/engine/DownloadWorker;|<init>|(Landroid/content/Context;Landroidx/work/WorkerParameters;)V'
)

apk="${1:?usage: $0 <path-to-apk>}"
[[ -f "$apk" ]] || { echo "APK not found: $apk" >&2; exit 2; }

sdk="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-}}"
[[ -n "$sdk" ]] || { echo "ANDROID_HOME is not set" >&2; exit 2; }
dexdump="$(ls -d "$sdk"/build-tools/*/dexdump 2>/dev/null | sort -V | tail -n 1 || true)"
[[ -x "$dexdump" ]] || { echo "dexdump not found under $sdk/build-tools" >&2; exit 2; }

tmp="$(mktemp -d)"
trap 'rm -rf "$tmp"' EXIT
unzip -q -o "$apk" 'classes*.dex' -d "$tmp"

dump="$tmp/dump.txt"
: > "$dump"
for dex in "$tmp"/classes*.dex; do
  "$dexdump" "$dex" >> "$dump"
done

# Prints the dexdump section of one class (from its header to the next one).
class_section() {
  awk -v c="'$1'" '
    /^Class #/ { in_c = 0 }
    /Class descriptor +: / && index($0, c) { in_c = 1 }
    in_c { print }
  ' "$dump"
}

status=0
for entry in "${CHECKS[@]}"; do
  IFS='|' read -r cls name sig <<< "$entry"
  section="$(class_section "$cls")"
  if [[ -z "$section" ]]; then
    echo "MISSING: class $cls not found"
    status=1
  elif awk -v n="name          : '$name'" -v s="type          : '$sig'" '
           index($0, n) { want = 1; next }
           want && index($0, s) { found = 1 }
           want { want = 0 }
           END { exit !found }' <<< "$section"; then
    echo "OK: $cls $name$sig"
  else
    echo "MISSING: $cls $name$sig"
    status=1
  fi
done
exit "$status"

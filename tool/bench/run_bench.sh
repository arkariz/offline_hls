#!/usr/bin/env bash
# Device benchmark for offline_hls; see README.md in this directory.
#
# Usage: tool/bench/run_bench.sh <device-serial> <stream-url> [runs]
#
# Builds the example in release mode with the stream URL and status logging
# compiled in, installs it, and runs the MP4 export <runs> times (default 6).
# Each run starts from cleared app data. Prints one line per run; the first
# run is meant to be discarded as a warm-up.
set -euo pipefail

SERIAL="${1:?usage: run_bench.sh <device-serial> <stream-url> [runs]}"
URL="${2:?usage: run_bench.sh <device-serial> <stream-url> [runs]}"
RUNS="${3:-6}"
PKG="com.arkarizdev.offline_hls_example"
ROOT="$(cd "$(dirname "$0")/../.." && pwd)"
export ANDROID_SERIAL="$SERIAL"
TMP="$(mktemp -d)"
trap 'rm -rf "$TMP"' EXIT

echo "device: $(adb shell getprop ro.product.manufacturer | tr -d '\r') $(adb shell getprop ro.product.model | tr -d '\r'), Android $(adb shell getprop ro.build.version.release | tr -d '\r') (API $(adb shell getprop ro.build.version.sdk | tr -d '\r'))"
echo "stream: $URL"

(cd "$ROOT/example" && flutter build apk --release \
  --dart-define=OFFLINE_HLS_STREAM="$URL" --dart-define=OFFLINE_HLS_BENCH=true >/dev/null)
adb install -r "$ROOT/example/build/app/outputs/flutter-apk/app-release.apk" >/dev/null

# Centre of the "Export MP4" button, from the accessibility tree.
tap_export() {
  local xy=""
  for _ in 1 2 3 4 5; do
    adb shell uiautomator dump /sdcard/offline_hls_bench.xml >/dev/null 2>&1 || true
    xy="$(adb shell cat /sdcard/offline_hls_bench.xml 2>/dev/null | python3 -I -c '
import re, sys
for n in re.findall(r"<node [^>]*>", sys.stdin.read()):
    if "text=\"Export MP4\"" in n or "content-desc=\"Export MP4\"" in n:
        b = list(map(int, re.findall(r"\d+", re.search(r"bounds=\"([^\"]*)\"", n).group(1))))
        print((b[0] + b[2]) // 2, (b[1] + b[3]) // 2); break')"
    [[ -n "$xy" ]] && break
    sleep 1
  done
  [[ -n "$xy" ]] || { echo "Export MP4 button not found" >&2; exit 1; }
  adb shell input tap $xy
}

echo "run,seconds_downloading,bytes,throughput_MBps,peak_tcp_connections,peak_total_pss_kB,result"
for run in $(seq 1 "$RUNS"); do
  adb shell pm clear "$PKG" >/dev/null
  adb shell pm grant "$PKG" android.permission.POST_NOTIFICATIONS 2>/dev/null || true
  uid="$(adb shell cmd package list packages -U "$PKG" | tr -d '\r' | sed -n 's/.*uid://p')"
  adb logcat -c
  adb shell am start -n "$PKG/.MainActivity" >/dev/null
  sleep 4
  tap_export

  # Sampler on the device: established TCP sockets of the app's uid every
  # 250 ms, and the app's total PSS every second.
  adb shell "i=0; while true; do
      echo C \$(cat /proc/net/tcp /proc/net/tcp6 2>/dev/null | awk -v u=$uid '\$8==u && \$4==\"01\"' | wc -l)
      if [ \$((i % 4)) -eq 0 ]; then echo M \$(dumpsys meminfo $PKG | grep -E 'TOTAL PSS:|^ +TOTAL ' | head -1 | grep -oE '[0-9]+' | head -1); fi
      i=\$((i+1)); sleep 0.25; done" > "$TMP/samples.txt" 2>/dev/null &
  sampler=$!

  result=""
  for _ in $(seq 1 1800); do
    result="$(adb logcat -d -s flutter:I | grep -oE 'offline_hls_bench (done|failed)' | tail -1 || true)"
    [[ -n "$result" ]] && break
    sleep 1
  done
  kill "$sampler" 2>/dev/null || true
  wait "$sampler" 2>/dev/null || true
  adb logcat -d -v epoch -s flutter:I | grep 'offline_hls_bench' > "$TMP/status.txt" || true

  python3 -I - "$run" "$TMP/status.txt" "$TMP/samples.txt" "${result#offline_hls_bench }" <<'EOF'
import sys
run, status_path, samples_path, result = sys.argv[1:5]
t_first = t_last = None; total = 0
for line in open(status_path):
    parts = line.split()
    # epoch-time pid tid level tag: offline_hls_bench <phase> <receivedBytes>
    if "offline_hls_bench" not in parts: continue
    i = parts.index("offline_hls_bench")
    phase, received = parts[i + 1], int(parts[i + 2])
    t = float(parts[0])
    if phase == "downloading":
        t_first = t if t_first is None else t_first
        t_last = t
    total = max(total, received)
secs = (t_last - t_first) if t_first is not None and t_last > t_first else float("nan")
conns = [int(l.split()[1]) for l in open(samples_path) if l.startswith("C ") and l.split()[1:]]
pss = [int(l.split()[1]) for l in open(samples_path) if l.startswith("M ") and l.split()[1:]]
print(f"{run},{secs:.1f},{total},{total / secs / 1e6:.2f},{max(conns, default=0)},{max(pss, default=0)},{result or 'timeout'}")
EOF
done

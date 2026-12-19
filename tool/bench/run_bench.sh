#!/usr/bin/env bash
# Stub for the device benchmark described in README.md. It does not measure
# anything yet; fill in the TODOs for your setup.
#
# Usage: tool/bench/run_bench.sh <device-serial> <stream-url>
set -euo pipefail

SERIAL="${1:?usage: run_bench.sh <device-serial> <stream-url>}"
URL="${2:?usage: run_bench.sh <device-serial> <stream-url>}"
PKG="com.arkarizdev.offline_hls_example"

echo "device: $SERIAL"
echo "stream: $URL"
echo "package: $PKG"

# TODO 1: make the example accept the stream URL (an intent extra or a text
#         field) instead of the hard-coded Apple sample.
# TODO 2: start the job and sample, until the status reaches done or failed:
#           adb -s "$SERIAL" shell ss -tn                      # connections
#           adb -s "$SERIAL" shell dumpsys meminfo "$PKG"      # PSS
# TODO 3: compute bytes / seconds from the status stream for throughput.
# TODO 4: print one line per run and nothing that looks like a verdict.

echo "not implemented: see tool/bench/README.md" >&2
exit 2

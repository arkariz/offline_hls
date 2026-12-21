# Device benchmark

This directory describes how to measure `offline_hls` on a real device. Report
the device model and Android version with any numbers you share.

## What to measure

| Metric | How |
|---|---|
| Peak simultaneous connections | `adb shell ss -tn` (or `cat /proc/net/tcp`) sampled every 250 ms while the job is in `downloading`, filtered to the example app's UID. Take the maximum. |
| Memory | `adb shell dumpsys meminfo com.arkarizdev.offline_hls_example` sampled every second during the job. Record the peak `TOTAL PSS`. |
| Throughput | Bytes in the final status divided by the time between the first `downloading` and the last `downloading` status. Run on a fixed network and note its speed. |
| APK size delta vs FFmpeg | Build the example release APK twice, once as is and once with `ffmpeg_kit_flutter_new` added to its dependencies. Compare with `ls -l` of the APK and with `bundletool get-size total` for the `.aab`. The delta is a difference between two builds of the same app, not a property of this package alone. |

## Procedure

1. Pick a test stream that you may download and that is large enough to take at
   least a minute on your network. Use the same stream for every run.
2. Install the example in profile or release mode so debug overhead does not
   skew memory (the script does this).
3. Run `tool/bench/run_bench.sh <device-serial> <stream-url> [runs]`. It
   builds the example in release mode with the stream compiled in, clears the
   app's data before each run, taps Export MP4, samples connections and memory
   on the device, and prints one CSV line per run. Throughput is in MB/s with
   1 MB = 10^6 bytes, over the time the job spent in `downloading`.
4. Repeat at least five times, discard the first run, and report the median and
   the spread, not a single number.

## What not to conclude

- Numbers from one device and one network say nothing about others.
- A smaller APK is not evidence of better quality; the packages do different
  things (this one only remuxes).

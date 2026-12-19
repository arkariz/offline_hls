# Device benchmark

This directory describes how to measure `offline_hls` on a real device. The
results recorded below come from one device on one network. Run it yourself
on your device, and report the device model and Android version with any
numbers you share.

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

## Results

### 2026-12-19, Xiaomi POCO F4, Android 14

- Device: Xiaomi `22021211RG` (POCO F4), Android 14 (API 34), build
  `UKQ1.231207.002`, connected over USB, screen kept on.
- Network: home Wi-Fi, link speed 286 Mbps as reported by the phone; the
  speed to the CDN was not measured separately.
- Build: example release APK from this commit, Flutter 3.47.5.
- Stream: Apple `bipbop_4x3/gear4/prog_index.m3u8` (181 MPEG-TS segments,
  1800 s, 338,711,892 bytes), MP4 export.
- Command: `tool/bench/run_bench.sh <serial> <stream-url> 6`.

| Run | Downloading (s) | Throughput (MB/s) | Peak TCP connections | Peak TOTAL PSS (kB) |
|---|---|---|---|---|
| 1 (warm-up, discarded) | 30.9 | 10.95 | 4 | 146,977 |
| 2 | 19.1 | 17.73 | 4 | 163,423 |
| 3 | 25.5 | 13.29 | 4 | 165,961 |
| 4 | 22.8 | 14.87 | 4 | 165,235 |
| 5 | 16.5 | 20.52 | 4 | 165,116 |
| 6 | 19.6 | 17.25 | 4 | 163,797 |

Runs 2 to 6: median throughput 17.25 MB/s (13.29 to 20.52), median peak PSS
165,116 kB (163,423 to 165,961). Peak connections were 4 in every run, which
is the downloader's look-ahead of four segments. The PSS is the whole example
app (Flutter engine, `video_player` and UI included), not the plugin alone.
Throughput depends mostly on the network and the CDN; it varied by half
between runs on the same Wi-Fi.

**APK size.** The example release APK as it is, and with
`ffmpeg_kit_flutter_new` 6.0.0 added to its dependencies and imported
(`flutter build apk --release`, same commit):

| Build | Without FFmpeg | With `ffmpeg_kit_flutter_new` | Delta |
|---|---|---|---|
| Universal APK | 47,449,278 bytes | 201,219,572 bytes | +153,770,294 bytes |
| `--split-per-abi`, arm64-v8a | 17,751,823 bytes | 65,788,128 bytes | +48,036,305 bytes |

This is the difference between two builds of the same app, not the size of
either package alone. `bundletool` was not installed, so no `.aab` download
size was measured.

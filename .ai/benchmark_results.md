# Benchmark results

Measured with the procedure in
[`tool/bench/README.md`](../tool/bench/README.md).

## 2026-12-19, Xiaomi POCO F4, Android 14

- Device: Xiaomi `22021211RG` (POCO F4), Android 14 (API 34), build
  `UKQ1.231207.002`, connected over USB, screen kept on.
- Network: home Wi-Fi, link speed 286 Mbps as reported by the phone; the
  speed to the CDN was not measured separately.
- Build: example release APK from commit `d86551a`, Flutter 3.47.5.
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

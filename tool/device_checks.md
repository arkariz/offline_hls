# Device-only checks

The JVM tests cover the download engine up to the stream that is handed to the
remux step. Three things cannot run on the JVM and have to be checked on a real
device (or an emulator): the `MediaMuxer` remux, killing the process for real,
and the foreground notification. Run these locally; CI does not.

Replace `<serial>` with the output of `adb devices`. The example app's package
is `com.arkarizdev.offline_hls_example`. The flutter SDK used by this repository
is 3.47.5.

## 1. Run the example

```bash
cd example
flutter run -d <serial>
```

Tap **Export MP4**. Expect the status line to go through `queued`,
`downloading` (with a growing byte count), `muxing`, `done`. On Android 13 and
later the progress notification only shows if you grant the notification
permission in the system settings for the app; the download runs either way.

## 2. The MP4 plays

The output path is shown in the `done` status; for the example it is
`app_flutter/bipbop.mp4` in the app's private storage.

```bash
adb -s <serial> exec-out run-as com.arkarizdev.offline_hls_example \
  cat app_flutter/bipbop.mp4 > /tmp/bipbop.mp4
ffprobe -v error -show_entries stream=codec_type,codec_name,duration \
  -of default=nw=1 /tmp/bipbop.mp4
```

`ffprobe` is only a local inspection tool here, not a dependency of the
package. Expect one `video` and one `audio` stream and a duration of about the
stream's length. Then open `/tmp/bipbop.mp4` in any player and check that
picture and sound are in sync and that seeking works. Also check there is no
`bipbop.mp4.part` left next to the file:

```bash
adb -s <serial> shell run-as com.arkarizdev.offline_hls_example ls -l app_flutter
```

## 3. Process death

`am kill` only kills the process of an app that is in the background, which is
what the system does under memory pressure. Do **not** use `am force-stop`: it
also cancels the app's scheduled WorkManager work, so it does not model
process death.

While the worker runs, the app holds a foreground service, and `am kill` does
nothing (the process keeps its pid; see the results below). Once the job is
done it works. To kill the process during a download, send SIGKILL as the
low-memory killer does; this needs a debuggable build (`flutter run` or a
debug APK):

```bash
adb -s <serial> shell run-as com.arkarizdev.offline_hls_example \
  kill -9 $(adb -s <serial> shell pidof com.arkarizdev.offline_hls_example)
```

1. Start the job in the example and wait until the byte count is above zero.
2. Put the app in the background: `adb -s <serial> shell input keyevent KEYCODE_HOME`.
3. Kill the process with the `kill -9` command above, then check:

   ```bash
   adb -s <serial> shell pidof com.arkarizdev.offline_hls_example   # prints nothing, or a new pid
   ```

4. Wait. WorkManager restarts the worker; check with
   `adb -s <serial> logcat -d | grep -i workmanager`.
5. Open the app again. The status should be `downloading` or `done`, never
   restart from byte 0 (watch `receivedBytes`), and the final MP4 should play as
   in check 2.

Repeat the kill a few times in the same job, including once while the phase is
`muxing` (use a longer stream to catch it).

## 4. Network loss

```bash
adb -s <serial> shell svc wifi disable ; adb -s <serial> shell svc data disable
# phase becomes waitingNetwork
adb -s <serial> shell svc wifi enable ; adb -s <serial> shell svc data enable
# the job continues without a tap
```

## 5. Encrypted local HLS

In the example, tap **Save encrypted** and wait for `done`.

**Keystore wrap and unwrap.** The Keystore implementation cannot run on the
JVM. Tap **Play offline** after the save: playback only works if the content
key was wrapped at save time and unwrapped for the key request. Then kill the
process as in check 3, reopen the app, and tap **Play offline** again: this
unwraps with a fresh process. Watch `adb logcat -d | grep -iE "keystore|offline_hls"`
for errors.

**Playback.** The example plays `playbackUrl` with `video_player`. Check that
picture, sound and seeking work. If playback fails immediately, check that the
app allows cleartext HTTP to `127.0.0.1` (the example's
`network_security_config.xml`).

**Nothing playable on disk.** Pull the asset directory and inspect it:

```bash
adb -s <serial> shell run-as com.arkarizdev.offline_hls_example \
  ls -lR no_backup/offline_hls_assets
adb -s <serial> exec-out run-as com.arkarizdev.offline_hls_example \
  tar -c -C no_backup offline_hls_assets > /tmp/assets.tar
mkdir -p /tmp/assets && tar -xf /tmp/assets.tar -C /tmp/assets
ffprobe -v error /tmp/assets/offline_hls_assets/*/seg-0.ts.enc   # must NOT identify a video stream
```

`ffprobe` should report an error or no streams for the `.enc` segments, and
there must be no `.ts`, `.mp4` or `key` file in the directory.

**Expiry.** Change the example's `expiresIn` to `const Duration(minutes: 1)`,
save, wait two minutes, and tap **Play offline**: expect an
`OfflineHlsException(asset_expired)` and the asset directory gone. To see the
410 itself, start playback, put the device clock forward past the expiry
(Settings, or `adb shell su 0 date ...` on a rooted emulator), and seek: the
player errors with HTTP 410 and the directory is deleted.

**Token.** With playback running, `adb shell` into the device and request the
same URL without the token or with a wrong one
(`adb shell "curl -s -o /dev/null -w '%{http_code}' http://127.0.0.1:<port>/x/y/index.m3u8"`,
if `curl` exists on the image): expect 404.

## 6. JVM suite for reference

```bash
cd example/android
./gradlew :offline_hls:testDebugUnitTest
```

Needs `ANDROID_HOME` pointing at an Android SDK with platform 36.

## Results

### 2026-12-19, Android Emulator, API 37

- Device: Android Emulator 37.2.12, AVD `medium_phone`, system image
  `google_apis_playstore/arm64-v8a`, model `sdk_gphone64_arm64`, Android 17
  (API 37), build `CE2A.260420.051.A2`. Host: macOS on Apple silicon.
- Flutter 3.47.5, AGP 9.1.0, commit `dd5828d` plus the fix described under
  check 8.
- No physical device was available, and no emulator image for an older API
  level was installed, so every result below is from this one emulator.
- Stream: the example's Apple `bipbop_4x3/gear1` stream (181 segments,
  1800 s, 52,352,924 bytes of MPEG-TS).
- Tools used only for inspection on the host: `ffprobe`/`ffmpeg`, `openssl`,
  `curl`, and a small throttling HTTPS `CONNECT` proxy (set as the emulator's
  global proxy) to slow the download and count the bytes it carried. A few
  checks used a temporary, uncommitted change to the example (print the
  `playbackUrl`, a "Seek +5 min" button, a button that plays the exported MP4
  with `VideoPlayerController.file`, and a 1-minute `expiresIn`).

| # | Check | Result |
|---|---|---|
| 1 | MP4 remux, and the MP4 plays | Pass |
| 2 | Real process kill mid-download, resume without refetching | Pass, with a correction to the procedure (`am kill` does nothing while the worker runs) |
| 3 | WorkManager foreground notification | Pass |
| 4 | Android Keystore wrapping (`offline_hls_master`) | Pass |
| 5 | Encrypted asset plays through `video_player` from `playbackUrl()` | Pass, with a new limit: a device HTTP proxy breaks it |
| 6 | Expired asset answers 410 and its directory is deleted | Pass |
| 7 | Pulled asset directory is not playable, no raw key | Pass |
| 8 | Build the example APK | Debug: pass. Release: **failed** (startup crash), fixed, now pass |
| – | Network loss (section 4 above) | Pass |

**1. MP4 remux.** Export MP4 went `queued`, `downloading`, `muxing`, `done`
in about 20 s. `app_flutter/bipbop.mp4` is 50,764,054 bytes and no `.part`
file remains. `ffprobe`: `h264` 400x300, 1799.93 s, 53,945 frames; `aac`
22,050 Hz, 1799.92 s; both start at 0. A full `ffmpeg -f null` decode reports
no errors. Frames extracted at 5 s, 900 s and 1790 s show the burned-in frame
counter at the matching frame (e.g. 053647 at 1790 s). On the device the file
plays in `video_player` (`VideoPlayerController.file`) with an active audio
track (`dumpsys audio`: `AudioTrack ... state:started`, 22,050 Hz) and seeks
to the last frame (053944). Google Photos and Chrome on this emulator image
could not play it, but they could not play an `ffmpeg -c copy` remux of the
same stream either, so that is the emulator image, not the file.

**2. Process death.** `adb shell am kill` while the worker was running left
the process alive (same pid). It only works after the foreground service has
stopped. The procedure above now uses `run-as ... kill -9` instead. With the
download slowed to roughly 1 MB/s through the proxy:

- Kill 1 at about 18.7 MB received: a new process started at once,
  WorkManager logged `Moving WorkSpec (...) to the foreground`, and 5 s later
  `hls-state.json` had `nextIndex` 96 at 27,750,116 bytes, then kept growing;
  it never went back to 0.
- Kill 2 during `muxing`: a 0-byte `bipbop.mp4.part` stayed behind and the
  process stayed dead for about 3 min 20 s (JobScheduler backoff). Then the
  worker ran again, the phase went from `muxing` to `done`, and the `.part`
  was replaced by `bipbop.mp4`.
- The proxy carried 52,581,665 bytes in total for 52,352,924 bytes of media.
  The difference (about 230 KB) is the playlist and TLS overhead; refetching
  even the 18.7 MB from before the first kill would have shown up here.
- `ffmpeg -map 0 -c copy -f md5` of the killed run's MP4 equals that of an
  uninterrupted run (`8e6856052b69fff9dc8b5e00d045801b`): the same packets.
  The files are not byte-identical (container layout differs), which is
  expected.

Reproduce: debug build, throttle the network (or use a longer stream), start
Export MP4, `input keyevent KEYCODE_HOME`, then the `kill -9` command above
once while downloading and once while `muxing`.

**3. Foreground notification.** With `POST_NOTIFICATIONS` granted,
`dumpsys notification` shows, while the job runs, a notification on channel
`offline_hls_downloads` with flags
`ONGOING_EVENT|ONLY_ALERT_ONCE|NO_CLEAR|FOREGROUND_SERVICE`, title
`bipbop-encrypted`, progress 404/1000. When the job is done it is replaced by
`Download finished` / `bipbop.mp4` (`AUTO_CANCEL`). Not checked: the run with
the permission denied.

**4. Keystore.** `asset.json` holds a 44-byte `wrappedKey` (12-byte IV,
16-byte ciphertext, 16-byte GCM tag). Playback worked right after saving and
again in a new process (the app reinstalled with `install -r`, which keeps the
data and kills the process). The 16-byte key the server serves decrypts the
stored segments (check 5), so wrap and unwrap round-trip through
`AndroidKeyStore`. No Keystore errors in logcat. Not checked: whether the key
is in StrongBox or TEE (an emulator has neither).

**5. Playback.** `playbackUrl()` returned
`http://127.0.0.1:<port>/<32-hex token>/<sha256(id)>/index.m3u8`; the example
played it with picture and sound, and seeking from 00:00:07 to 00:10:16 worked.
Through `adb forward` to the loopback port: wrong or missing token 404, `POST`
405, playlist 200 (`#EXT-X-KEY:METHOD=AES-128,URI="key"`), `key` 200 with 16
bytes. Segments 0, 100 and 180 fetched from the server and decrypted with
`openssl aes-128-cbc` (IV = media sequence number) are byte-identical to the
source segments from Apple's server.

New limit found: when the device has an HTTP proxy configured (here the
global proxy, `settings put global http_proxy`), ExoPlayer sends the
`127.0.0.1` requests to the proxy, because the system proxy selector does not
exempt loopback addresses unless they are in the proxy's bypass list.
Playback then fails (here with HTTP 405 from the test proxy):

```
E ExoPlayerImplInternal: Caused by: ...HttpDataSource$InvalidResponseCodeException: Response code: 405
E flutter : PlatformException(VideoError, Video player had error ... Source error, null, null)
```

Reproduce: set a global or Wi-Fi proxy without `127.0.0.1` in the bypass list,
then Play offline. Documented in the README; not changed in code.

**6. Expiry.** With `expiresIn: Duration(minutes: 1)` (temporary change):
`asset.json` has `expiresAt - createdAt` = 60 s. Playback started before the
expiry; after it, a request for the playlist answered **410**, the asset
directory (184 files) was gone immediately afterwards, and the next request
answered 404. In a second run, tapping Play offline more than a minute after
`done` showed
`OfflineHlsException(asset_expired): Asset 'bipbop-expiry' has expired and was deleted.`
and the directory was gone. The clock was not changed (the Play Store image
cannot be rooted); the short expiry gives the same 410 path.

**7. Nothing playable on disk.** The asset directory contains only
`asset.json`, `playlist.json`, `progress.json` and `seg-0.ts.enc` to
`seg-180.ts.enc`; no `.ts`, `.mp4`, `.m3u8` or `key` file. After pulling it
with `tar`, `ffprobe` reports `Invalid data found when processing input` for
`seg-0.ts.enc` and `seg-100.ts.enc`, and `ffmpeg -f mpegts` cannot find codec
parameters. The raw 16-byte key does not occur in any pulled file, neither as
bytes, hex nor base64.

**8. Build.** `flutter build apk --debug` succeeds. `flutter build apk
--release` also succeeds, but the **release app crashed at startup**:

```
E AndroidRuntime: java.lang.RuntimeException: Unable to get provider androidx.startup.InitializationProvider
E AndroidRuntime: Caused by: java.lang.NoSuchMethodException: androidx.work.impl.WorkDatabase_Impl.<init> []
```

Cause: WorkManager 2.10.x depends on Room 2.6.1, whose consumer rule
`-keep class * extends androidx.room.RoomDatabase` keeps the class but not its
constructor; R8 full mode (the default since AGP 8; the example uses AGP 9.1)
removes it. WorkManager 2.10.1 to 2.10.5 still use Room 2.6.1. Fix: the plugin
now ships `android/consumer-rules.pro` with Room 2.7's rule
(`-keep class * extends androidx.room.RoomDatabase { void <init>(); }`),
referenced through `consumerProguardFiles`. After the fix the release APK
starts, exports the MP4, saves the encrypted asset and plays it through
`video_player`. R8 behaviour cannot be tested on the JVM, so there is no unit
test for it; `flutter analyze`, `flutter test` (10) and
`:offline_hls:testDebugUnitTest` (73) pass after the change. The process-kill
check was not repeated on the release build (`run-as` needs a debuggable app).

**Network loss.** With the download running, `svc wifi disable` and
`svc data disable` moved the phase to `waitingNetwork`; after enabling both,
the job continued without a tap and finished.

Still open: a physical device, an older API level (29 to 33), the
notification with the permission denied, the clock-change route to the 410,
and the process-kill check on a release build.

### 2026-12-19, Xiaomi POCO F4 (Android 14) and Android Emulator (API 29)

- Physical device: Xiaomi `22021211RG` (POCO F4, Qualcomm), Android 14
  (API 34), build `UKQ1.231207.002`, not rooted, connected over USB.
- Emulator: AVD `offline_hls_api29`, system image
  `system-images;android-29;google_apis;arm64-v8a`, model
  `Android SDK built for arm64`, Android 10 (API 29), build
  `QSR1.211112.011`. This image allows `adb root`, which the clock and
  release-build checks below needed. Host: macOS on Apple silicon.
- Flutter 3.47.5, AGP 9.1.0, commit `d25adb6` plus the changes listed under
  "Fixes" below; the checks were repeated after each fix.
- Same stream and inspection tools as the API 37 run. The temporary example
  changes (print the `playbackUrl`, "Seek +5 min", play the exported MP4) were
  used again and are not committed.

| # | Check | Xiaomi, API 34 | Emulator, API 29 |
|---|---|---|---|
| 1 | MP4 remux, and the MP4 plays | **Failed** (`mux_failed`), fixed, now pass | Pass for video; audio timestamps **wrong**, fixed, now pass |
| 2 | Process kill mid-download and mid-mux, no refetch | Pass (debug build) | Pass, debug and release builds |
| 3 | Foreground notification | Pass; with the permission revoked the job still runs | Pass |
| 4 | Keystore wrapping, unwrap in a fresh process | Pass | Pass |
| 5 | Encrypted asset plays from `playbackUrl()` | Pass, also with a device HTTP proxy set (after the fix) | Pass, also with a device HTTP proxy set |
| 6 | Expired asset answers 410, directory deleted | Not repeated | Pass by moving the clock 8 days ahead; see the note |
| 7 | Pulled asset directory not playable, no raw key | Pass | Pass |
| 8 | Build the example APK | Debug and release pass; release dex check passes | Debug and release pass |
| – | Network loss | Pass; the phase showed `queued`, not `waitingNetwork` | Not run |

**Fixes made in this round.**

- *AVC codec data on Qualcomm (check 1, Xiaomi).* Export failed every time
  with `mux_failed`; logcat showed `E Utils: csd0 too small` and, at stop,
  `E MPEG4Writer: Missing codec specific data`. This device's `MediaExtractor`
  returns the H.264 SPS and PPS together in `csd-0` and no `csd-1`, and
  `MediaMuxer` builds the `avcC` box only from the pair. `Mp4Remuxer` now
  splits such a `csd-0` into SPS (`csd-0`) and PPS (`csd-1`) before
  `addTrack` (`AvcCsd`, tested in `AvcCsdTest` with the bytes from this
  device).
- *AAC timestamps on API 29 (check 1, emulator).* The MP4 had all 53,945
  video packets identical to the API 37 reference, but audio frames 3 to 5
  shared one timestamp and every later frame was 87 ms (two frames) early;
  `ffmpeg` warned `non monotonically increasing dts`. The remuxer only bumped
  equal timestamps by 1 µs. `Mp4Remuxer` now spaces AAC frames that arrive
  more than half a frame early by one frame duration (`AudioTiming`, tested in
  `AudioTimingTest`). After the fix the audio of both devices' MP4s matches
  the source segment's timestamps within 0.02 ms, the API 29 MP4 decodes with
  no warnings, and the Xiaomi video packets are unchanged.
- *Device HTTP proxy (check 5).* Fixed as described in the README: the
  plugin installs a `ProxySelector` that sends loopback addresses direct. With
  a global proxy set on both devices, playback worked and the proxy carried
  0 bytes during playback.

**1. MP4.** Xiaomi, after the fix: 50,766,985 bytes; `h264` 53,946 frames,
1799.9986 s; `aac` 38,760 frames, 1800.0109 s. All 53,945 video packets match
the API 37 MP4 byte for byte (`framemd5`); this device's extractor adds one
final frame. It plays in `video_player` and seeks to the last frame (053945).
`ffmpeg` notes the vendor metadata box `com.video.file.type` and one truncated
SEI, neither of which affects playback. Emulator API 29, after the fix: video
packets identical to the API 37 reference, audio as above.

**2. Process death.**

- Xiaomi (debug build, `run-as ... kill -9`): kill 1 at 8,088,888 bytes
  (segment 28); a new process resumed at once. Kill 2 during `muxing`; the
  process stayed dead about 3.5 min, then the job finished `done`. The app's
  received bytes from `dumpsys netstats` (per UID) rose by 55,899,924 for
  52,352,924 bytes of media; the 3.5 MB difference is in-flight segments and
  TLS, well below the 8 MB a refetch would add. The MP4 is identical to a run
  without kills. (A global proxy cannot count bytes here: the process
  restarted by WorkManager did not use it.)
- Emulator, debug build (`adb root`, `kill -9`): kill at 8,379,348 bytes and
  again during `muxing`; done, and the proxy carried 52,816,631 bytes.
- Emulator, **release** build (`adb root`, `kill -9`): kill at 11,581,176
  bytes; the app reopened 25 s later and the job finished `done`; the proxy
  carried 53,420,824 bytes, so the first 11.6 MB were not fetched again. This
  closes the release-build gap from the API 37 run.

**3. Notification.** Both devices showed the foreground notification with the
job id and progress, then "Download finished". On the Xiaomi with
`POST_NOTIFICATIONS` revoked, `SystemForegroundService` still ran and Save
encrypted finished `done`; whether anything appeared in the shade was not
checked.

**4 and 7. Keystore and pulled files.** On both devices `asset.json` holds a
44-byte `wrappedKey`. The directory pulled with `run-as ... tar` has 184
files: `asset.json`, `playlist.json`, `progress.json` and `seg-N.ts.enc`.
`ffprobe` rejects the segments (`Invalid data found when processing input`).
The 16-byte key, fetched from the loopback server for comparison, is not in
any pulled file as raw bytes, hex or base64. Wrong token: 404; POST: 405.
Segments served by the loopback server, decrypted with that key, are
identical to the source segments. After `kill -9` the app was reopened and
Play offline worked in the new process, so the key was unwrapped from the
Keystore.

**5. Playback.** Plays with audio on both devices; on the Xiaomi, seeking
10 minutes in works. The API 29 emulator draws a noise stripe at the right edge of the
video; the same asset is clean on the Xiaomi and on API 37, so it is the
emulator's decoder.

**6. Expiry (API 29, clock route).** With `auto_time` off, the clock was set
8 days ahead while the asset (7-day expiry) was playing. On the next seek the
player stopped with a source error and the asset directory (184 files) was
deleted. The error the player reported was **404**, not 410: the first
request after expiry got the 410 and deleted the files, the player retried,
and the retry found no asset. So an app that checks the error after a
mid-playback expiry sees the asset as missing, not as expired. The clock was
restored afterwards.

**Network loss (Xiaomi).** Wi-Fi and mobile data were turned off at 6.6 MB.
The phase stayed `queued` for the 20 s without a network, then the job
continued without a tap and finished `done` 21 s after the network returned.
WorkManager stopped the worker as soon as Wi-Fi dropped; the phase is decided
once at that moment, when mobile data was probably still the default network,
and is not updated while the job waits. Only the label is affected.

**8. Builds.** `flutter build apk --release` passes, and
`tool/check_release_dex.sh` finds the `WorkDatabase_Impl` and
`DownloadWorker` constructors (CI runs the same check). The release APK
installed on both devices ran Export MP4, Save encrypted and Play offline.

Still open: an Android 11 to 13 device, a physical device other than this
Xiaomi, the 410 route on a physical device, and seeing the notification in
the shade with the permission denied. The phase shown during a network
outage, and the 404 after a mid-playback expiry, are recorded above and were
left as they are.

### 2026-12-19, follow-up: waiting phase and expiry marker

Same Xiaomi (Android 14) and API 29 emulator as above, after the two changes
in the CHANGELOG (the plugin follows the default network while attached, and
an expired asset leaves a marker). JVM suite: 95 tests pass.

- **Network loss, Xiaomi.** Wi-Fi and mobile data off at 6.4 MB: `status.json`
  and the example's status showed `waitingNetwork` within 4 s and kept it for
  the whole 40 s outage; after enabling both the job finished `done` without a
  tap. Before the change it showed `queued`.
- **Expiry during playback, API 29.** Played an asset with a 7-day expiry,
  moved the clock 8 days ahead, seeked: the player stopped with HTTP 410, the
  asset directory held only `expired`, and Play offline then threw
  `asset_expired`. The first attempt still logged one 404 next to the 410: a
  concurrent segment request found the files gone before the marker was
  written. The marker is now written before the files are deleted, and a
  lookup that fails re-checks it; two repeat runs logged only 410. Saving the
  same id again after Remove worked.

This closes the two items left as they were in the previous section.

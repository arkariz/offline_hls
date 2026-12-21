# Device-only checks

The JVM tests cover the download engine up to the stream that is handed to the
remux step. Some things cannot run on the JVM and have to be checked on a real
device (or an emulator): the `MediaMuxer` remux, the real MediaStore, killing
the process for real, network changes, and the foreground notification. Run these locally; CI does not.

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
nothing (the process keeps its pid). Once the job is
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

## 6. Gallery and audio export

In the example, tap **Save to gallery**, then **Save audio** when it is done.
Expect `output: content://media/...` in the status, the video in the gallery
app and the audio in a music app, without a permission dialog.

```bash
adb -s <serial> shell ls -la /sdcard/Movies/offline_hls /sdcard/Music/offline_hls
adb -s <serial> pull /sdcard/Movies/offline_hls/bipbop.mp4 /tmp/gallery.mp4
```

There must be one file per finished job and no `.pending-*` file. Compare the
result with the source instead of only playing it. Count the packets of both,
and compare the distance between the first video and the first audio time:

```bash
for t in v a; do ffprobe -v error -select_streams $t -count_packets \
  -show_entries stream=nb_read_packets,start_time,duration -of csv=p=0 /tmp/gallery.mp4; done
```

**Process death while saving.** Use a stream of several minutes, tap **Save to
gallery**, press home, and kill the process as in check 3 once
`no_backup/offline_hls_jobs/*/gallery.json` exists. While the process is dead
there may be a `.pending-*` file (an empty file on Android 10). When the job
is done there must be exactly one item and no pending one.

**Separate audio.** Run the example with a video playlist that has no sound
and its audio playlist, for example Apple's fMP4 stream:

```bash
B=https://devstreaming-cdn.apple.com/videos/streaming/examples/img_bipbop_adv_example_fmp4
flutter run -d <serial> --dart-define=OFFLINE_HLS_STREAM=$B/v2/prog_index.m3u8 \
  --dart-define=OFFLINE_HLS_AUDIO=$B/a1/prog_index.m3u8
```

Expect 18000 video and 28127 audio packets, with the first picture 77 ms after
the first sound.

**Notification.** Grant the notification permission. The progress and the
finished notification show `Bipbop example`.

## 7. Unmetered networks only

Needs mobile data and Wi-Fi. Start a long download on Wi-Fi with **Unmetered
networks only** on, then:

1. `adb -s <serial> shell svc wifi disable`. The phase becomes
   `waitingNetwork` although mobile data works, and the byte count stands
   still.
2. Force-stop and reopen the app: the switch is still on.
3. Turn the switch off: the download continues on mobile data from where it
   was. Turn it on again while it runs: back to `waitingNetwork`.
4. `adb -s <serial> shell svc wifi enable`: the job finishes without a tap.

## 8. Automated tests on a device

```bash
cd example/android
./gradlew :offline_hls:connectedDebugAndroidTest
```

These check the remux against reference timestamps (discontinuities, separate
audio, audio only) and the real MediaStore. Run them on Android 10 and on a
recent version; their extractors behave differently.

Repeat checks 1, 2 and 6 with a release build (`flutter build apk --release`),
and run `tool/check_release_dex.sh` on it.

## 9. JVM suite for reference

```bash
cd example/android
./gradlew :offline_hls:testDebugUnitTest
```

Needs `ANDROID_HOME` pointing at an Android SDK with platform 36.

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

## 6. JVM suite for reference

```bash
cd example/android
./gradlew :offline_hls:testDebugUnitTest
```

Needs `ANDROID_HOME` pointing at an Android SDK with platform 36.

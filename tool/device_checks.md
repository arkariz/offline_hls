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

1. Start the job in the example and wait until the byte count is above zero.
2. Put the app in the background: `adb -s <serial> shell input keyevent KEYCODE_HOME`.
3. Kill the process:

   ```bash
   adb -s <serial> shell am kill com.arkarizdev.offline_hls_example
   adb -s <serial> shell pidof com.arkarizdev.offline_hls_example   # prints nothing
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

## 5. JVM suite for reference

```bash
cd example/android
./gradlew :offline_hls:testDebugUnitTest
```

Needs `ANDROID_HOME` pointing at an Android SDK with platform 36.

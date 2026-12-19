# offline_hls example

Exports Apple's public `bipbop` HLS test stream to an MP4 in the app's documents
directory and shows the job's status. Pause, resume and remove are wired to the
buttons.

```bash
flutter run -d <android-device>
```

Android only. For the checks that need a device (MP4 playback, killing the
process) see [`../tool/device_checks.md`](../tool/device_checks.md).

# offline_hls example

Downloads Apple's public `bipbop` HLS test stream and shows the job's status.

- **Save encrypted** keeps it as encrypted local HLS, and **Play offline**
  plays it with `video_player` through the plugin's local server (Android and
  iOS).
- **Export MP4** writes one MP4 to the app's documents directory (Android).
- **Pause**, **Resume** and **Remove** control the running job.

```bash
flutter run
```

The Android app shows the setup a real app needs: `minSdk` 29 and a network
security config that allows `127.0.0.1`. The iOS app sets
`NSAllowsLocalNetworking` in `Info.plist`.

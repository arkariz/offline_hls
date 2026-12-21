# iOS simulator notes

What was run for the first iOS version, and what was not.

**Not verified on a device.** The engine and the loopback server are tested
with XCTest on a simulator. The example app was also run on an iPhone 17
simulator (iOS 27.0): it downloaded Apple's `bipbop` gear1 stream, played it
back with `AVPlayer` through the loopback server (no `Range` support was
needed), and after `simctl terminate` in the middle of a download the
relaunched app finished the job, also when the app was reinstalled in between
so that its data container moved (as an app update does). Not tried: the system
relaunching the app to deliver background downloads, behaviour with the device
locked, a force-quit from the app switcher, and anything on a physical device.

## Data container moves

Found on the simulator: after a reinstall the engine kept writing segments to
the old data container, because it read absolute paths back from disk. Asset
paths are now derived from the job id on every launch.

# CarWithin for Android · Xiaomi CarWith + ZEEHO AE4i Pro+

**English** · [简体中文](README.md)

[![Android APK](https://github.com/littleming1025/CarWithin/actions/workflows/android.yml/badge.svg)](https://github.com/littleming1025/CarWithin/actions/workflows/android.yml) [![Android 8.0+](https://img.shields.io/badge/Android-8.0%2B%20(API%2026)-3ddc84)](#download) [![Upstream iOS 1.0.8](https://img.shields.io/badge/upstream-iOS%201.0.8-blue)](https://github.com/xmz28/CarWithin/releases/tag/v1.0.8) [![License](https://img.shields.io/badge/license-see%20LICENSE-blue)](LICENSE)

A fork of [xmz28/CarWithin](https://github.com/xmz28/CarWithin). The Android port now carries two independent switches: how the phone talks CarLife (**Xiaomi CarWith 4.1**) and which dashboard it drives (**ZEEHO AE4i Pro+ 6.2"**). With both left at their defaults the app behaves exactly like upstream.

## Download

| | Link | Notes |
| --- | --- | --- |
| **Latest build** | **[CarWithin-xiaomi.apk](https://github.com/littleming1025/CarWithin/releases/download/android-latest/CarWithin-xiaomi.apk)** | Rebuilt on every push, fixed file name, always the newest |
| All builds | [Releases](https://github.com/littleming1025/CarWithin/releases) | Archived by version, older versions stay downloadable |
| Upstream project | [xmz28/CarWithin/releases](https://github.com/xmz28/CarWithin/releases) | Official Android and iOS releases |

Install: open the APK on the phone and follow the prompts to allow unknown sources. Minimum Android 8.0 (API 26). All builds use the same fixed signing certificate, so an older version can be overwritten without uninstalling.

Checksums: each release includes `sha256.txt`; the version name is also shown under Settings → About.

Upstream iOS is at **1.0.8**: refreshed first-ride still-frame plus SQ size negotiation, lower-latency Ninebot 4.3-inch frames, a ZEEHO AE4i Pro+ disconnect fix, and AE5i Pro plus ten experimental dashboard profiles. See the [upstream 1.0.8 notes](https://github.com/xmz28/CarWithin/releases/tag/v1.0.8). This fork's Android branch keeps its own adaptation notes.

For iOS (local CarPlay, browser receiver, wireless CarLife, AirPlay), see the [upstream repository](https://github.com/xmz28/CarWithin).

## The two switches

| Switch | Where | Default | What it changes |
| --- | --- | --- | --- |
| Phone link | Settings → Phone link | OPPO Car+ (upstream flow) | CarLife handshake, which vehicle app is launched |
| Dashboard output | Dashboard → Current output | Ninebot 5" (upstream) | Dashboard protocol, codec, size, frame rate, frame pulling |

- Both default = upstream behaviour, identical to the official build.
- Phone link = "Xiaomi CarWith 4.1": only the handshake changes (`0x18027` stats, `0x1804C` admission, `0x18051` feature table, RSA-2048 + AES-128), entry `com.miui.carlink`.
- Dashboard = "ZEEHO AE4i Pro+ 6.2\"": only the dashboard side changes (2048×968 report answered with 1024×484 low-load stream, per-frame pulling, GPU passthrough, 30/45/60 fps pacing, key capture).
- Any combination works: an OPPO phone can drive the ZEEHO unit, a Xiaomi phone can drive Ninebot/Tailing.

## Why it is fast enough now

The old path moved every frame through YUV → int[] → Bitmap → Canvas → texture on the CPU, costing 15–25 ms per 1024×484 frame (15–25 fps). Now CarLife's H.264 decodes straight into the encoder's Surface and a GL pass samples it onto the display — no CPU pixel copies. 30 fps is the floor; 45/60 depends on what the phone actually negotiates.

Audio and steering-wheel keys are covered too: "Keep audio on phone" pins the call route to the phone speaker and disables Bluetooth SCO while mirroring, and keys are captured first, then mapped to CarLife touch events.

See [android/README.en.md](android/README.en.md) for details and logs.

## Build it yourself

```bash
cd android
./gradlew testDebugUnitTest assembleDebug   # JDK 21 and Android SDK Platform 37
# output: android/app/build/outputs/apk/debug/app-debug.apk
```

CI signs with a fixed keystore from repository secrets (`CARWITHIN_KEYSTORE_B64` and three companions); without those variables a local build falls back to AGP's default debug key.

## Credits

| Repository | URL |
| --- | --- |
| Original project by xmz28 | <https://github.com/xmz28/CarWithin> |
| This fork | <https://github.com/littleming1025/CarWithin> |

Thanks to xmz28 for open-sourcing CarWithin. The Ninebot dashboard work references [xiaolu5hao/CarNine](https://github.com/xiaolu5hao/CarNine). Third-party notices: [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md).

## License

Same as upstream — see [LICENSE](LICENSE) and [THIRD_PARTY_NOTICES.txt](THIRD_PARTY_NOTICES.txt).


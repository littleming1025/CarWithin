# CarWithin 安卓适配版 · 小米 CarWith + 极核 AE4i Pro+

**简体中文** · [English](README.en.md)

[![Android APK](https://github.com/littleming1025/CarWithin/actions/workflows/android.yml/badge.svg)](https://github.com/littleming1025/CarWithin/actions/workflows/android.yml) [![最低 Android 8.0](https://img.shields.io/badge/Android-8.0%2B%20(API%2026)-3ddc84)](#下载) [![上游 iOS 1.0.8](https://img.shields.io/badge/upstream-iOS%201.0.8-blue)](https://github.com/xmz28/CarWithin/releases/tag/v1.0.8) [![License](https://img.shields.io/badge/license-see%20LICENSE-blue)](LICENSE)

在原仓库 [xmz28/CarWithin](https://github.com/xmz28/CarWithin) 的安卓端基础上，把「小米 CarWith 4.1 互联」和「极核 AE4i Pro+ 6.2 寸仪表投屏」拆成两个互不依赖的开关。默认保持上游行为，只有你主动切换时才走适配路径。

## 下载

| | 地址 | 说明 |
| --- | --- | --- |
| **最新构建** | **[CarWithin-xiaomi.apk](https://github.com/littleming1025/CarWithin/releases/download/android-latest/CarWithin-xiaomi.apk)** | 每次推送自动构建，文件名固定，永远是最新版 |
| 全部版本 | [Releases](https://github.com/littleming1025/CarWithin/releases) | 按版本号归档，历史版本随时回下载 |
| 上游原版 | [xmz28/CarWithin/releases](https://github.com/xmz28/CarWithin/releases) | 官方安卓原版与 iOS 版 |

安装：手机上直接打开 APK，按提示允许「安装未知应用」即可。最低 Android 8.0（API 26）。所有构建使用同一张固定证书签名，可以直接覆盖安装旧版本，不需要先卸载。

校验：Release 页面附 `sha256.txt`；版本号也可在「设置 → 关于」里核对。

上游 iOS 已发布 **1.0.8**：首驱静止画面补帧与 SQ 尺寸协商优化、九号 4.3 寸低延迟发帧、极核 AE4i Pro+ 断连修复、新增 AE5i Pro 与十个实验仪表档。详见[上游 1.0.8 发布说明](https://github.com/xmz28/CarWithin/releases/tag/v1.0.8)；本 fork 的安卓分支保留自己的适配说明。

iOS 端（本机 CarPlay、浏览器接收、无线 CarLife、AirPlay）请直接看[上游仓库的说明](https://github.com/xmz28/CarWithin)。

## 两个独立开关

| 开关 | 位置 | 默认 | 决定什么 |
| --- | --- | --- | --- |
| 本机互联 | 设置 → 本机互联 | OPPO Car+（原版流程） | CarLife 握手、打开哪个车联入口 |
| 仪表输出 | 仪表投屏 → 当前输出 | 九号 5 寸（原版） | 仪表协议、编码、尺寸、帧率、取帧方式 |

- 两个都保持默认 = 上游原版行为，与官方版本一致。
- 本机互联切「小米 CarWith 4.1」：只换握手（`0x18027` 统计包、`0x1804C` 准入、`0x18051` 功能表、RSA-2048 + AES-128），入口 `com.miui.carlink`。
- 仪表输出选「极核 AE4i Pro+ 6.2 寸」：只换仪表侧（2048×968 上报按 1024×484 低负载回应、逐帧拉取、GPU 直出、30/45/60 帧节奏、按键采集）。
- 任意组合都成立：OPPO 手机投极核、小米手机投九号／台铃都能用。

## 适配要点

- **帧率**：旧版每帧要做 YUV→int[]→Bitmap→Canvas→纹理四步 CPU 搬运，1024×484 每帧吃掉 15–25 ms，只有 15–25 帧。现在 CarLife 的 H.264 直接硬解到编码器 Surface，GL 采样时顺便上屏，零像素搬运；30 帧是保底，45/60 由手机实际协商决定。
- **画布**：默认向 CarWith 申请与仪表同比例的 1024×484（放大 2 倍正好铺满 2048×968，无黑边，负载 1/4），也可以切原生 2048×968。
- **声音**：CarWith 会把音频栈切进通话语境并打开蓝牙 SCO，导致声音「消失」。开启「声音留在手机」后，投屏期间把通话音路钉回手机外放并关闭 SCO，外放和麦克风都留在手机上。
- **按键**：车把按键先用「极核按键采集」抓 keycode，再在「声音与按键 → 按键映射」绑到 CarLife 触控。媒体键走 MediaSession，音量键只能通过音量变化观测，这部分仍在校验。

细节、日志说明与实测数据见 [android/README.md](android/README.md)。

## 自己构建

```bash
cd android
./gradlew testDebugUnitTest assembleDebug   # 需要 JDK 21 与 Android SDK Platform 37
# 产物：android/app/build/outputs/apk/debug/app-debug.apk
```

CI 用仓库 Secrets 里的固定密钥库（`CARWITHIN_KEYSTORE_B64` 等四项）签名，保证每次发布的证书一致；本地不设这些变量时使用 AGP 默认 debug 签名。

## 来源与致谢

| 仓库 | 地址 |
| --- | --- |
| 原仓库（原作者 xmz28） | <https://github.com/xmz28/CarWithin> |
| 本适配仓库（fork） | <https://github.com/littleming1025/CarWithin> |

感谢上游作者 xmz28 把 CarWithin 开源。九号仪表部分参考 [xiaolu5hao/CarNine](https://github.com/xiaolu5hao/CarNine)，第三方许可见 [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md) 与 [LICENSES](LICENSES)。

## 许可

遵循上游仓库的 [LICENSE](LICENSE) 与 [THIRD_PARTY_NOTICES.txt](THIRD_PARTY_NOTICES.txt)。


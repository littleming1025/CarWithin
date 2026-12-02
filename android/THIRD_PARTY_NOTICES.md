# CarWithin Android 第三方声明 / Third-party notices

- [CarNine](https://github.com/xiaolu5hao/CarNine-Ninebot)，提交 f97b9300d62a2737c098a58108057b3e25960b72。CarLife 会话和软件解码模块按 Apache-2.0 引入并适配。保留 [LICENSE](app/src/main/assets/licenses/CarNine-LICENSE.txt) 与 [NOTICE](app/src/main/assets/licenses/CarNine-NOTICE.txt)。
- [KCP](https://github.com/skywind3000/kcp)。Kcp.java 通过 Ninebot Pro 使用其可靠 UDP 核心的 Java 移植，保留 [MIT 许可](app/src/main/assets/licenses/KCP-LICENSE.txt)。
- [Ninebot Pro](https://github.com/xmz28/ninebot_pro) 是本项目维护者的仪表输出实现来源。CarWithin 使用其中的 P2P 设备核验、五寸和七寸封包、九号 JPEG、台铃及极核传输、视频编码和相关测试。迁移基线为本地 0cf3a6e 加工作区适配，以本项目实际收录源码为准。
- [mcarplay](https://github.com/wangxso/mcarplay) 与 [WheelPlay](https://github.com/fython/wheelplay) 的公开协议文档用于核对小米 CarWith 4.1 的入口、统计包、认证顺序和 `DISABLE_RESOLUTION_OPTION` 行为；本适配未复制其源码。
- [F31C-73BD/CarWithin](https://github.com/F31C-73BD/CarWithin/tree/zeeho-ae4i-2048) 的 `zeeho-ae4i-2048` 分支与上游 issue #68 文档提供了 AE4i Pro+ 2048×968 尺寸规则、码率/帧率策略和输入诊断思路（原适配：飞扬大大、大肥鱼）；这里按 Android 端结构重新实现。
- AndroidX、Compose 和 Material Icons 由 Gradle 声明并按各自的 Apache-2.0 许可分发。
- 九号 BLE 广播、车辆配对与导航协议移植自本仓库 iOS 的车辆连接实现和协议测试，参见 [PR #80](https://github.com/xmz28/CarWithin/pull/80)。iOS 版车辆连接实现源自 [NineCast Link for iOS](https://github.com/Margele/NineCast-iOS/tree/c0696d3d1aad2de2d7657a238b5c7fb915f01658)。

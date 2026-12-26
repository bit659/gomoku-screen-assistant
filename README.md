# 五子棋助手 GomokuAssist

安卓端的五子棋**屏幕识别 + 引擎分析**工具。用无障碍服务读屏，OpenCV 把棋盘切成 15×15 交点逐格配色，内置 Rapfi 引擎算应手，悬浮窗贴在棋盘边上操作。

> 仅供个人学习与研究计算机视觉、自动化和博弈引擎的集成方式。请勿用于任何违反对局平台规则的场景，由此产生的一切后果由使用者自负。

## 它能做什么

- **三种识别模式**：模板匹配 / 颜色阈值 / 混合。模板模式支持多套「参照图包」，按棋盘皮肤切换。
- **框选定位**：拉一次框把棋盘四个角和确认按钮、我方棋子图标标出来，之后每帧自动对位；支持 5 套框配置、导出导入 JSON。
- **自动落子**：识别 → 判轮次 → 引擎计算 → 点击。每帧复核执色，计数异常（黑少白多等）会自动拦截并等画面恢复正常再复核。
- **计算一次**：只算不点屏，两段式——全点扫描（找出所有可下的点）+ 多点精搜（逐点打分），把前 N 个点用圆环+分数标在屏幕上。
- **弹窗处理**：对局小程序的签到、广告、续局弹窗自动点掉，规则包可自定义，命中阈值可调。
- **内置录屏**：MediaCodec 直接编码整屏（含悬浮窗）到相册，HEVC、1:1 分辨率、30fps，画质接近无损。
- **CPU 温度**：读 thermal_zone 的 SoC 节点显示在悬浮窗标题栏；读不到就整块隐藏，不拿电池温度顶替。
- **振动提醒**：状态长时间无变化、子数过多、对方连续思考过久、对方首手不在天元、执白新对局。

## 环境要求

| 项 | 版本 |
|---|---|
| JDK | 17 |
| Gradle | 8.7（仓库自带 wrapper） |
| Android SDK | compileSdk 33 / build-tools 33.0.2 |
| minSdk | 24（Android 7.0） |
| 运行机型 | **arm64-v8a 才有引擎**；armeabi-v7a 能装、能用识别，不能计算 |

## 构建

```bash
git clone <this repo>
cd GomokuAssist

# 1. 写本地 SDK 路径（这个文件不入库）
echo "sdk.dir=/path/to/Android/sdk" > local.properties

# 2. 编译
./gradlew assembleRelease        # 产物 app/build/outputs/apk/release/
```

`assembleRelease` **不签名也能出包**（产出未签名 APK）。要签自己的名，在 `local.properties` 里补四项：

```properties
sign.storeFile=/absolute/path/to/your.jks
sign.storePassword=******
sign.keyAlias=******
sign.keyPassword=******
```

签名配置全部从 `local.properties` 读，仓库里不含任何密钥。

> 国内网络如果卡在下载 Gradle 分发包，把 `gradle/wrapper/gradle-wrapper.properties` 里的
> `distributionUrl` 换成 `https://mirrors.cloud.tencent.com/gradle/gradle-8.7-bin.zip`。

## 目录

```
.
├─ app/
│  ├─ build.gradle.kts          签名/ABI/packaging 配置
│  ├─ proguard-rules.pro        目前未启用 minify，留给将来
│  └─ src/main/
│     ├─ java/com/gomoku/assist/  16 个 Kotlin 源文件，见下表
│     ├─ assets/
│     │  ├─ rapfi/              Rapfi 引擎配置、网络、开局库（GPL/CC0）
│     │  ├─ book/black.bin      执黑 7 手开局树，1061 条
│     │  └─ templates/          四套内置参照图包
│     ├─ jniLibs/arm64-v8a/librapfi.so   Rapfi 引擎本体（可执行文件形式）
│     └─ AndroidManifest.xml
├─ docs/
│  ├─ THIRD_PARTY.md            第三方组件许可与来源
│  └─ 使用说明.md
├─ gradle/wrapper/
└─ LICENSE                      GPL-3.0
```

### 源文件职责

| 文件 | 行数 | 职责 |
|---|---|---|
| `AssistService.kt` | ~3400 | 核心服务：录屏取帧、识别调度、引擎调用、自动点击、悬浮窗生命周期、弹窗、振动、温度 |
| `MainActivity.kt` | ~1710 | 设置界面：权限页、棋盘页、引擎页、弹窗页及全部 UI 小工具 |
| `MoreActivity.kt` | ~300 | 「更多功能」页，五条振动提醒开关 |
| `RapfiEngine.kt` | ~870 | Rapfi 进程管理：UCI 通信、思考、单次计算的两段式打分 |
| `OverlayViews.kt` | ~590 | 悬浮窗自绘控件：电量、温度、落点标注、棋盘状态 |
| `PopupRules.kt` | ~500 | 弹窗规则包：加载、降分辨率匹配 |
| `AppPrefs.kt` | ~460 | 全部配置项（SharedPreferences），带范围夹紧 |
| `Recognizer.kt` | ~390 | 三种识别模式的实现与融合 |
| `TemplateLib.kt` | ~180 | 参照图包解析、多尺度匹配 |
| `Thermal.kt` | ~113 | CPU/SoC 温度探测，两个 sysfs 根目录兜底 |
| `Book.kt` | ~106 | 执黑开局谱读取 |
| `SimpleAi.kt` | ~98 | 内置快棋（轻量启发式），作为引擎不可用时的兜底 |
| `ImgUtil.kt` | ~85 | OpenCV Mat ↔ Bitmap 等图像工具 |
| `CapService.kt` | ~56 | 无障碍服务：点击注入与图标确认 |
| `Board.kt` | ~52 | 棋盘常量与基础操作 |
| `Cv.kt` | ~29 | OpenCV 初始化状态 |

## 已知边界

- **只有 arm64 有引擎**。32 位机器上「计算」相关功能会提示引擎不可用。
- **CPU 温度不一定读得到**。Android 11+ 的 AOSP 策略把 `/sys/class/thermal` 对普通应用收紧；部分厂商 ROM 连目录都不可 list，代码会再试 `/sys/devices/virtual/thermal`。两处都读不到就隐藏温度，不退回电池温度。
- **无障碍自动化无法上架 Google Play**（属于 device abuse），只能自行编译或从 Release 下载 APK。
- **内置图包只对应特定棋盘皮肤**，换皮肤/换分辨率需要自己重新做包，做法见 `docs/使用说明.md`。

## 许可

本项目以 **GNU GPL-3.0-or-later** 发布，原因是内置了 GPL-3.0 的 Rapfi 引擎二进制。详见 `LICENSE` 与 `docs/THIRD_PARTY.md`。

如果你要把它用在闭源或商用场景，必须先把 Rapfi 从 APK 里移除（引擎相关代码可以保留，但要在没有 `librapfi.so` 的情况下能跑），否则整个衍生作品仍然受 GPL 约束。

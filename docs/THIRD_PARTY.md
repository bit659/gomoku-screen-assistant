# 第三方组件与来源

本项目按 **GPL-3.0-or-later** 发布。下面列清楚每个非自研部分的许可与来源，改动前请先读这一段。

## 1. Rapfi 引擎（决定本项目整体许可）

| 项 | 内容 |
|---|---|
| 文件 | `app/src/main/jniLibs/arm64-v8a/librapfi.so`（1.32 MB，以可执行文件形式打包）<br>`app/src/main/assets/rapfi/mix9svqfreestyle_bsmix.bin.lz4`（9.57 MB，Mix9 网络）、`model210901.bin`、`config.toml` |
| 上游 | https://github.com/dhbloo/rapfi |
| 许可 | 引擎代码 **GPL-3.0-or-later**；Mixnet 网络权重 **CC0 1.0** |

因为把 Rapfi 的二进制随 APK 分发，整个衍生作品必须整体以 GPL-3.0 发布，并在分发二进制时提供完整对应源码——这就是本项目开源的原因和许可选择依据。

**要改成闭源/商用**：必须把 `librapfi.so` 和 `assets/rapfi/` 全部移除，并保证没有引擎时应用仍可运行（识别、弹窗、录屏不受影响，计算功能会提示引擎不可用）。注意 `RapfiEngine.kt` 本身是自研代码，可以保留。

## 2. OpenCV

| 项 | 内容 |
|---|---|
| 依赖 | Maven 坐标 `org.opencv:opencv:4.10.0` |
| 许可 | Apache-2.0 |

不随仓库提供二进制，由 Gradle 从 Maven Central 拉取。

## 3. AndroidX DocumentFile

`androidx.documentfile:documentfile:1.0.1`，Apache-2.0。

## 4. 执黑开局谱 `assets/book/black.bin`

自研生成：用 Rapfi 对固定白方着法树逐点求解得到的 7 手开局策略树，共 1061 条。

如果要替换或重新生成，注意新谱必须确认来源合法；从破解软件里批量提取的应手表不能进这个目录。

## 5. 内置参照图包 `assets/templates/{jjwzq,wuxia,wzqdr,wzqds}`

四套内置参照图包，用于模板匹配模式：每套是一个棋盘皮肤下各类交点的 PNG 小图 + `meta.json`。随项目一起按 GPL-3.0 分发，可直接使用。

- 换皮肤或换分辨率时，用应用内的「导出图包」在目标机器上重新做一套；格式与目录结构由 `meta.json` 描述。
- 如果不需要，删掉 `assets/templates/` 下任意子目录即可，应用仍可运行（模板模式会提示未导入图包，颜色阈值模式不受影响）。

## 6. 图标

`app/src/main/res/drawable/ic_launcher.*` 为本项目自绘，随项目许可。

---

## 合规检查清单（对外分发前）

- [ ] 仓库内没有 `*.jks` / `*.keystore` / 任何口令
- [ ] 仓库内没有 `local.properties`、`build/`、`.gradle/`
- [ ] `LICENSE` 为 GPL-3.0，且分发二进制时能指向完整源码
- [ ] `assets/templates/` 按需保留或移除
- [ ] `assets/book/` 的来源可说明
- [ ] 没有包含任何破解版商业软件的产物

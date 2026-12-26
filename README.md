# 五子棋助手的配套工具

本分支只放两个离线工具，主程序在 [main 分支](https://github.com/bit659/gomoku-screen-assistant)。

| 目录 | 工具 | 作用 |
|---|---|---|
| [`board-crop-labeller/`](board-crop-labeller) | 棋盘分割标注工具 | 导入棋盘截图，分割成 225 个交点小图，逐格标注后导出参照图包（`empty` / `black` / `white` + `meta.json`），供主程序「模板匹配」识别使用 |
| [`auto-template-maker/`](auto-template-maker) | 自动化模板制作工具 | 导入弹窗截图，框选权重区并标注点击点，导出规则包，供主程序「自动化控制」自动点掉签到 / 宝箱 / 续局弹窗 |

## 运行

两个工具都是纯本地、不需要联网，依赖只有 Pillow 与 tkinter，需要 Python 3.11 x64：

```bat
cd board-crop-labeller
python -m pip install -r requirements.txt
start.bat
```

```bat
cd auto-template-maker
python -m pip install -r requirements.txt
start.bat
```

不想装 Python 的话，可以直接用主仓库 Releases 里打包好的单文件 exe。

## 输出物

两个工具只产生数据文件夹，不含任何代码：

- 参照图包：`meta.json` + `empty/` `black/` `white/` 三个子目录，每个交点一张小图
- 弹窗规则包：`rule_XX_<图名>/`，内含 `source.png`、`template.png`、`meta.json`、`clicks.json`

这些数据可以自由用于任意项目，不受本仓库许可证约束。

## 自检

```bat
cd board-crop-labeller   && python gui_smoke.py    :: GUI pipeline smoke OK
cd auto-template-maker   && python gui_smoke.py    :: TEMPLATE_MAKER_SMOKE_OK
```

## 许可证

GPL-3.0-or-later，完整条款见 [LICENSE](LICENSE)。

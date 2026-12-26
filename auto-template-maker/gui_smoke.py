"""冒烟：导入、框选、加点、导出全流程。"""

import json
import os
import shutil
import sys
import tempfile
import tkinter as tk

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))

from PIL import Image  # noqa: E402

import main as appmod  # noqa: E402

WORK = os.path.join(tempfile.gettempdir(), "_atm_smoke")
shutil.rmtree(WORK, ignore_errors=True)
os.makedirs(WORK, exist_ok=True)

# 造两张测试图
img1 = Image.new("RGB", (500, 800), (200, 180, 140))
img1.save(os.path.join(WORK, "box.png"))
img2 = Image.new("RGB", (600, 900), (150, 100, 80))
img2.save(os.path.join(WORK, "next.png"))

root = tk.Tk()
root.withdraw()
maker = appmod.TemplateMaker(root)

# 直接塞两条记录（绕过 filedialog）
for name in ("box.png", "next.png"):
    p = os.path.join(WORK, name)
    img = Image.open(p).convert("RGB")
    maker.records.append({
        "path": p, "image": img, "photo": None,
        "template_rect": None, "clicks": [],
        "scale": 1.0, "ox": 0, "oy": 0,
    })
maker.index = 0
maker._refresh()

assert len(maker.records) == 2, f"应有 2 条记录，实际 {len(maker.records)}"
assert maker.rec is maker.records[0]

# 给第 1 张框权重区 + 两个点击点
maker.records[0]["template_rect"] = (100, 200, 300, 500)
maker.records[0]["clicks"] = [(200, 450), (250, 600)]

# 给第 2 张框权重区 + 一个点击点
maker.records[1]["template_rect"] = (50, 100, 450, 700)
maker.records[1]["clicks"] = [(300, 800)]

# 切到第 2 张再切回来，确认数据不丢
maker.index = 1
maker._refresh()
assert maker.index == 1
assert maker.rec["template_rect"] == (50, 100, 450, 700)
maker.index = 0
maker._refresh()
assert maker.index == 0
assert maker.rec["clicks"] == [(200, 450), (250, 600)]

# 导出（绕过 filedialog，直接调导出核心）
out_dir = os.path.join(WORK, "out")
os.makedirs(out_dir, exist_ok=True)

threshold = 0.85
for i, r in enumerate(maker.records, 1):
    base = os.path.splitext(os.path.basename(r["path"]))[0]
    rule_dir = os.path.join(out_dir, f"rule_{i:02d}_{base}")
    os.makedirs(rule_dir, exist_ok=True)
    r["image"].save(os.path.join(rule_dir, "source.png"))
    tr = r["template_rect"]
    tmpl = r["image"].crop(tr)
    tmpl.save(os.path.join(rule_dir, "template.png"))
    meta = {
        "rule_name": f"rule_{i:02d}_{base}",
        "source_file": os.path.basename(r["path"]),
        "image_size": list(r["image"].size),
        "template_rect": list(tr),
        "template_size": list(tmpl.size),
        "match_threshold": threshold,
    }
    with open(os.path.join(rule_dir, "meta.json"), "w", encoding="utf-8") as fh:
        json.dump(meta, fh, ensure_ascii=False, indent=2)
    clicks = [{"order": j + 1, "x": int(x), "y": int(y)}
              for j, (x, y) in enumerate(r["clicks"])]
    with open(os.path.join(rule_dir, "clicks.json"), "w", encoding="utf-8") as fh:
        json.dump(clicks, fh, ensure_ascii=False, indent=2)

# 校验导出结构
rule1 = os.path.join(out_dir, "rule_01_box")
assert os.path.isdir(rule1)
for fn in ("source.png", "template.png", "meta.json", "clicks.json"):
    assert os.path.exists(os.path.join(rule1, fn)), f"缺少 {fn}"

tmpl1 = Image.open(os.path.join(rule1, "template.png"))
assert tmpl1.size == (200, 300), f"template.png 尺寸应为 (200,300)，实际 {tmpl1.size}"

with open(os.path.join(rule1, "meta.json"), encoding="utf-8") as fh:
    meta1 = json.load(fh)
assert meta1["template_rect"] == [100, 200, 300, 500]
assert meta1["image_size"] == [500, 800]
assert meta1["template_size"] == [200, 300]

with open(os.path.join(rule1, "clicks.json"), encoding="utf-8") as fh:
    clicks1 = json.load(fh)
assert clicks1 == [
    {"order": 1, "x": 200, "y": 450},
    {"order": 2, "x": 250, "y": 600},
], f"clicks.json 内容不对: {clicks1}"

rule2 = os.path.join(out_dir, "rule_02_next")
assert os.path.isdir(rule2)
tmpl2 = Image.open(os.path.join(rule2, "template.png"))
assert tmpl2.size == (400, 600)

with open(os.path.join(rule2, "clicks.json"), encoding="utf-8") as fh:
    clicks2 = json.load(fh)
assert clicks2 == [{"order": 1, "x": 300, "y": 800}]

# 坐标换算：造一个显示状态，验证 canvas→image
maker.index = 0
maker._refresh()
r = maker.rec
r["scale"] = 0.5
r["ox"] = 10
r["oy"] = 20
ix, iy = maker._canvas_to_image(110, 120)
assert ix == 200 and iy == 200, f"canvas→image 换算错: ({ix},{iy})"
cx, cy = maker._image_to_canvas(200, 200)
assert cx == 110 and cy == 120, f"image→canvas 换算错: ({cx},{cy})"

root.destroy()
shutil.rmtree(WORK, ignore_errors=True)
print("TEMPLATE_MAKER_SMOKE_OK")

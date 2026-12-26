"""自动化控制模板制作工具：导入截图、框选权重区、标注点击点、导出规则包。

导出结构（每个规则一个子文件夹）：
  rule_01_box/
    source.png       -- 用户导入的原图
    template.png     -- 框选的权重区（从原图裁出，供 matchTemplate）
    meta.json        -- 规则元信息（原图尺寸、权重区坐标、匹配阈值）
    clicks.json      -- 按顺序排列的点击点（原图坐标）
"""

import json
import os
import tkinter as tk
from tkinter import filedialog, messagebox, ttk

from PIL import Image, ImageTk

import drop_files  # noqa: E402

CANVAS_W = 720
CANVAS_H = 900


class TemplateMaker:
    def __init__(self, root):
        self.root = root
        self.root.title("自动化模板制作工具")
        self.root.geometry("1000x960")

        self.records = []  # [{path, image, photo, template_rect, clicks, scale, ox, oy}]
        self.index = -1
        self.mode = "template"  # template | click

        self._drag_start = None
        self._drag_rect_id = None
        self._corner1 = None  # template 模式：第一次点击的角（Canvas 坐标）
        self._rubber_id = None
        self._crosshair_ids = []

        self._build_ui()
        self.drop_enabled = drop_files.enable_file_drop(self.root, self.on_drop_paths)
        self._refresh()

    # ---------- UI ----------
    def _build_ui(self):
        # 先固定底部状态栏（不随窗口拉伸变化）
        self.status = tk.Label(self.root, text="导入图片开始：点「导入图片」选一张或多张截图，或直接把图片拖进窗口",
                               relief=tk.SUNKEN, anchor=tk.W, height=2, pady=4)
        self.status.pack(side=tk.BOTTOM, fill=tk.X)

        top = tk.Frame(self.root)
        top.pack(side=tk.TOP, fill=tk.X, padx=6, pady=4)
        tk.Button(top, text="导入图片（可多选）", command=self.import_images).pack(side=tk.LEFT, padx=2)
        tk.Label(top, text="当前图:").pack(side=tk.LEFT, padx=(10, 2))
        self.image_var = tk.StringVar(value="")
        self.image_combo = ttk.Combobox(top, textvariable=self.image_var, width=24,
                                         state="readonly")
        self.image_combo.pack(side=tk.LEFT, padx=2)
        self.image_combo.bind("<<ComboboxSelected>>", self.on_combo_select)
        tk.Button(top, text="删除当前图", command=self.delete_current).pack(side=tk.LEFT, padx=2)
        tk.Button(top, text="导出规则包", command=self.export_rules,
                  bg="#4a7c3f", fg="white").pack(side=tk.RIGHT, padx=4)

        main = tk.Frame(self.root)
        main.pack(side=tk.TOP, fill=tk.BOTH, expand=True, padx=6, pady=4)

        self.canvas = tk.Canvas(main, bg="#2b2b2b", width=CANVAS_W, height=CANVAS_H)
        self.canvas.pack(side=tk.LEFT, fill=tk.BOTH, expand=True)
        self.canvas.bind("<ButtonPress-1>", self.on_press)
        self.canvas.bind("<B1-Motion>", self.on_drag)
        self.canvas.bind("<ButtonRelease-1>", self.on_release)
        self.canvas.bind("<Motion>", self.on_motion)
        self.canvas.bind("<Leave>", self.on_leave)

        panel = tk.Frame(main, width=260)
        panel.pack(side=tk.RIGHT, fill=tk.Y)
        panel.pack_propagate(False)

        tk.Label(panel, text="操作模式", font=("", 10, "bold")).pack(anchor=tk.W, pady=(4, 2))
        self.mode_var = tk.StringVar(value="template")
        tk.Radiobutton(panel, text="框选权重区（模板特征区）",
                       variable=self.mode_var, value="template",
                       command=self.on_mode_change).pack(anchor=tk.W)
        tk.Radiobutton(panel, text="标注点击位置（按顺序）",
                       variable=self.mode_var, value="click",
                       command=self.on_mode_change).pack(anchor=tk.W)

        tk.Frame(panel, height=8).pack()
        tk.Label(panel, text="当前图", font=("", 10, "bold")).pack(anchor=tk.W)
        self.info_label = tk.Label(panel, text="（未导入）", justify=tk.LEFT, wraplength=240)
        self.info_label.pack(anchor=tk.W, pady=2)

        tk.Frame(panel, height=6).pack()
        tk.Label(panel, text="点击位置列表", font=("", 10, "bold")).pack(anchor=tk.W)
        self.click_listbox = tk.Listbox(panel, height=8)
        self.click_listbox.pack(anchor=tk.W, fill=tk.X)
        tk.Button(panel, text="删除选中点击点", command=self.remove_click).pack(anchor=tk.W, pady=2)

        tk.Frame(panel, height=6).pack()
        tk.Button(panel, text="清除权重区", command=self.clear_template).pack(anchor=tk.W)
        tk.Button(panel, text="清空所有点击点", command=self.clear_clicks).pack(anchor=tk.W)

        tk.Frame(panel, height=6).pack()
        tk.Label(panel, text="阈值（匹配置信度）", font=("", 10, "bold")).pack(anchor=tk.W)
        self.threshold_var = tk.StringVar(value="0.80")
        tk.Entry(panel, textvariable=self.threshold_var, width=8).pack(anchor=tk.W)

    # ---------- 数据操作 ----------
    def import_images(self):
        paths = filedialog.askopenfilenames(
            title="选择截图",
            filetypes=[("图片", "*.png *.jpg *.jpeg *.bmp *.webp")])
        if not paths:
            return
        for p in paths:
            try:
                img = Image.open(p).convert("RGB")
            except Exception as exc:  # noqa: BLE001
                messagebox.showerror("导入失败", f"{os.path.basename(p)}: {exc}")
                continue
            self.records.append({
                "path": p,
                "image": img,
                "photo": None,
                "template_rect": None,  # (x1,y1,x2,y2) 原图坐标
                "clicks": [],           # [(x,y), ...] 原图坐标
                "scale": 1.0, "ox": 0, "oy": 0,
            })
        if self.index < 0:
            self.index = 0
        self._refresh()
        self.status.config(text=f"已导入 {len(self.records)} 张，当前第 {self.index + 1}/{len(self.records)} 张")

    def on_drop_paths(self, paths):
        """WM_DROPFILES 回调：拖入图片文件。"""
        added = 0
        for p in paths:
            if not p.lower().endswith((".png", ".jpg", ".jpeg", ".bmp", ".webp")):
                continue
            try:
                img = Image.open(p).convert("RGB")
            except Exception:  # noqa: BLE001
                continue
            self.records.append({
                "path": p, "image": img, "photo": None,
                "template_rect": None, "clicks": [],
                "scale": 1.0, "ox": 0, "oy": 0,
            })
            added += 1
        if added and self.index < 0:
            self.index = 0
        self._refresh()
        self.status.config(text=f"拖入 {added} 张，当前共 {len(self.records)} 张")

    def on_combo_select(self, _event=None):
        sel = self.image_combo.current()
        if 0 <= sel < len(self.records):
            self.index = sel
            self._refresh()

    def delete_current(self):
        if self.index < 0:
            return
        del self.records[self.index]
        if not self.records:
            self.index = -1
        else:
            self.index = min(self.index, len(self.records) - 1)
        self._refresh()

    @property
    def rec(self):
        return self.records[self.index] if 0 <= self.index < len(self.records) else None

    # ---------- 坐标换算 ----------
    def _canvas_to_image(self, cx, cy):
        r = self.rec
        if not r:
            return 0, 0
        return int(round((cx - r["ox"]) / r["scale"])), int(round((cy - r["oy"]) / r["scale"]))

    def _image_to_canvas(self, ix, iy):
        r = self.rec
        if not r:
            return 0, 0
        return r["ox"] + ix * r["scale"], r["oy"] + iy * r["scale"]

    # ---------- 鼠标交互 ----------
    def on_mode_change(self):
        self.mode = self.mode_var.get()
        self.status.config(text="模式：框选权重区" if self.mode == "template" else "模式：标注点击位置")

    def on_motion(self, event):
        """贯穿十字线：水平+垂直线跟随鼠标，不限制正方形。"""
        for cid in self._crosshair_ids:
            self.canvas.delete(cid)
        self._crosshair_ids = []
        if not self.rec:
            return
        cw = self.canvas.winfo_width()
        ch = self.canvas.winfo_height()
        if cw < 10 or ch < 10:
            return
        self._crosshair_ids.append(
            self.canvas.create_line(0, event.y, cw, event.y, fill="#888888", dash=(3, 3)))
        self._crosshair_ids.append(
            self.canvas.create_line(event.x, 0, event.x, ch, fill="#888888", dash=(3, 3)))
        # 橡皮筋矩形跟随（template 模式下已点第一个角）
        if self._corner1 and self._rubber_id:
            x0, y0 = self._corner1
            self.canvas.coords(self._rubber_id, x0, y0, event.x, event.y)

    def on_leave(self, _event):
        for cid in self._crosshair_ids:
            self.canvas.delete(cid)
        self._crosshair_ids = []

    def on_press(self, event):
        if not self.rec:
            return
        if self.mode == "template":
            if self._corner1 is None:
                # 第一次点击：记录角，开始橡皮筋
                self._corner1 = (event.x, event.y)
                if self._rubber_id:
                    self.canvas.delete(self._rubber_id)
                self._rubber_id = self.canvas.create_rectangle(
                    event.x, event.y, event.x, event.y, outline="red", width=2, dash=(4, 2))
                self.status.config(text="已点第一个角，移动鼠标，再点第二个角完成框选")
            else:
                # 第二次点击：完成
                x0, y0 = self._corner1
                self._corner1 = None
                if self._rubber_id:
                    self.canvas.delete(self._rubber_id)
                    self._rubber_id = None
                ix0, iy0 = self._canvas_to_image(x0, y0)
                ix1, iy1 = self._canvas_to_image(event.x, event.y)
                x1, y1 = min(ix0, ix1), min(iy0, iy1)
                x2, y2 = max(ix0, ix1), max(iy0, iy1)
                if x2 - x1 < 5 or y2 - y1 < 5:
                    self.status.config(text="框选太小，已取消（至少 5×5 像素）")
                    return
                self.rec["template_rect"] = (x1, y1, x2, y2)
                self.status.config(text=f"权重区已框选：({x1},{y1})-({x2},{y2})，{x2 - x1}×{y2 - y1}px")
                self._refresh()
        else:  # click 模式
            ix, iy = self._canvas_to_image(event.x, event.y)
            self.rec["clicks"].append((ix, iy))
            self.status.config(text=f"已添加第 {len(self.rec['clicks'])} 个点击点：({ix},{iy})")
            self._refresh()

    def on_drag(self, _event):
        pass  # 框选改成两次点击，拖拽不再需要

    def on_release(self, _event):
        pass  # 框选改成两次点击，release 不再需要

    # ---------- 列表 / 清除 ----------
    def remove_click(self):
        if not self.rec:
            return
        sel = self.click_listbox.curselection()
        if not sel:
            return
        idx = sel[0]
        del self.rec["clicks"][idx]
        self._refresh()

    def clear_template(self):
        if self.rec:
            self.rec["template_rect"] = None
            self._refresh()

    def clear_clicks(self):
        if self.rec:
            self.rec["clicks"] = []
            self._refresh()

    # ---------- 渲染 ----------
    def _refresh(self):
        self.canvas.delete("all")
        self._drag_rect_id = None
        self._corner1 = None
        self._rubber_id = None
        self._crosshair_ids = []
        self.click_listbox.delete(0, tk.END)

        r = self.rec
        if not r:
            self.info_label.config(text="（未导入）")
            self.image_combo["values"] = []
            self.image_var.set("")
            return

        img = r["image"]
        W, H = img.size
        cw = self.canvas.winfo_width()
        ch = self.canvas.winfo_height()
        if cw < 10:
            cw = CANVAS_W
        if ch < 10:
            ch = CANVAS_H
        scale = min(cw / W, ch / H)
        r["scale"] = scale
        r["ox"] = (cw - W * scale) / 2
        r["oy"] = (ch - H * scale) / 2

        disp = img.resize((int(W * scale), int(H * scale)), Image.LANCZOS)
        r["photo"] = ImageTk.PhotoImage(disp)
        self.canvas.create_image(r["ox"], r["oy"], anchor=tk.NW, image=r["photo"])

        # 权重区红框
        tr = r["template_rect"]
        if tr:
            x1, y1 = self._image_to_canvas(tr[0], tr[1])
            x2, y2 = self._image_to_canvas(tr[2], tr[3])
            self.canvas.create_rectangle(x1, y1, x2, y2, outline="red", width=2)

        # 点击点编号
        for i, (ix, iy) in enumerate(r["clicks"], 1):
            cx, cy = self._image_to_canvas(ix, iy)
            self.canvas.create_oval(cx - 8, cy - 8, cx + 8, cy + 8,
                                    outline="lime", width=2, fill="")
            self.canvas.create_text(cx, cy, text=str(i), fill="lime",
                                    font=("", 9, "bold"))
            self.click_listbox.insert(tk.END, f"{i}. ({ix}, {iy})")

        self.info_label.config(
            text=f"文件：{os.path.basename(r['path'])}\n"
                 f"原图：{W}×{H}\n"
                 f"权重区：{tr if tr else '未框选'}\n"
                 f"点击点：{len(r['clicks'])} 个")

        names = [f"{i+1}. {os.path.basename(rec['path'])}"
                 for i, rec in enumerate(self.records)]
        self.image_combo["values"] = names
        if 0 <= self.index < len(names):
            self.image_var.set(names[self.index])

    # ---------- 导出 ----------
    def export_rules(self):
        if not self.records:
            messagebox.showwarning("导出", "还没有任何图片")
            return
        missing = [os.path.basename(r["path"]) for r in self.records if not r["template_rect"]]
        if missing:
            messagebox.showwarning("导出", f"以下图片还没框选权重区：\n" + "\n".join(missing))
            return
        no_clicks = [os.path.basename(r["path"]) for r in self.records if not r["clicks"]]
        if no_clicks:
            messagebox.showwarning("导出", f"以下图片还没标注点击点：\n" + "\n".join(no_clicks))
            return

        out = filedialog.askdirectory(title="选择规则包输出目录")
        if not out:
            return

        try:
            threshold = float(self.threshold_var.get())
        except ValueError:
            threshold = 0.80

        n = 0
        for i, r in enumerate(self.records, 1):
            base = os.path.splitext(os.path.basename(r["path"]))[0]
            rule_dir = os.path.join(out, f"rule_{i:02d}_{base}")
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

            n += 1

        self.status.config(text=f"已导出 {n} 条规则到：{out}")
        messagebox.showinfo("导出完成", f"已导出 {n} 条规则到：\n{out}")


def main():
    root = tk.Tk()
    app = TemplateMaker(root)
    root.mainloop()


if __name__ == "__main__":
    main()

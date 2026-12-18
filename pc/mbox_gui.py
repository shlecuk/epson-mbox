"""Epson Бокс C9344 — графічна програма для Windows (tkinter)."""
import queue, threading, tkinter as tk
from tkinter import ttk, messagebox

import mbox_core as core

APP = "Epson Бокс C9344"
BOX_COLORS = {0: "#2e7d32", 1: "#ef6c00", 2: "#c62828"}


class App(tk.Tk):
    def __init__(self):
        super().__init__()
        self.title(APP)
        self.geometry("580x800")
        self.minsize(540, 760)
        self.link = None
        self.status = None
        self.q = queue.Queue()
        self._build()
        self.after(100, self._poll)

    # ------------------------------------------------------------ UI
    def _build(self):
        st = ttk.Style(self)
        try:
            st.theme_use("vista")
        except tk.TclError:
            st.theme_use("clam")
        st.configure("Big.TButton", font=("Segoe UI", 11, "bold"), padding=8)
        st.configure("Head.TLabel", font=("Segoe UI", 15, "bold"))

        root = ttk.Frame(self, padding=14)
        root.pack(fill="both", expand=True)
        ttk.Label(root, text=APP, style="Head.TLabel").pack(anchor="w")
        ttk.Label(root, text="Epson L3550 / L3560 / L5590 і схожі",
                  foreground="#666").pack(anchor="w", pady=(0, 10))

        conn = ttk.LabelFrame(root, text="Підключення", padding=10)
        conn.pack(fill="x")
        self.mode = tk.StringVar(value="wifi")
        ttk.Radiobutton(conn, text="Wi-Fi / мережа", value="wifi", variable=self.mode,
                        command=self._mode_changed).grid(row=0, column=0, sticky="w")
        ttk.Radiobutton(conn, text="USB-кабель", value="usb", variable=self.mode,
                        command=self._mode_changed).grid(row=0, column=1, sticky="w", padx=12)
        ttk.Label(conn, text="IP принтера:").grid(row=1, column=0, sticky="w", pady=(8, 0))
        self.ip = ttk.Combobox(conn, width=22)
        self.ip.grid(row=1, column=1, sticky="we", pady=(8, 0), padx=12)
        self.find_btn = ttk.Button(conn, text="Знайти в мережі", command=self.on_find)
        self.find_btn.grid(row=1, column=2, pady=(8, 0))
        conn.columnconfigure(1, weight=1)

        self.check_btn = ttk.Button(root, text="Перевірити стан", style="Big.TButton",
                                    command=self.on_check)
        self.check_btn.pack(fill="x", pady=10)

        info = ttk.LabelFrame(root, text="Стан", padding=10)
        info.pack(fill="x")
        self.fields = {}
        for r, (key, label) in enumerate([("model", "Модель"), ("serial", "Серійний"),
                                          ("state", "Стан"), ("error", "Помилка"),
                                          ("pages", "Відбитків"), ("ink", "Чорнило"),
                                          ("box", "Бокс"), ("count", "Обходів було"),
                                          ("fill", "Заповнено")]):
            ttk.Label(info, text=label + ":").grid(row=r, column=0, sticky="w", pady=2)
            v = ttk.Label(info, text="—", font=("Segoe UI", 10, "bold"))
            v.grid(row=r, column=1, sticky="w", padx=10)
            self.fields[key] = v
        self.bar = ttk.Progressbar(info, maximum=100)
        self.bar.grid(row=9, column=0, columnspan=2, sticky="we", pady=(6, 2))
        ttk.Button(info, text="Діагностика", command=self.on_diag).grid(
            row=10, column=1, sticky="e", pady=(4, 0))
        info.columnconfigure(1, weight=1)

        self.bypass_btn = ttk.Button(root, text="Зняти блок «бокс повний»",
                                     style="Big.TButton", command=self.on_bypass,
                                     state="disabled")
        self.bypass_btn.pack(fill="x", pady=(10, 2))
        ttk.Label(root, foreground="#a33", wraplength=520, justify="left",
                  text="Діє до вимкнення принтера; чип боксу не змінюється. "
                       "Перед цим промийте або замініть губку в боксі, "
                       "інакше чорнило потече в принтер.").pack(anchor="w")

        logf = ttk.LabelFrame(root, text="Журнал", padding=6)
        logf.pack(fill="both", expand=True, pady=(10, 0))
        self.log = tk.Text(logf, height=7, font=("Consolas", 9), state="disabled",
                           wrap="word", relief="flat", background="#f6f6f6")
        self.log.pack(fill="both", expand=True)

    def _mode_changed(self):
        wifi = self.mode.get() == "wifi"
        self.ip.configure(state="normal" if wifi else "disabled")
        self.find_btn.configure(state="normal" if wifi else "disabled")

    def write(self, text):
        self.log.configure(state="normal")
        self.log.insert("end", text + "\n")
        self.log.see("end")
        self.log.configure(state="disabled")

    # ------------------------------------------------------------ background
    def run(self, fn, done, busy_text):
        self.write(busy_text)
        for b in (self.check_btn, self.bypass_btn, self.find_btn):
            b.configure(state="disabled")

        def work():
            try:
                self.q.put((done, fn(), None))
            except Exception as e:
                self.q.put((done, None, e))
        threading.Thread(target=work, daemon=True).start()

    def _poll(self):
        try:
            while True:
                done, res, err = self.q.get_nowait()
                self.check_btn.configure(state="normal")
                self._mode_changed()
                if self.status and self.status.get("boxes"):
                    self.bypass_btn.configure(state="normal")
                if err:
                    self.write(f"Помилка: {err}")
                else:
                    done(res)
        except queue.Empty:
            pass
        self.after(100, self._poll)

    def _make_link(self):
        if self.mode.get() == "usb":
            return core.UsbLink()
        ip = self.ip.get().strip().split()[0] if self.ip.get().strip() else ""
        if not ip:
            raise ValueError("вкажіть IP або натисніть «Знайти в мережі»")
        return core.SnmpLink(ip)

    # ------------------------------------------------------------ actions
    def on_find(self):
        def done(found):
            if not found:
                self.write("Нічого не знайдено. Перевірте, що ПК і принтер в одній мережі.")
                return
            self.ip["values"] = [f"{ip}   {d[:40]}" for ip, d in found]
            self.ip.current(0)
            self.write(f"Знайдено: {len(found)}")
        self.run(core.discover, done, "Шукаю принтери в мережі...")

    def on_check(self):
        def fn():
            link = self._make_link()
            return link, core.get_status(link)

        def done(res):
            self.link, self.status = res
            self.show(self.status)
            self.write(f"Підключено: {self.link}")
        self.run(fn, done, "Читаю стан принтера...")

    def show(self, s):
        f = self.fields
        f["model"].configure(text=s.get("model", "?"))
        f["serial"].configure(text=s.get("serial") or "?")
        f["state"].configure(text=s.get("state", "?"))
        f["error"].configure(text=s.get("error", "немає"))
        boxes = s.get("boxes", [])
        if boxes:
            b = boxes[0]
            f["box"].configure(text=b["status"],
                               foreground=BOX_COLORS.get(b["status_code"], "black"))
            f["count"].configure(text=str(b.get("bypass_count", "—")))
            self.bypass_btn.configure(state="normal")
        else:
            f["box"].configure(text="принтер не повідомив", foreground="black")
            f["count"].configure(text="—")
            self.bypass_btn.configure(state="disabled")
        pg = s.get("pages")
        if pg:
            c, m = max(pg["color"], 0), max(pg["mono"], 0)
            f["pages"].configure(text=f"{c + m:,}  (кольор. {c:,}, ч/б {m:,})".replace(",", " "))
        else:
            f["pages"].configure(text="—")
        ink = s.get("ink", [])
        if ink and all(x > 100 for x in ink):
            f["ink"].configure(text="принтер не вимірює (EcoTank)")
        elif ink:
            f["ink"].configure(text="  ".join(f"{n} {x}%" for n, x in zip("KCMY", ink)))
        else:
            f["ink"].configure(text="—")
        bf = s.get("box_fill")
        if bf and bf[1] is not None:
            f["fill"].configure(text=f"{bf[1]} %   (вільно {100 - bf[1]} %)")
            self.bar["value"] = bf[1]
        else:
            f["fill"].configure(text="принтер не повідомив" if not bf
                                else f"невідомо (рівень {bf[2]}, макс {bf[3]})")
            self.bar["value"] = 0

    def on_diag(self):
        s = self.status
        if not s:
            return
        lines = ["Витратні матеріали (Printer-MIB): опис — рівень / максимум"]
        lines += [f"  {d} — {l} / {m}" for d, l, m in s.get("supplies", [])] or ["  немає (USB або принтер не надає)"]
        lines.append("\nПоля статусу ST2:")
        lines += [f"  0x{t:02X}: {v.hex(' ')}" for t, v in sorted(s.get("fields", {}).items())]
        w = tk.Toplevel(self)
        w.title("Діагностика")
        t = tk.Text(w, width=90, height=30, font=("Consolas", 9))
        t.insert("1.0", "\n".join(lines))
        t.pack(fill="both", expand=True)

    def on_bypass(self):
        if not self.link or not self.status:
            return
        if not messagebox.askyesno(
                APP, "Зняти блок «бокс повний» до вимкнення принтера?\n\n"
                     "Губку в боксі вже промили або замінили?", icon="warning"):
            return
        link, serial = self.link, self.status.get("serial", "")

        def fn():
            ok, reply = core.bypass(link, serial)
            return ok, reply, core.get_status(link)

        def done(res):
            ok, reply, st = res
            self.status = st
            self.show(st)
            self.write(("Готово: " if ok else "Принтер не підтвердив: ") + reply)
            if ok:
                messagebox.showinfo(APP, "Блок знято. Після вимкнення принтера "
                                         "команду треба повторити.")
        self.run(fn, done, "Надсилаю команду rw...")


if __name__ == "__main__":
    App().mainloop()

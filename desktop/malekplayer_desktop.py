#!/usr/bin/env python3
"""Arabic one-window Windows companion for MalekPlayer Ultra Share V2."""
from __future__ import annotations

import base64
import io
import json
import queue
import urllib.request
import webbrowser
import secrets
import socket
import threading
import time
from pathlib import Path
import tkinter as tk
from tkinter import filedialog, messagebox, ttk
from urllib.parse import urlencode

import segno
from tkinterdnd2 import DND_FILES, TkinterDnD
try:
    from build_info import BUILD_COMMIT
except ImportError:
    BUILD_COMMIT = "development"

DESKTOP_RELEASE_API = "https://api.github.com/repos/alshwqazf70-svg/MalekPlay-Android/releases/tags/desktop-latest"
DESKTOP_RELEASE_PAGE = "https://github.com/alshwqazf70-svg/MalekPlay-Android/releases/tag/desktop-latest"

def has_newer_desktop_build(current_commit: str, latest_commit: str) -> bool:
    return bool(current_commit and current_commit != "development" and latest_commit and latest_commit != current_commit)

from ultra_share_pc import DISCOVERY_PORT, get_secret, is_lan_ipv4, discovery_responder, discover_devices
from ultra_share_v2 import (
    DEFAULT_V2_PORT,
    connect_control_session,
    receive_batch_v2,
    send_batch_v2,
    serve_control_once,
)

CONTROL_PORT = 38744


def create_receiver_qr_payload(hosts: list[str], pairing_secret: str) -> str:
    secret = get_secret(pairing_secret)
    safe_hosts = list(dict.fromkeys(host for host in hosts if is_lan_ipv4(host)))[:8]
    if not safe_hosts:
        raise ValueError("لا يوجد عنوان شبكة محلي صالح لإنشاء رمز QR.")
    params = [("v", "2")]
    params.extend(("host", host) for host in safe_hosts)
    params.extend((("port", str(CONTROL_PORT)), ("secret", secret)))
    return "malekplay://ultra-share?" + urlencode(params)


def local_ipv4_addresses() -> list[str]:
    found: list[str] = []
    try:
        with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as probe:
            probe.connect(("192.0.2.1", 80))
            candidate = probe.getsockname()[0]
            if is_lan_ipv4(candidate):
                found.append(candidate)
    except OSError:
        pass
    try:
        for info in socket.getaddrinfo(socket.gethostname(), None, socket.AF_INET):
            candidate = info[4][0]
            if is_lan_ipv4(candidate) and candidate not in found:
                found.append(candidate)
    except OSError:
        pass
    return found


class MalekPlayerDesktop:
    def __init__(self, root: tk.Tk) -> None:
        self.root = root
        self.root.title("MalekPlayer | الاتصال بالكمبيوتر")
        self.root.geometry("760x650")
        self.root.minsize(680, 590)
        self.root.configure(bg="#0d0d12")
        self.events: queue.Queue[tuple] = queue.Queue()
        self.stop_event = threading.Event()
        self.receive_pin = f"{secrets.randbelow(1_000_000_000):09d}"
        self.output_dir = Path.home() / "Videos" / "MalekPlayer Received"
        self.output_dir.mkdir(parents=True, exist_ok=True)
        self._build_ui()
        self._start_services()
        threading.Thread(target=self._update_check_worker, daemon=True, name="mp-update-check").start()
        self.root.after(150, self._poll_events)
        self.root.protocol("WM_DELETE_WINDOW", self.close)

    def _build_ui(self) -> None:
        style = ttk.Style()
        style.theme_use("clam")
        style.configure("TCombobox", fieldbackground="#181821", background="#292333",
                        foreground="#ffffff", arrowcolor="#ffffff")
        header = tk.Frame(self.root, bg="#0d0d12")
        header.pack(fill="x", padx=24, pady=(20, 8))
        tk.Label(header, text="MalekPlayer", fg="#c084fc", bg="#0d0d12",
                 font=("Segoe UI", 22, "bold")).pack(anchor="e")
        tk.Label(header, text="مركز الاتصال بين الهاتف والكمبيوتر",
                 fg="#e9d5ff", bg="#0d0d12", font=("Segoe UI", 12)).pack(anchor="e")

        receive = tk.LabelFrame(self.root, text=" استقبال الملفات من الهاتف ",
                                bg="#17151f", fg="#d8b4fe", font=("Segoe UI", 11, "bold"),
                                bd=1, relief="solid", labelanchor="ne")
        receive.pack(fill="x", padx=22, pady=10, ipady=8)
        tk.Label(receive, text="افتح Ultra Share في الهاتف واختر مسح QR، ثم وجّه الكاميرا إلى الرمز أدناه.",
                 bg="#17151f", fg="#f5f3ff", font=("Segoe UI", 10)).pack(anchor="e", padx=16, pady=(8, 3))
        tk.Label(receive, text="رمز الاقتران الاحتياطي (إذا تعذر مسح QR):",
                 bg="#17151f", fg="#c4b5fd", font=("Segoe UI", 9)).pack(anchor="center")
        self.pin_label = tk.Label(receive, text=self.receive_pin, bg="#17151f",
                                  fg="#ffffff", font=("Consolas", 25, "bold"))
        self.pin_label.pack(anchor="center", pady=5)
        self.qr_label = tk.Label(receive, bg="#ffffff", bd=8, relief="flat")
        self.qr_label.pack(anchor="center", pady=5)
        tk.Button(receive, text="تحديث رمز الاتصال", command=self.refresh_qr,
                  bg="#332047", fg="white", relief="flat", padx=12, pady=5).pack(anchor="center", pady=(0, 5))
        self.ip_label = tk.Label(receive, text="", bg="#17151f", fg="#a1a1aa",
                                 font=("Segoe UI", 9))
        self.ip_label.pack(anchor="e", padx=16, pady=(0, 7))
        self.refresh_qr()

        send = tk.LabelFrame(self.root, text=" إرسال الملفات إلى الهاتف ",
                             bg="#17151f", fg="#d8b4fe", font=("Segoe UI", 11, "bold"),
                             bd=1, relief="solid", labelanchor="ne")
        send.pack(fill="x", padx=22, pady=10, ipady=8)
        self.host_var = tk.StringVar()
        self.phone_pin_var = tk.StringVar()
        self.files: list[Path] = []
        self._field(send, "عنوان IP للهاتف (يمكن البحث عنه تلقائياً):", self.host_var)
        self._field(send, "رمز الاقتران الظاهر في الهاتف (9 أرقام):", self.phone_pin_var, show="•")
        actions = tk.Frame(send, bg="#17151f")
        actions.pack(fill="x", padx=14, pady=8)
        self.choose_button = tk.Button(actions, text="اختيار فيديوهات أو صور أو صوتيات",
                                       command=self.choose_files, bg="#332047", fg="white",
                                       activebackground="#4c2b68", relief="flat", padx=12, pady=8)
        self.choose_button.pack(side="right", padx=4)
        self.send_button = tk.Button(actions, text="إرسال إلى الهاتف",
                                     command=self.send_selected, bg="#8b35c9", fg="white",
                                     activebackground="#a855f7", relief="flat", padx=18, pady=8)
        self.send_button.pack(side="right", padx=4)
        self.discover_button = tk.Button(actions, text="البحث عن الهاتف تلقائياً",
                                         command=self.discover_phone, bg="#292333", fg="white",
                                         activebackground="#40334f", relief="flat", padx=12, pady=8)
        self.discover_button.pack(side="right", padx=4)
        self.files_label = tk.Label(send, text="لم تختر ملفات بعد", bg="#17151f",
                                    fg="#a1a1aa", font=("Segoe UI", 9))
        self.files_label.pack(anchor="e", padx=16, pady=(0, 3))
        tk.Label(send, text="يمكنك أيضاً سحب الملفات وإفلاتها هنا أو في نافذة البرنامج.",
                 bg="#17151f", fg="#c4b5fd", font=("Segoe UI", 9)).pack(anchor="e", padx=16, pady=(0, 8))
        self.progress = ttk.Progressbar(send, mode="determinate", maximum=100, length=500)
        self.progress.pack(fill="x", padx=16, pady=(0, 8))
        self.progress_label = tk.Label(send, text="جاهز للنقل", bg="#17151f",
                                       fg="#a1a1aa", font=("Segoe UI", 9))
        self.progress_label.pack(anchor="e", padx=16, pady=(0, 5))
        for target in (self.root, send, self.files_label):
            target.drop_target_register(DND_FILES)
            target.dnd_bind("<<Drop>>", self.drop_files)

        bottom = tk.Frame(self.root, bg="#0d0d12")
        bottom.pack(fill="x", padx=22, pady=(6, 4))
        tk.Button(bottom, text="فتح مجلد الملفات المستلمة", command=self.open_received,
                  bg="#292333", fg="white", relief="flat", padx=12, pady=7).pack(side="right", padx=4)
        tk.Button(bottom, text="فتح مجلد التنزيلات", command=self.open_downloads,
                  bg="#292333", fg="white", relief="flat", padx=12, pady=7).pack(side="right", padx=4)
        tk.Label(bottom, text=str(self.output_dir), bg="#0d0d12", fg="#a1a1aa",
                 font=("Segoe UI", 8)).pack(side="left")

        self.status = tk.Label(self.root, text="جارٍ تشغيل خدمة الاتصال الآمن...",
                               bg="#0d0d12", fg="#c4b5fd", anchor="e",
                               font=("Segoe UI", 10))
        self.status.pack(fill="x", padx=24, pady=(6, 2))
        self.log = tk.Text(self.root, height=6, bg="#111018", fg="#e4e4e7",
                           insertbackground="white", relief="flat", wrap="word",
                           font=("Segoe UI", 9), state="disabled")
        self.log.pack(fill="both", expand=True, padx=22, pady=(4, 16))

    def refresh_qr(self) -> None:
        hosts = local_ipv4_addresses()
        if not hosts:
            self.qr_label.configure(image="", text="اتصل بشبكة Wi-Fi أو بنقطة اتصال الهاتف",
                                    fg="#27212f", font=("Segoe UI", 10), width=32, height=5)
            self.qr_photo = None
            self.ip_label.configure(text="لم يتم العثور على عنوان شبكة محلي.")
            return
        try:
            payload = create_receiver_qr_payload(hosts, self.receive_pin)
            buffer = io.BytesIO()
            segno.make(payload, error="m").save(buffer, kind="png", scale=4, border=4)
            self.qr_photo = tk.PhotoImage(data=base64.b64encode(buffer.getvalue()).decode("ascii"))
            self.qr_label.configure(image=self.qr_photo, text="", width=0, height=0)
            self.ip_label.configure(text="عنوان الكمبيوتر: " + "  •  ".join(hosts))
        except Exception as exc:
            self.qr_label.configure(image="", text="تعذر إنشاء رمز QR", fg="#b91c1c")
            self.qr_photo = None
            self.ip_label.configure(text=str(exc))

    def _field(self, parent: tk.Widget, label: str, variable: tk.StringVar,
               show: str | None = None) -> None:
        tk.Label(parent, text=label, bg="#17151f", fg="#e4e4e7",
                 font=("Segoe UI", 9)).pack(anchor="e", padx=16, pady=(5, 2))
        entry = tk.Entry(parent, textvariable=variable, justify="right", show=show,
                         bg="#24212d", fg="white", insertbackground="white",
                         relief="flat", font=("Segoe UI", 11))
        entry.pack(fill="x", padx=14, ipady=7)

    def _log(self, message: str) -> None:
        self.log.configure(state="normal")
        self.log.insert("end", message + "\n")
        self.log.see("end")
        self.log.configure(state="disabled")

    def _start_services(self) -> None:
        threading.Thread(target=self._receive_loop, daemon=True, name="mp-v2-receiver").start()
        threading.Thread(target=self._control_loop, daemon=True, name="mp-mpc2-control").start()
        threading.Thread(target=self._discovery_loop, daemon=True, name="mp-discovery").start()
        self.status.configure(text="الكمبيوتر جاهز لاستقبال الملفات. أبقِ هذه النافذة مفتوحة.")

    def _receive_loop(self) -> None:
        while not self.stop_event.is_set():
            try:
                def report_progress(done: int, total: int, name: str, index: int, count: int) -> None:
                    percent = int(done * 100 / total) if total else 100
                    self.events.put(("progress", percent, done, total, name, index, count, "استقبال"))
                results = receive_batch_v2(
                    DEFAULT_V2_PORT, self.receive_pin, self.output_dir,
                    on_progress=report_progress
                )
                completed = sum(item.get("status") == 2 for item in results)
                names = [str(item.get("name", "ملف")) for item in results if item.get("status") == 2]
                self.events.put(("received", completed, len(results), names))
            except (OSError, ValueError, PermissionError, ConnectionError) as exc:
                if not self.stop_event.is_set():
                    self.events.put(("log", f"تعذر استقبال دفعة: {exc}"))
                    time.sleep(0.5)

    def _control_loop(self) -> None:
        while not self.stop_event.is_set():
            try:
                def approve(peer_name: str, peer_host: str) -> bool:
                    decision = threading.Event()
                    response = {"approved": False}
                    self.events.put(("approval", peer_name, peer_host, decision, response))
                    if not decision.wait(95):
                        return False
                    return bool(response["approved"])
                serve_control_once(CONTROL_PORT, self.receive_pin, "MalekPlayer Desktop", approve)
            except (OSError, ValueError, PermissionError, ConnectionError) as exc:
                if not self.stop_event.is_set():
                    self.events.put(("log", f"طلب اقتران غير مكتمل: {exc}"))
                    time.sleep(0.5)

    def _discovery_loop(self) -> None:
        while not self.stop_event.is_set():
            try:
                discovery_responder(DISCOVERY_PORT, DEFAULT_V2_PORT,
                                    "MalekPlayer Desktop", DEFAULT_V2_PORT)
            except OSError as exc:
                if not self.stop_event.is_set():
                    self.events.put(("log", f"تعذر تشغيل اكتشاف الأجهزة: {exc}"))
                    time.sleep(1)

    def _poll_events(self) -> None:
        try:
            while True:
                event = self.events.get_nowait()
                if event[0] == "log":
                    self._log(event[1])
                elif event[0] == "received":
                    _, count, total, names = event
                    self.status.configure(text=f"اكتمل استقبال {count} من {total} ملف.")
                    self._log("وصلت الملفات: " + (", ".join(names) if names else "تم التحقق من الدفعة"))
                    messagebox.showinfo("MalekPlayer", f"تم استقبال {count} ملف بنجاح.")
                elif event[0] == "approval":
                    _, name, host, decision, response = event
                    approved = messagebox.askyesno(
                        "طلب اتصال جديد",
                        f"الجهاز {name}\nالعنوان: {host}\n\nهل تسمح له بالاتصال بهذا الكمبيوتر؟"
                    )
                    response["approved"] = approved
                    decision.set()
                    self._log(("تمت الموافقة على " if approved else "تم رفض ") + f"اتصال {name} ({host})")
                elif event[0] == "update_available":
                    _, latest_commit = event
                    if messagebox.askyesno(
                        "يتوفر تحديث لـ MalekPlayer",
                        "توجد نسخة أحدث من برنامج الكمبيوتر. هل تريد فتح صفحة التحميل الرسمية؟"
                    ):
                        webbrowser.open(DESKTOP_RELEASE_PAGE)
                elif event[0] == "discovered":
                    _, devices = event
                    self.discover_button.configure(state="normal")
                    if not devices:
                        self.status.configure(text="لم يتم العثور على هاتف MalekPlayer. تأكد من الشبكة نفسها وأن شاشة الاستقبال مفتوحة.")
                        self._log("لم يتم العثور على هاتف؛ يمكنك إدخال عنوان IP يدوياً.")
                    else:
                        host, port, name = devices[0]
                        self.host_var.set(host)
                        self.status.configure(text=f"تم العثور على الهاتف: {name} ({host}). أدخل رمز الاقتران الظاهر في الهاتف.")
                        self._log("الأجهزة المكتشفة: " + "، ".join(f"{name} ({host})" for host, port, name in devices))
                        if len(devices) > 1:
                            self._log("تم اختيار أول جهاز تلقائياً؛ غيّر عنوان IP يدوياً إذا أردت جهازاً آخر.")
                elif event[0] == "progress":
                    _, percent, transferred, total, name, index, count, direction = event
                    self.progress.configure(value=percent)
                    self.progress_label.configure(
                        text=f"{direction}: {percent}% • {index}/{count} • {name} • {transferred:,}/{total:,} بايت"
                    )
                elif event[0] == "send_done":
                    _, complete, failed = event
                    self.send_button.configure(state="normal")
                    self.progress.configure(value=100 if failed == 0 else self.progress["value"])
                    self.progress_label.configure(text="اكتمل النقل" if failed == 0 else "انتهى النقل مع ملفات غير مكتملة")
                    self.status.configure(text=f"انتهى الإرسال: {complete} ناجح، {failed} غير مكتمل.")
                    self._log(f"نتيجة الإرسال: {complete} ناجح، {failed} غير مكتمل.")
                    if failed == 0:
                        messagebox.showinfo("MalekPlayer", f"تم إرسال {complete} ملف بنجاح.")
                    else:
                        messagebox.showwarning("نتيجة الإرسال", f"نجح {complete} ملف، ولم يكتمل {failed}.")
                elif event[0] == "send_error":
                    self.send_button.configure(state="normal")
                    self.progress_label.configure(text="توقف النقل — راجع سبب الخطأ في السجل")
                    self.status.configure(text="لم يكتمل الإرسال.")
                    self._log("فشل الإرسال: " + event[1])
                    messagebox.showerror("تعذر الإرسال", event[1])
        except queue.Empty:
            pass
        if not self.stop_event.is_set():
            self.root.after(150, self._poll_events)

    def _update_check_worker(self) -> None:
        if not BUILD_COMMIT or BUILD_COMMIT == "development":
            return
        try:
            request = urllib.request.Request(
                DESKTOP_RELEASE_API,
                headers={"Accept": "application/vnd.github+json", "User-Agent": "MalekPlayer-Desktop"}
            )
            with urllib.request.urlopen(request, timeout=4) as response:
                release = json.loads(response.read(256 * 1024).decode("utf-8"))
            latest_commit = str(release.get("target_commitish", "")).strip()
            if latest_commit and latest_commit != BUILD_COMMIT:
                self.events.put(("update_available", latest_commit))
        except Exception:
            # Update checks are optional; the app and local transfers work offline.
            return

    def discover_phone(self) -> None:
        self.discover_button.configure(state="disabled")
        self.status.configure(text="جارٍ البحث عن هواتف MalekPlayer على الشبكة المحلية...")
        threading.Thread(target=self._discover_worker, daemon=True, name="mp-phone-discovery").start()

    def _discover_worker(self) -> None:
        try:
            devices = discover_devices(timeout=3.0, port=DISCOVERY_PORT)
            self.events.put(("discovered", devices))
        except Exception as exc:
            self.events.put(("log", f"تعذر البحث عن الهاتف: {exc}"))
            self.events.put(("discovered", []))

    def _set_files(self, paths: list[str | Path]) -> None:
        accepted: list[Path] = []
        for item in paths:
            path = Path(item).expanduser()
            if path.is_file() and path not in accepted:
                accepted.append(path)
        if accepted:
            self.files = accepted
            total = sum(path.stat().st_size for path in self.files)
            self.files_label.configure(text=f"تم اختيار {len(self.files)} ملف — {total:,} بايت")
            self.progress.configure(value=0)
            self.progress_label.configure(text="الملفات جاهزة للإرسال")

    def drop_files(self, event) -> str:
        try:
            dropped = [item for item in self.root.tk.splitlist(event.data) if item]
            self._set_files(dropped)
            if not dropped:
                self._log("لم يتم العثور على ملفات صالحة في العناصر المسحوبة.")
        except (OSError, tk.TclError, ValueError) as exc:
            self._log(f"تعذر إضافة الملفات المسحوبة: {exc}")
        return "break"

    def choose_files(self) -> None:
        selected = filedialog.askopenfilenames(
            title="اختر ملفات الوسائط",
            filetypes=[
                ("ملفات الوسائط", "*.mp4 *.mkv *.mov *.webm *.avi *.mp3 *.m4a *.aac *.wav *.flac *.ogg *.jpg *.jpeg *.png *.gif *.webp"),
                ("كل الملفات", "*.*"),
            ],
        )
        if selected:
            self._set_files(list(selected))

    def send_selected(self) -> None:
        host = self.host_var.get().strip()
        pin = self.phone_pin_var.get().strip()
        if not is_lan_ipv4(host):
            messagebox.showwarning("بيانات غير صحيحة", "أدخل عنوان IP محليًا للهاتف، مثل 192.168.1.25.")
            return
        try:
            secret = get_secret(pin)
        except ValueError:
            messagebox.showwarning("رمز غير صحيح", "أدخل رمز الاقتران المكوّن من 9 أرقام كما يظهر في الهاتف.")
            return
        if not self.files:
            messagebox.showwarning("لم تختر ملفات", "اختر ملفًا واحدًا على الأقل أولًا.")
            return
        self.send_button.configure(state="disabled")
        self.progress.configure(value=0)
        self.progress_label.configure(text="جارٍ بدء الاتصال الآمن...")
        threading.Thread(target=self._send_worker, args=(host, secret, list(self.files)),
                         daemon=True, name="mp-v2-sender").start()

    def _send_worker(self, host: str, secret: str, paths: list[Path]) -> None:
        try:
            self.events.put(("log", f"طلب اتصال بالهاتف {host}... وافق على الطلب من شاشة الهاتف."))
            with connect_control_session(host, CONTROL_PORT, secret, "MalekPlayer Desktop") as control:
                def report_progress(done: int, total: int, name: str, index: int, count: int) -> None:
                    percent = int(done * 100 / total) if total else 100
                    self.events.put(("progress", percent, done, total, name, index, count, "إرسال"))
                results = send_batch_v2(host, DEFAULT_V2_PORT, secret, paths, on_progress=report_progress)
                if control.error:
                    raise ConnectionError(f"انقطع اتصال التحكم: {control.error}")
            complete = sum(item.get("status") == 2 for item in results)
            failed = len(results) - complete
            self.events.put(("send_done", complete, failed))
        except Exception as exc:
            self.events.put(("send_error", str(exc)))

    def open_received(self) -> None:
        import os
        import subprocess
        import sys
        try:
            if sys.platform == "win32":
                os.startfile(str(self.output_dir))
            elif sys.platform == "darwin":
                subprocess.Popen(["open", str(self.output_dir)])
            else:
                subprocess.Popen(["xdg-open", str(self.output_dir)])
        except OSError as exc:
            messagebox.showerror("تعذر فتح المجلد", str(exc))

    def open_downloads(self) -> None:
        downloads = Path.home() / "Downloads"
        if not downloads.is_dir():
            messagebox.showinfo("مجلد التنزيلات", "لم يتم العثور على مجلد Downloads في حساب Windows.")
            return
        try:
            import os
            if __import__("sys").platform == "win32":
                os.startfile(str(downloads))
            else:
                import subprocess
                subprocess.Popen(["open" if __import__("sys").platform == "darwin" else "xdg-open", str(downloads)])
        except OSError as exc:
            messagebox.showerror("تعذر فتح مجلد التنزيلات", str(exc))

    def close(self) -> None:
        self.stop_event.set()
        self.root.destroy()


def main() -> None:
    root = TkinterDnD.Tk()
    MalekPlayerDesktop(root)
    root.mainloop()


if __name__ == "__main__":
    main()

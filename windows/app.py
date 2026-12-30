# -*- coding: utf-8 -*-
"""LeanMirror for Windows - single-page universal mirroring host (send + receive), protocol v2."""
import json
import os
import platform
import socket
import struct
import sys
import threading
import time
from pathlib import Path

from PySide6.QtCore import QObject, QPoint, QRect, QSize, Qt, QTimer, Signal
from PySide6.QtGui import QColor, QFont, QImage, QPainter, QPen
from PySide6.QtWidgets import (
    QApplication, QButtonGroup, QComboBox, QFrame, QGridLayout, QHBoxLayout, QLabel,
    QLineEdit, QMainWindow, QPushButton, QRadioButton, QScrollArea, QSizePolicy,
    QSpinBox, QStackedWidget, QVBoxLayout, QWidget,
)

import engine
import protocol as P

SETTINGS_PATH = Path.home() / ".leanmirror-windows.json"
DEFAULT_NAME = platform.node() or "Windows PC"


# =============================================================================================
# LAN discovery (UDP 47810): responder so Android devices see this PC + client browser
# =============================================================================================
def local_ip():
    try:
        s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        s.connect(("8.8.8.8", 80))
        ip = s.getsockname()[0]
        s.close()
        return ip
    except Exception:
        try:
            return socket.gethostbyname(socket.gethostname())
        except Exception:
            return "127.0.0.1"


def broadcast_addrs(ip):
    out = ["255.255.255.255"]
    try:
        parts = ip.split(".")
        if len(parts) == 4 and not ip.startswith("127."):
            out.append(".".join(parts[:3] + ["255"]))
    except Exception:
        pass
    return out


class Discovery:
    def __init__(self, get_name, on_devices, get_scale=None):
        self.get_name = get_name
        self.on_devices = on_devices
        self.get_scale = get_scale or (lambda: 0)
        self.ip = local_ip()
        self.running = False
        self.threads = []
        self.devices = {}
        self.lock = threading.Lock()

    def start(self):
        self.running = True
        for target, name in ((self._responder, "LMDiscoverResp"), (self._browser, "LMDiscover")):
            t = threading.Thread(target=target, name=name, daemon=True)
            t.start()
            self.threads.append(t)

    def stop(self):
        self.running = False
        for t in self.threads:
            t.join(timeout=0.4)
        self.threads = []

    def _responder(self):
        try:
            s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
            s.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
            try:
                s.setsockopt(socket.SOL_SOCKET, socket.SO_BROADCAST, 1)
            except Exception:
                pass
            s.bind(("0.0.0.0", P.DISCOVERY_PORT))
            s.settimeout(0.3)
        except Exception:
            return
        while self.running:
            try:
                data, addr = s.recvfrom(512)
            except socket.timeout:
                continue
            except Exception:
                break
            try:
                msg = data.decode("utf-8", "replace").strip()
            except Exception:
                continue
            if not msg.startswith("LEANMIRROR/1 DISCOVER"):
                continue
            name = (self.get_name() or DEFAULT_NAME).replace("\t", " ").replace("\n", " ").strip()
            reply = (P.HERE_PREFIX + "%d %d %d " % (P.VIDEO_PORT, P.AUDIO_PORT, P.HTTP_PORT)
                     + name + "\t" + "Windows" + "\tdesktop\n")
            try:
                s.sendto(reply.encode("utf-8"), addr)
            except Exception:
                pass
        try:
            s.close()
        except Exception:
            pass

    def _browser(self):
        try:
            s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
            s.setsockopt(socket.SOL_SOCKET, socket.SO_BROADCAST, 1)
            s.bind(("", 0))
            s.settimeout(0.1)
        except Exception:
            return
        last_send = 0.0
        while self.running:
            now = time.monotonic()
            if now - last_send > 2.0:
                last_send = now
                for b in broadcast_addrs(self.ip):
                    try:
                        s.sendto(P.DISCOVER_MSG, (b, P.DISCOVERY_PORT))
                    except Exception:
                        pass
            try:
                data, addr = s.recvfrom(1024)
            except socket.timeout:
                data = None
            except Exception:
                break
            if data:
                try:
                    msg = data.decode("utf-8", "replace").strip()
                except Exception:
                    msg = ""
                if msg.startswith(P.HERE_PREFIX):
                    rest = msg[len(P.HERE_PREFIX):]
                    parts = rest.split(" ", 3)
                    if len(parts) == 4:
                        meta = parts[3].split("\t")
                        name = meta[0].strip() if meta else ""
                        model = meta[1].strip() if len(meta) > 1 else ""
                        typ = meta[2].strip() if len(meta) > 2 else "device"
                        ip = addr[0]
                        if ip != self.ip:
                            with self.lock:
                                self.devices[ip] = {"ip": ip, "name": name or ip, "model": model, "type": typ,
                                                    "last": time.monotonic()}
            changed = False
            with self.lock:
                dead = [k for k, v in self.devices.items() if now - v["last"] > 8.0]
                for k in dead:
                    self.devices.pop(k, None)
                    changed = True
                devs = sorted(self.devices.values(), key=lambda d: (d["name"].lower(), d["ip"]))
            if changed or data:
                try:
                    self.on_devices(devs)
                except Exception:
                    pass
        try:
            s.close()
        except Exception:
            pass


# =============================================================================================
# UI widgets
# =============================================================================================
class Bridge(QObject):
    devices = Signal(list)
    videoFrame = Signal(bytes, int, int)
    videoStarted = Signal(str)
    videoClosed = Signal()
    audioStarted = Signal(str)
    sendError = Signal(str)
    castStopped = Signal(str)


class VideoWidget(QWidget):
    def __init__(self):
        super().__init__()
        self.image = None
        self.scale_mode = 1  # 0 fill, 1 fit, 2 stretch
        self.setMinimumSize(320, 180)
        self.setAttribute(Qt.WidgetAttribute.WA_OpaquePaintEvent, True)
        self.setStyleSheet("background:#000;")

    def set_image(self, image):
        self.image = image
        self.update()

    def paintEvent(self, ev):
        p = QPainter(self)
        p.fillRect(self.rect(), QColor(0, 0, 0))
        img = self.image
        if img is None or img.isNull():
            return
        p.setRenderHint(QPainter.RenderHint.SmoothPixmapTransform, False)
        w, h = self.width(), self.height()
        iw, ih = img.width(), img.height()
        if iw <= 0 or ih <= 0:
            return
        if self.scale_mode == 2:
            target = QRect(0, 0, w, h)
        else:
            scale = min(w / iw, h / ih) if self.scale_mode == 1 else max(w / iw, h / ih)
            tw, th = int(iw * scale), int(ih * scale)
            target = QRect((w - tw) // 2, (h - th) // 2, tw, th)
        p.drawImage(target, img)


class DeviceCard(QFrame):
    clicked = Signal(str, str)

    def __init__(self, dev):
        super().__init__()
        self.dev = dev
        self.setObjectName("card")
        self.setFixedSize(190, 176)
        self.setCursor(Qt.CursorShape.PointingHandCursor)
        lay = QVBoxLayout(self)
        lay.setContentsMargins(12, 14, 12, 12)
        lay.setSpacing(3)
        lay.setAlignment(Qt.AlignmentFlag.AlignHCenter | Qt.AlignmentFlag.AlignTop)
        typ = (dev.get("type") or "device").lower()
        glyph = {"tv": "TV", "phone": "CEL", "tablet": "TAB", "desktop": "PC"}.get(typ, "DEV")
        badge = QLabel(glyph)
        badge.setAlignment(Qt.AlignmentFlag.AlignCenter)
        badge.setFixedSize(64, 64)
        badge.setStyleSheet("background:#2F6FED;color:white;border-radius:32px;font-weight:700;font-size:15px;")
        lay.addWidget(badge, alignment=Qt.AlignmentFlag.AlignHCenter)
        lay.addSpacing(4)
        n = QLabel(dev.get("name") or dev.get("ip"))
        n.setAlignment(Qt.AlignmentFlag.AlignCenter)
        n.setStyleSheet("font-weight:700;font-size:14px;color:#EAF1FA;")
        lay.addWidget(n)
        ip = QLabel(dev.get("ip", ""))
        ip.setAlignment(Qt.AlignmentFlag.AlignCenter)
        ip.setStyleSheet("color:#9DB3CE;font-size:12px;")
        lay.addWidget(ip)
        m = QLabel(dev.get("model") or dev.get("type") or "")
        m.setAlignment(Qt.AlignmentFlag.AlignCenter)
        m.setStyleSheet("color:#7F93AD;font-size:11px;")
        lay.addWidget(m)

    def mousePressEvent(self, ev):
        if ev.button() == Qt.MouseButton.LeftButton:
            self.clicked.emit(self.dev.get("ip", ""), self.dev.get("name", self.dev.get("ip", "")))


# =============================================================================================
# Main window
# =============================================================================================
class MainWindow(QMainWindow):
    def __init__(self):
        super().__init__()
        self.setWindowTitle("LeanMirror")
        self.resize(1120, 780)
        self.setMinimumSize(820, 600)
        self.bridge = Bridge()
        self.bridge.devices.connect(self._on_devices)
        self.bridge.videoFrame.connect(self._on_video_frame)
        self.bridge.videoStarted.connect(self._on_video_started)
        self.bridge.videoClosed.connect(self._on_video_closed)
        self.bridge.sendError.connect(self._on_send_error)
        self.bridge.castStopped.connect(self._on_cast_stopped)

        self.settings = self._load_settings()
        self.ip = local_ip()
        self.cast_target = None
        self.cast_name = ""
        self.video_sender = None
        self.audio_sender = None
        self.receiver = None
        self.receiving_ip = ""
        self.discovery = None
        self.devices = []
        self._build_ui()
        self._apply_styles()
        self._start_services()
        self._refresh_header()
        self._update_cast_ui()

    # ---- settings ----
    def _load_settings(self):
        d = {"name": DEFAULT_NAME, "game_mode": False, "bitrate": P.MOVIE_BITRATE_MBPS,
             "scale_mode": 1, "receive_scale": 1}
        try:
            if SETTINGS_PATH.exists():
                d.update(json.loads(SETTINGS_PATH.read_text(encoding="utf-8")))
        except Exception:
            pass
        if d.get("game_mode"):
            d["bitrate"] = max(P.GAME_BITRATE_FLOOR, min(50, int(d.get("bitrate", P.GAME_BITRATE_MBPS))))
            if d["bitrate"] > 24:
                d["bitrate"] = P.GAME_BITRATE_MBPS
        else:
            d["bitrate"] = max(P.MOVIE_BITRATE_FLOOR, min(50, int(d.get("bitrate", P.MOVIE_BITRATE_MBPS))))
            if d["bitrate"] < P.MOVIE_BITRATE_FLOOR:
                d["bitrate"] = P.MOVIE_BITRATE_MBPS
        return d

    def _save_settings(self):
        try:
            SETTINGS_PATH.write_text(json.dumps(self.settings, ensure_ascii=False, indent=2), encoding="utf-8")
        except Exception:
            pass

    def _device_name(self):
        return (self.settings.get("name") or DEFAULT_NAME).strip() or DEFAULT_NAME

    # ---- UI ----
    def _build_ui(self):
        root = QWidget()
        self.setCentralWidget(root)
        outer = QVBoxLayout(root)
        outer.setContentsMargins(0, 0, 0, 0)
        outer.setSpacing(0)

        # Header
        header = QWidget()
        header.setObjectName("header")
        hl = QHBoxLayout(header)
        hl.setContentsMargins(22, 14, 18, 12)
        titles = QVBoxLayout()
        titles.setSpacing(0)
        self.title_lbl = QLabel("LeanMirror")
        self.title_lbl.setObjectName("title")
        self.sub_lbl = QLabel("")
        self.sub_lbl.setObjectName("subtitle")
        titles.addWidget(self.title_lbl)
        titles.addWidget(self.sub_lbl)
        hl.addLayout(titles)
        hl.addStretch(1)
        self.gear_btn = QPushButton("\u2699")
        self.gear_btn.setObjectName("gear")
        self.gear_btn.setFixedSize(44, 44)
        self.gear_btn.setCursor(Qt.CursorShape.PointingHandCursor)
        self.gear_btn.clicked.connect(self._toggle_settings)
        hl.addWidget(self.gear_btn)
        outer.addWidget(header)

        self.pages = QStackedWidget()
        outer.addWidget(self.pages, 1)
        self.home_page = self._build_home_page()
        self.settings_page = self._build_settings_page()
        self.receive_page = self._build_receive_page()
        self.pages.addWidget(self.home_page)
        self.pages.addWidget(self.settings_page)
        self.pages.addWidget(self.receive_page)
        self.pages.setCurrentWidget(self.home_page)

    def _build_home_page(self):
        page = QWidget()
        v = QVBoxLayout(page)
        v.setContentsMargins(22, 12, 22, 18)
        v.setSpacing(12)

        # Status card
        status = QFrame()
        status.setObjectName("statusCard")
        sl = QHBoxLayout(status)
        sl.setContentsMargins(14, 10, 12, 10)
        self.status_dot = QLabel("\u25CF")
        self.status_dot.setStyleSheet("color:#5B82F6;font-size:15px;")
        self.status_lbl = QLabel("N\u00e3o espelhando")
        self.status_lbl.setObjectName("statusText")
        self.stop_btn = QPushButton("Parar espelhamento")
        self.stop_btn.setObjectName("dangerBtn")
        self.stop_btn.setCursor(Qt.CursorShape.PointingHandCursor)
        self.stop_btn.clicked.connect(self.stop_cast)
        self.stop_btn.setVisible(False)
        sl.addWidget(self.status_dot)
        sl.addWidget(self.status_lbl, 1)
        sl.addWidget(self.stop_btn)
        v.addWidget(status)

        # Devices header row
        row = QHBoxLayout()
        lbl = QLabel("Dispositivos online")
        lbl.setObjectName("sectionTitle")
        row.addWidget(lbl)
        row.addStretch(1)
        self.count_lbl = QLabel("0")
        self.count_lbl.setObjectName("countBadge")
        self.count_lbl.setAlignment(Qt.AlignmentFlag.AlignCenter)
        self.count_lbl.setFixedSize(38, 38)
        row.addWidget(self.count_lbl)
        self.refresh_btn = QPushButton("\u21BB")
        self.refresh_btn.setObjectName("iconBtn")
        self.refresh_btn.setFixedSize(38, 38)
        self.refresh_btn.setCursor(Qt.CursorShape.PointingHandCursor)
        self.refresh_btn.clicked.connect(self._refresh_devices_now)
        row.addWidget(self.refresh_btn)
        v.addLayout(row)

        # Device grid
        self.scroll = QScrollArea()
        self.scroll.setWidgetResizable(True)
        self.scroll.setFrameShape(QFrame.Shape.NoFrame)
        self.grid_host = QWidget()
        self.grid_host.setStyleSheet("background:transparent;")
        self.grid = QGridLayout(self.grid_host)
        self.grid.setContentsMargins(0, 4, 0, 4)
        self.grid.setSpacing(12)
        self.grid.setAlignment(Qt.AlignmentFlag.AlignLeft | Qt.AlignmentFlag.AlignTop)
        self.scroll.setWidget(self.grid_host)
        v.addWidget(self.scroll, 1)

        self.empty_lbl = QLabel("Nenhum dispositivo encontrado ainda.\n"
                                "Use a engrenagem \u2192 Conex\u00e3o manual para digitar um IP.")
        self.empty_lbl.setAlignment(Qt.AlignmentFlag.AlignCenter)
        self.empty_lbl.setStyleSheet("color:#7F93AD;font-size:13px;")
        v.addWidget(self.empty_lbl)
        return page

    def _build_settings_page(self):
        page = QWidget()
        v = QVBoxLayout(page)
        v.setContentsMargins(22, 12, 22, 18)
        v.setSpacing(14)

        top = QHBoxLayout()
        t = QLabel("Configura\u00e7\u00f5es")
        t.setObjectName("sectionTitle")
        top.addWidget(t)
        top.addStretch(1)
        close = QPushButton("Fechar")
        close.setObjectName("secondaryBtn")
        close.setCursor(Qt.CursorShape.PointingHandCursor)
        close.clicked.connect(self._toggle_settings)
        top.addWidget(close)
        v.addLayout(top)

        # This device
        c1 = QFrame()
        c1.setObjectName("card")
        l1 = QVBoxLayout(c1)
        l1.setContentsMargins(16, 12, 16, 14)
        l1.setSpacing(6)
        h1 = QLabel("Este dispositivo")
        h1.setObjectName("cardTitle")
        l1.addWidget(h1)
        self.name_edit = QLineEdit(self._device_name())
        self.name_edit.setMaxLength(40)
        self.name_edit.editingFinished.connect(self._on_name_changed)
        l1.addWidget(self.name_edit)
        info = QLabel("IP local: %s  \u2022  Windows (%s)" % (self.ip, platform.release()))
        info.setStyleSheet("color:#8FA5BF;font-size:12px;")
        l1.addWidget(info)
        v.addWidget(c1)

        # Manual connection
        c2 = QFrame()
        c2.setObjectName("card")
        l2 = QVBoxLayout(c2)
        l2.setContentsMargins(16, 12, 16, 14)
        l2.setSpacing(6)
        h2 = QLabel("Conex\u00e3o manual")
        h2.setObjectName("cardTitle")
        l2.addWidget(h2)
        r2 = QHBoxLayout()
        self.ip_edit = QLineEdit()
        self.ip_edit.setPlaceholderText("IP do dispositivo (ex.: 192.168.0.80)")
        self.manual_btn = QPushButton("Transmitir para este IP")
        self.manual_btn.setObjectName("primaryBtn")
        self.manual_btn.setCursor(Qt.CursorShape.PointingHandCursor)
        self.manual_btn.clicked.connect(self._manual_cast)
        r2.addWidget(self.ip_edit, 1)
        r2.addWidget(self.manual_btn)
        l2.addLayout(r2)
        v.addWidget(c2)

        # Quality
        c3 = QFrame()
        c3.setObjectName("card")
        l3 = QVBoxLayout(c3)
        l3.setContentsMargins(16, 12, 16, 14)
        l3.setSpacing(6)
        h3 = QLabel("Qualidade")
        h3.setObjectName("cardTitle")
        l3.addWidget(h3)
        self.rb_game = QRadioButton("Modo jogo (24 Mbps, piso 18) \u2014 lat\u00eancia m\u00ednima")
        self.rb_movie = QRadioButton("Modo filme (30 Mbps, piso 24) \u2014 estabilidade + sincronia A/V 1:1")
        self.mode_group = QButtonGroup(self)
        self.mode_group.addButton(self.rb_game)
        self.mode_group.addButton(self.rb_movie)
        if self.settings.get("game_mode"):
            self.rb_game.setChecked(True)
        else:
            self.rb_movie.setChecked(True)
        self.rb_game.toggled.connect(self._on_mode_changed)
        l3.addWidget(self.rb_game)
        l3.addWidget(self.rb_movie)
        br = QHBoxLayout()
        br.addWidget(QLabel("Taxa de v\u00eddeo:"))
        self.bitrate_spin = QSpinBox()
        self.bitrate_spin.setRange(8, 50)
        self.bitrate_spin.setSuffix(" Mbps")
        self.bitrate_spin.setValue(int(self.settings.get("bitrate", P.MOVIE_BITRATE_MBPS)))
        self.bitrate_spin.valueChanged.connect(self._on_bitrate_changed)
        br.addWidget(self.bitrate_spin)
        br.addStretch(1)
        l3.addLayout(br)
        desc = QLabel("O v\u00eddeo sai em H.264 1080p60 e o \u00e1udio em Opus 192 kbps est\u00e9reo (48 kHz) "
                      "por UDP com FEC 3+2, com fallback autom\u00e1tico para TCP. No modo jogo o v\u00eddeo "
                      "do receptor aparece imediatamente; no modo filme ele acompanha o rel\u00f3gio do \u00e1udio.")
        desc.setWordWrap(True)
        desc.setStyleSheet("color:#8FA5BF;font-size:12px;")
        l3.addWidget(desc)
        v.addWidget(c3)

        # Receiver display
        c4 = QFrame()
        c4.setObjectName("card")
        l4 = QHBoxLayout(c4)
        l4.setContentsMargins(16, 12, 16, 12)
        l4.addWidget(QLabel("Escala ao receber:"))
        self.recv_scale = QComboBox()
        self.recv_scale.addItems(["Preencher", "Ajustar", "Esticar"])
        self.recv_scale.setCurrentIndex(int(self.settings.get("receive_scale", 1)) % 3)
        self.recv_scale.currentIndexChanged.connect(self._on_recv_scale_changed)
        l4.addWidget(self.recv_scale)
        l4.addStretch(1)
        v.addWidget(c4)

        v.addStretch(1)
        return page

    def _build_receive_page(self):
        page = QWidget()
        v = QVBoxLayout(page)
        v.setContentsMargins(0, 0, 0, 0)
        v.setSpacing(0)
        bar = QFrame()
        bar.setObjectName("recvBar")
        bl = QHBoxLayout(bar)
        bl.setContentsMargins(14, 8, 14, 8)
        self.recv_lbl = QLabel("Recebendo")
        self.recv_lbl.setStyleSheet("color:#EAF1FA;font-weight:600;")
        self.recv_stop = QPushButton("Parar")
        self.recv_stop.setObjectName("dangerBtn")
        self.recv_stop.setCursor(Qt.CursorShape.PointingHandCursor)
        self.recv_stop.clicked.connect(self._stop_receiving)
        bl.addWidget(self.recv_lbl, 1)
        bl.addWidget(self.recv_stop)
        v.addWidget(bar)
        self.video_widget = VideoWidget()
        self.video_widget.scale_mode = int(self.settings.get("receive_scale", 1)) % 3
        v.addWidget(self.video_widget, 1)
        return page

    def _apply_styles(self):
        self.setStyleSheet("""
            QMainWindow, QWidget { background:#081120; color:#EAF1FA; font-family:'Segoe UI',Arial,sans-serif; }
            #header { background:#0B1526; border-bottom:1px solid #1B2B45; }
            #title { font-size:22px; font-weight:800; color:#F3F7FD; }
            #subtitle { color:#8FA5BF; font-size:12px; }
            #gear, #iconBtn { background:#13233D; color:#EAF1FA; border:1px solid #24395A; border-radius:9px; font-size:20px; font-weight:700; }
            #gear:hover, #iconBtn:hover { background:#1A3052; }
            #statusCard { background:#101F37; border:1px solid #1E3252; border-radius:9px; }
            #statusText { font-size:13px; color:#EAF1FA; }
            #sectionTitle { font-size:16px; font-weight:700; color:#F3F7FD; }
            #countBadge { background:#13233D; border:1px solid #24395A; border-radius:9px; color:#9DB3CE; font-weight:700; }
            #card { background:#101F37; border:1px solid #1E3252; border-radius:9px; }
            #card:hover { border:1px solid #3B82F6; background:#12243F; }
            #cardTitle { font-weight:700; font-size:14px; color:#F3F7FD; }
            QLineEdit, QSpinBox, QComboBox { background:#0C1930; border:1px solid #24395A; border-radius:9px; padding:7px 9px; color:#EAF1FA; font-size:13px; }
            QRadioButton { font-size:13px; padding:3px 0; color:#DCE8F7; }
            #primaryBtn { background:#2563EB; color:white; border:none; border-radius:9px; padding:9px 14px; font-weight:700; }
            #primaryBtn:hover { background:#3B82F6; }
            #secondaryBtn { background:#13233D; color:#EAF1FA; border:1px solid #24395A; border-radius:9px; padding:8px 14px; font-weight:600; }
            #dangerBtn { background:#2A1B2B; color:#FCA5A5; border:1px solid #6B2B36; border-radius:9px; padding:7px 12px; font-weight:700; }
            #dangerBtn:hover { background:#3A1E2A; }
            #recvBar { background:#0B1526; border-bottom:1px solid #1B2B45; }
            QScrollArea { background:transparent; }
            QScrollBar:vertical { background:#0B1526; width:10px; border-radius:5px; }
            QScrollBar::handle:vertical { background:#24395A; border-radius:5px; min-height:24px; }
        """)

    # ---- services ----
    def _start_services(self):
        self.discovery = Discovery(self._device_name, self._devices_from_thread)
        self.discovery.start()
        self.receiver = engine.ReceiverServer(
            on_video_frame=lambda rgb, w, h: self.bridge.videoFrame.emit(rgb, w, h),
            on_video_started=lambda ip: self.bridge.videoStarted.emit(ip),
            on_video_closed=lambda: self.bridge.videoClosed.emit(),
            on_audio_started=lambda ip: self.bridge.audioStarted.emit(ip),
            on_audio_closed=lambda: None,
            on_error=lambda msg: self.bridge.sendError.emit(msg),
        )
        ok = self.receiver.start()
        if not ok:
            self.status_lbl.setText("Receptor n\u00e3o iniciou (portas em uso?)")

    def _refresh_header(self):
        self.sub_lbl.setText("%s  \u2022  %s" % (self._device_name(), self.ip))

    def _refresh_devices_now(self):
        if self.discovery is not None:
            try:
                self.discovery.on_devices([])
            except Exception:
                pass

    def _devices_from_thread(self, devs):
        self.bridge.devices.emit(devs)

    def _on_devices(self, devs):
        self.devices = devs
        self.count_lbl.setText(str(len(devs)))
        while self.grid.count():
            item = self.grid.takeAt(0)
            w = item.widget()
            if w is not None:
                w.deleteLater()
        cols = max(1, (self.scroll.viewport().width() - 10) // 202)
        for idx, dev in enumerate(devs):
            card = DeviceCard(dev)
            card.clicked.connect(self._on_card_clicked)
            self.grid.addWidget(card, idx // cols, idx % cols)
        self.empty_lbl.setVisible(len(devs) == 0)

    def _on_card_clicked(self, ip, name):
        self.start_cast(ip, name)

    # ---- settings actions ----
    def _toggle_settings(self):
        if self.pages.currentWidget() is self.receive_page:
            return
        if self.pages.currentWidget() is self.settings_page:
            self.pages.setCurrentWidget(self.home_page)
        else:
            self.pages.setCurrentWidget(self.settings_page)

    def _on_name_changed(self):
        n = self.name_edit.text().strip() or DEFAULT_NAME
        self.settings["name"] = n
        self._save_settings()
        self._refresh_header()

    def _on_mode_changed(self):
        game = self.rb_game.isChecked()
        self.settings["game_mode"] = game
        self.bitrate_spin.blockSignals(True)
        if game:
            self.bitrate_spin.setRange(P.GAME_BITRATE_FLOOR, 50)
            if self.bitrate_spin.value() != P.GAME_BITRATE_MBPS:
                self.bitrate_spin.setValue(P.GAME_BITRATE_MBPS)
        else:
            self.bitrate_spin.setRange(P.MOVIE_BITRATE_FLOOR, 50)
            if self.bitrate_spin.value() != P.MOVIE_BITRATE_MBPS:
                self.bitrate_spin.setValue(P.MOVIE_BITRATE_MBPS)
        self.bitrate_spin.blockSignals(False)
        self.settings["bitrate"] = self.bitrate_spin.value()
        self._save_settings()

    def _on_bitrate_changed(self, val):
        floor = P.GAME_BITRATE_FLOOR if self.settings.get("game_mode") else P.MOVIE_BITRATE_FLOOR
        if val < floor:
            self.bitrate_spin.blockSignals(True)
            self.bitrate_spin.setValue(floor)
            self.bitrate_spin.blockSignals(False)
            val = floor
        self.settings["bitrate"] = int(val)
        self._save_settings()

    def _on_recv_scale_changed(self, idx):
        self.settings["receive_scale"] = int(idx) % 3
        self.video_widget.scale_mode = int(idx) % 3
        self._save_settings()
        self.video_widget.update()

    def _manual_cast(self):
        ip = self.ip_edit.text().strip()
        if not ip:
            return
        self.start_cast(ip, ip)

    # ---- casting (send) ----
    def start_cast(self, ip, name):
        self.stop_cast(silent=True)
        game = bool(self.settings.get("game_mode"))
        bitrate = int(self.settings.get("bitrate", P.GAME_BITRATE_MBPS if game else P.MOVIE_BITRATE_MBPS))
        self.cast_target = ip
        self.cast_name = name or ip
        err_cb = lambda msg: self.bridge.sendError.emit(msg)
        self.video_sender = engine.VideoSender(ip, game, bitrate, on_error=err_cb)
        self.audio_sender = engine.AudioSender(ip, game, on_error=err_cb)
        self.video_sender.start()
        self.audio_sender.start()
        self.pages.setCurrentWidget(self.home_page)
        self._update_cast_ui()

    def stop_cast(self, silent=False):
        if self.audio_sender is not None:
            self.audio_sender.stop()
            self.audio_sender = None
        if self.video_sender is not None:
            self.video_sender.stop()
            self.video_sender = None
        self.cast_target = None
        self.cast_name = ""
        if not silent:
            self._update_cast_ui()

    def _on_send_error(self, msg):
        if self.receiver is not None and msg.startswith("receptor:"):
            self.status_lbl.setText(msg)
            return
        self.stop_cast(silent=True)
        self.status_lbl.setText(msg)
        self.status_dot.setStyleSheet("color:#F87171;font-size:15px;")
        self.stop_btn.setVisible(False)

    def _on_cast_stopped(self, msg):
        self._update_cast_ui()

    def _update_cast_ui(self):
        if self.cast_target:
            self.status_lbl.setText("Transmitindo para %s (%s)" % (self.cast_name, self.cast_target))
            self.status_dot.setStyleSheet("color:#4ADE80;font-size:15px;")
            self.stop_btn.setVisible(True)
        elif self.pages.currentWidget() is not self.receive_page:
            self.status_lbl.setText("N\u00e3o espelhando")
            self.status_dot.setStyleSheet("color:#5B82F6;font-size:15px;")
            self.stop_btn.setVisible(False)

    # ---- receiving ----
    def _on_video_started(self, ip):
        self.receiving_ip = ip
        self.recv_lbl.setText("Recebendo de %s" % ip)
        self.pages.setCurrentWidget(self.receive_page)

    def _on_video_frame(self, rgb, w, h):
        img = QImage(rgb, w, h, w * 3, QImage.Format.Format_RGB888).copy()
        self.video_widget.set_image(img)

    def _on_video_closed(self):
        self.receiving_ip = ""
        self.video_widget.set_image(None)
        if self.receiver is not None:
            self.receiver.end_session()
        if self.pages.currentWidget() is self.receive_page:
            self.pages.setCurrentWidget(self.home_page)
        self._update_cast_ui()

    def _stop_receiving(self):
        if self.receiver is not None:
            self.receiver.end_session()
        self._on_video_closed()

    def closeEvent(self, ev):
        self.stop_cast(silent=True)
        try:
            if self.receiver is not None:
                self.receiver.stop()
        except Exception:
            pass
        try:
            if self.discovery is not None:
                self.discovery.stop()
        except Exception:
            pass
        super().closeEvent(ev)


def main():
    app = QApplication(sys.argv)
    app.setApplicationName("LeanMirror")
    w = MainWindow()
    w.show()
    return app.exec()


if __name__ == "__main__":
    sys.exit(main())

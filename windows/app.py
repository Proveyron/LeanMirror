# -*- coding: utf-8 -*-
"""LeanMirror for Windows - single-page universal mirroring host (send + receive), protocol v2."""
import json
import math
import os
import platform
import re
import socket
import struct
import sys
import threading
import time
import urllib.parse
import urllib.request
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path

from PySide6.QtCore import QObject, QPoint, QPointF, QRect, QRectF, QSize, Qt, QTimer, Signal
from PySide6.QtGui import (QBrush, QColor, QCursor, QFont, QFontMetrics, QImage, QLinearGradient,
                           QPainter, QPainterPath, QPen)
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
        self.force_refresh = False

    def trigger(self):
        self.force_refresh = True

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
        self_name_prev = None
        while self.running:
            now = time.monotonic()
            if now - last_send > 2.0 or self.force_refresh:
                self.force_refresh = False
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
            self_name = (self.get_name() or DEFAULT_NAME).strip()
            if self_name != self_name_prev:
                self_name_prev = self_name
                changed = True
            with self.lock:
                old_self = self.devices.get(self.ip)
                if old_self is None or old_self.get("name") != self_name:
                    changed = True
                self.devices[self.ip] = {"ip": self.ip, "name": self_name, "model": "Windows",
                                         "type": "desktop", "last": now, "local": True}
                dead = [k for k, v in self.devices.items() if not v.get("local") and now - v["last"] > 8.0]
                for k in dead:
                    self.devices.pop(k, None)
                    changed = True
                devs = sorted(self.devices.values(),
                              key=lambda d: (not d.get("local", False), d["name"].lower(), d["ip"]))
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
    status = Signal(str)
    remoteCast = Signal(str)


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


class GlyphBadge(QWidget):
    """Round gradient device badge with a crisp vector glyph (TV, phone, tablet, desktop, cast)."""

    def __init__(self, typ, size=64):
        super().__init__()
        self.typ = (typ or "device").lower()
        self.setFixedSize(size, size)
        self.setAttribute(Qt.WidgetAttribute.WA_TransparentForMouseEvents, True)

    def paintEvent(self, ev):
        p = QPainter(self)
        p.setRenderHint(QPainter.RenderHint.Antialiasing, True)
        w, h = self.width(), self.height()
        cx, cy = w / 2.0, h / 2.0
        r = min(w, h) / 2.0
        grad = QLinearGradient(0, 0, w, h)
        grad.setColorAt(0.0, QColor(0x3B, 0x82, 0xF6))
        grad.setColorAt(1.0, QColor(0x22, 0xB8, 0xE6))
        p.setPen(Qt.PenStyle.NoPen)
        p.setBrush(QBrush(grad))
        p.drawEllipse(QPointF(cx, cy), r * 0.92, r * 0.92)
        ring = QPen(QColor(255, 255, 255, 70))
        ring.setWidthF(max(1.0, r * 0.05))
        p.setPen(ring)
        p.setBrush(Qt.BrushStyle.NoBrush)
        p.drawEllipse(QPointF(cx, cy), r * 0.88, r * 0.88)

        s = r * 0.44
        pen = QPen(QColor(255, 255, 255), max(2.0, r * 0.10))
        pen.setCapStyle(Qt.PenCapStyle.RoundCap)
        pen.setJoinStyle(Qt.PenJoinStyle.RoundJoin)
        p.setPen(pen)
        t = self.typ
        if t == "phone":
            p.drawRoundedRect(QRectF(cx - s * 0.56, cy - s * 1.02, s * 1.12, s * 2.04), s * 0.30, s * 0.30)
            p.drawLine(QPointF(cx - s * 0.16, cy + s * 0.72), QPointF(cx + s * 0.16, cy + s * 0.72))
        elif t == "tablet":
            p.drawRoundedRect(QRectF(cx - s * 0.82, cy - s * 0.98, s * 1.64, s * 1.96), s * 0.24, s * 0.24)
            p.drawLine(QPointF(cx - s * 0.12, cy + s * 0.72), QPointF(cx + s * 0.12, cy + s * 0.72))
        elif t == "desktop":
            p.drawRoundedRect(QRectF(cx - s * 1.05, cy - s * 1.00, s * 2.10, s * 1.38), s * 0.20, s * 0.20)
            p.drawLine(QPointF(cx, cy + s * 0.38), QPointF(cx, cy + s * 0.86))
            p.drawLine(QPointF(cx - s * 0.52, cy + s * 0.88), QPointF(cx + s * 0.52, cy + s * 0.88))
        elif t == "tv":
            p.drawRoundedRect(QRectF(cx - s * 1.10, cy - s * 0.86, s * 2.20, s * 1.28), s * 0.20, s * 0.20)
            p.drawLine(QPointF(cx, cy + s * 0.42), QPointF(cx, cy + s * 0.88))
            p.drawLine(QPointF(cx - s * 0.48, cy + s * 0.90), QPointF(cx + s * 0.48, cy + s * 0.90))
        else:
            # Generic LeanMirror screen with a cast wave.
            p.drawRoundedRect(QRectF(cx - s * 1.02, cy - s * 0.82, s * 1.44, s * 0.98), s * 0.18, s * 0.18)
            p.drawLine(QPointF(cx - s * 0.30, cy + s * 0.64), QPointF(cx + s * 0.72, cy + s * 0.64))
            p.drawLine(QPointF(cx + s * 0.22, cy + s * 0.40), QPointF(cx + s * 0.22, cy + s * 0.64))
            p.drawLine(QPointF(cx + s * 0.50, cy + s * 0.40), QPointF(cx + s * 0.50, cy + s * 0.64))
        p.end()


class IconButton(QPushButton):
    """Square icon button with a custom-painted glyph and identical box size for gear/refresh."""

    def __init__(self, kind, tooltip="", parent=None):
        super().__init__(parent)
        self.kind = kind
        self._hover = False
        self._down = False
        self.setFixedSize(38, 38)
        self.setCursor(Qt.CursorShape.PointingHandCursor)
        self.setToolTip(tooltip)
        self.setFocusPolicy(Qt.FocusPolicy.StrongFocus)
        self.setStyleSheet("background:transparent;border:none;")

    def enterEvent(self, ev):
        self._hover = True
        self.update()

    def leaveEvent(self, ev):
        self._hover = False
        self.update()

    def mousePressEvent(self, ev):
        self._down = True
        self.update()
        super().mousePressEvent(ev)

    def mouseReleaseEvent(self, ev):
        self._down = False
        self.update()
        super().mouseReleaseEvent(ev)

    def paintEvent(self, ev):
        p = QPainter(self)
        p.setRenderHint(QPainter.RenderHint.Antialiasing, True)
        r = QRectF(self.rect()).adjusted(0.75, 0.75, -0.75, -0.75)
        if self._down:
            bg, border = QColor("#1B3A66"), QColor("#60A5FA")
        elif self._hover:
            bg, border = QColor("#1A3052"), QColor("#3B82F6")
        else:
            bg, border = QColor("#13233D"), QColor("#2A4066")
        if self.hasFocus():
            border = QColor("#6FA8FF")
        p.setPen(QPen(border, 1.3))
        p.setBrush(bg)
        p.drawRoundedRect(r, 9, 9)

        ink = QColor("#F3F7FD")
        cx, cy = self.width() / 2.0, self.height() / 2.0
        if self.kind == "gear":
            pen = QPen(ink, 2.1)
            pen.setCapStyle(Qt.PenCapStyle.RoundCap)
            p.setPen(pen)
            p.setBrush(Qt.BrushStyle.NoBrush)
            for i in range(8):
                a = math.radians(i * 45.0 + 22.5)
                p.drawLine(QPointF(cx + math.cos(a) * 6.4, cy + math.sin(a) * 6.4),
                           QPointF(cx + math.cos(a) * 8.6, cy + math.sin(a) * 8.6))
            pen = QPen(ink, 2.0)
            p.setPen(pen)
            p.drawEllipse(QPointF(cx, cy), 5.3, 5.3)
            p.drawEllipse(QPointF(cx, cy), 1.6, 1.6)
        else:
            pen = QPen(ink, 2.1)
            pen.setCapStyle(Qt.PenCapStyle.RoundCap)
            pen.setJoinStyle(Qt.PenJoinStyle.RoundJoin)
            p.setPen(pen)
            p.setBrush(Qt.BrushStyle.NoBrush)
            rad = 6.4
            p.drawArc(QRectF(cx - rad, cy - rad, rad * 2, rad * 2), 70 * 16, 275 * 16)
            # Arrowhead at the arc end (35 deg), pointing clockwise along the circle.
            th = math.radians(35.0)
            ex, ey = cx + rad * math.cos(th), cy - rad * math.sin(th)
            tx, ty = math.sin(th), math.cos(th)          # clockwise tangent (screen coords)
            nx, ny = -ty, tx                              # normal
            wing1 = QPointF(ex - tx * 4.4 + nx * 2.6, ey - ty * 4.4 + ny * 2.6)
            wing2 = QPointF(ex - tx * 4.4 - nx * 2.6, ey - ty * 4.4 - ny * 2.6)
            p.setBrush(ink)
            p.setPen(Qt.PenStyle.NoPen)
            path = QPainterPath()
            path.moveTo(ex + tx * 0.8, ey + ty * 0.8)
            path.lineTo(wing1)
            path.lineTo(wing2)
            path.closeSubpath()
            p.drawPath(path)
        p.end()


class StatusDot(QWidget):
    """Small painted status dot (no font-glyph baseline issues)."""

    def __init__(self, color="#5B82F6", parent=None):
        super().__init__(parent)
        self.color = QColor(color)
        self.setFixedSize(14, 14)
        self.setAttribute(Qt.WidgetAttribute.WA_TransparentForMouseEvents, True)

    def set_color(self, color):
        self.color = QColor(color)
        self.update()

    def paintEvent(self, ev):
        p = QPainter(self)
        p.setRenderHint(QPainter.RenderHint.Antialiasing, True)
        p.setPen(Qt.PenStyle.NoPen)
        p.setBrush(self.color)
        p.drawEllipse(QPointF(self.width() / 2.0, self.height() / 2.0), 5.0, 5.0)
        p.end()


class DeviceCard(QFrame):
    clicked = Signal(str, str)
    dropped = Signal(object, object)

    def __init__(self, dev):
        super().__init__()
        self.dev = dev
        self.setObjectName("card")
        self.setFixedSize(190, 180)
        self.setCursor(Qt.CursorShape.PointingHandCursor)
        self.setAcceptDrops(False)
        self._press_pos = None
        self._dragging = False
        self._ghost = None
        self._target = None
        lay = QVBoxLayout(self)
        lay.setContentsMargins(12, 16, 12, 12)
        lay.setSpacing(3)
        lay.setAlignment(Qt.AlignmentFlag.AlignHCenter | Qt.AlignmentFlag.AlignTop)
        typ = (dev.get("type") or "device").lower()
        badge = GlyphBadge(typ, 64)
        lay.addWidget(badge, alignment=Qt.AlignmentFlag.AlignHCenter)
        lay.addSpacing(6)
        full_name = dev.get("name") or dev.get("ip") or ""
        n = QLabel()
        n.setAlignment(Qt.AlignmentFlag.AlignCenter)
        n.setStyleSheet("font-weight:700;font-size:14px;color:#F5F9FF;")
        fm = QFontMetrics(QFont("Segoe UI", 10, QFont.Weight.Bold))
        if fm.horizontalAdvance(full_name) > 166:
            n.setText(fm.elidedText(full_name, Qt.TextElideMode.ElideRight, 166))
            n.setToolTip(full_name)
        else:
            n.setText(full_name)
        lay.addWidget(n)
        ip = QLabel(dev.get("ip", ""))
        ip.setAlignment(Qt.AlignmentFlag.AlignCenter)
        ip.setStyleSheet("color:#B9CDE6;font-size:12px;")
        lay.addWidget(ip)
        mtext = dev.get("model") or dev.get("type") or ""
        if dev.get("local"):
            mtext = (mtext + " \u2022 este PC") if mtext else "este PC"
        m = QLabel(mtext)
        m.setAlignment(Qt.AlignmentFlag.AlignCenter)
        m.setStyleSheet("color:#A3B8D2;font-size:11px;")
        lay.addWidget(m)
        for w in (badge, n, ip, m):
            w.setAttribute(Qt.WidgetAttribute.WA_TransparentForMouseEvents, True)

    def paintEvent(self, ev):
        super().paintEvent(ev)
        if self.dev.get("local"):
            # Small green dot in the corner of this PC's own card.
            p = QPainter(self)
            p.setRenderHint(QPainter.RenderHint.Antialiasing, True)
            cx, cy = self.width() - 15.0, 15.0
            p.setPen(QPen(QColor("#0D1B2E"), 2.4))
            p.setBrush(QColor("#22C55E"))
            p.drawEllipse(QPointF(cx, cy), 5.2, 5.2)
            p.end()

    # ---- click + drag-and-drop ----
    def _highlight(self, on):
        self.setProperty("dropTarget", bool(on))
        self.style().unpolish(self)
        self.style().polish(self)
        self.update()

    def _start_drag(self, gp):
        self._dragging = True
        ghost = QLabel(None, Qt.WindowType.ToolTip | Qt.WindowType.FramelessWindowHint)
        ghost.setAttribute(Qt.WidgetAttribute.WA_TransparentForMouseEvents, True)
        ghost.setText("  " + (self.dev.get("name") or self.dev.get("ip")) + "  ")
        ghost.setStyleSheet("background:#12294A;color:#FFFFFF;border:2px solid #60A5FA;"
                            "border-radius:9px;padding:8px 12px;font-weight:700;font-size:13px;")
        ghost.adjustSize()
        ghost.move(gp - QPoint(40, 22))
        ghost.show()
        self._ghost = ghost
        self._highlight(True)

    def _update_target(self, gp):
        w = QApplication.widgetAt(gp)
        target = None
        while w is not None:
            if isinstance(w, DeviceCard):
                if w is not self:
                    target = w
                break
            w = w.parentWidget()
        if target is not self._target:
            if self._target is not None:
                self._target._highlight(False)
            self._target = target
            if target is not None:
                target._highlight(True)

    def _end_drag(self):
        if self._target is not None:
            self._target._highlight(False)
        self._target = None
        self._highlight(False)
        if self._ghost is not None:
            self._ghost.close()
            self._ghost.deleteLater()
            self._ghost = None
        self._dragging = False
        try:
            self.releaseMouse()
        except Exception:
            pass

    def mousePressEvent(self, ev):
        if ev.button() == Qt.MouseButton.LeftButton:
            self._press_pos = ev.globalPosition().toPoint()
            self._dragging = False
            self.grabMouse()
            ev.accept()
            return
        super().mousePressEvent(ev)

    def mouseMoveEvent(self, ev):
        if self._press_pos is None:
            return
        gp = ev.globalPosition().toPoint()
        if not self._dragging and (gp - self._press_pos).manhattanLength() >= 10:
            self._start_drag(gp)
        if self._dragging:
            if self._ghost is not None:
                self._ghost.move(gp - QPoint(40, 22))
            self._update_target(gp)
        ev.accept()

    def mouseReleaseEvent(self, ev):
        if ev.button() != Qt.MouseButton.LeftButton:
            return
        gp = ev.globalPosition().toPoint()
        if self._dragging:
            target = self._target
            self._end_drag()
            self._press_pos = None
            if target is not None and target is not self:
                self.dropped.emit(self.dev, target.dev)
            ev.accept()
            return
        was_click = self._press_pos is not None and self.rect().contains(ev.position().toPoint())
        self._press_pos = None
        try:
            self.releaseMouse()
        except Exception:
            pass
        if was_click:
            self.clicked.emit(self.dev.get("ip", ""), self.dev.get("name", self.dev.get("ip", "")))
        ev.accept()


# =============================================================================================
# HTTP control endpoint (port 8080): remote orchestration (/cast?host=<ip>)
# =============================================================================================
class CastHttpServer:
    def __init__(self, on_cast):
        self.on_cast = on_cast
        self.httpd = None
        self.thread = None

    def start(self):
        outer = self

        class Handler(BaseHTTPRequestHandler):
            def log_message(self, *a):
                pass

            def do_GET(self):
                parsed = urllib.parse.urlparse(self.path)
                qs = urllib.parse.parse_qs(parsed.query)
                if parsed.path == "/cast":
                    host = (qs.get("host") or [""])[0].strip()
                    if host and len(host) <= 64 and re.match(r"^[A-Za-z0-9.\-:]+$", host):
                        try:
                            outer.on_cast(host)
                        except Exception:
                            pass
                        code, body = 200, b"OK"
                    else:
                        code, body = 400, b"bad host"
                elif parsed.path in ("/", "/index.html"):
                    code, body = 200, b"LeanMirror Windows"
                else:
                    code, body = 404, b"not found"
                self.send_response(code)
                self.send_header("Content-Type", "text/plain")
                self.send_header("Content-Length", str(len(body)))
                self.end_headers()
                self.wfile.write(body)

        try:
            self.httpd = ThreadingHTTPServer(("0.0.0.0", P.HTTP_PORT), Handler)
            self.thread = threading.Thread(target=self.httpd.serve_forever, name="LMCastHttp", daemon=True)
            self.thread.start()
            return True
        except Exception:
            self.httpd = None
            return False

    def stop(self):
        h = self.httpd
        self.httpd = None
        if h is not None:
            try:
                h.shutdown()
            except Exception:
                pass
            try:
                h.server_close()
            except Exception:
                pass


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
        self.bridge.status.connect(self._on_status_msg)
        self.bridge.remoteCast.connect(self._on_remote_cast_request)

        self.settings = self._load_settings()
        self.ip = local_ip()
        self.cast_target = None
        self.cast_name = ""
        self.video_sender = None
        self.audio_sender = None
        self.receiver = None
        self.cast_http = None
        self.receiving_ip = ""
        self.discovery = None
        self.devices = []
        self.device_cards = []
        self._build_ui()
        self._apply_styles()
        self._start_services()
        self._refresh_header()
        self._update_cast_ui()

    # ---- settings ----
    def _load_settings(self):
        d = {"name": DEFAULT_NAME, "game_mode": False, "bitrate": P.MOVIE_BITRATE_MBPS,
             "scale_mode": 1, "receive_scale": 1, "audio_output": "", "audio_loopback": ""}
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
        self.gear_btn = IconButton("gear", "Configura\u00e7\u00f5es")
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
        self.status_dot = StatusDot("#5B82F6")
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
        self.refresh_btn = IconButton("refresh", "Atualizar dispositivos")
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
        self.empty_lbl.setStyleSheet("color:#A3B8D2;font-size:13px;")
        v.addWidget(self.empty_lbl)
        return page

    def _build_settings_page(self):
        page = QWidget()
        outer = QVBoxLayout(page)
        outer.setContentsMargins(0, 0, 0, 0)
        outer.setSpacing(0)
        scroll = QScrollArea()
        scroll.setWidgetResizable(True)
        scroll.setFrameShape(QFrame.Shape.NoFrame)
        host = QWidget()
        v = QVBoxLayout(host)
        v.setContentsMargins(22, 12, 22, 18)
        v.setSpacing(14)
        scroll.setWidget(host)
        outer.addWidget(scroll)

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
        info.setStyleSheet("color:#A9BDD6;font-size:12px;")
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

        # Audio devices (playback on receive + system capture on send)
        c_audio = QFrame()
        c_audio.setObjectName("card")
        la = QVBoxLayout(c_audio)
        la.setContentsMargins(16, 12, 16, 14)
        la.setSpacing(8)
        ha = QLabel("\u00c1udio")
        ha.setObjectName("cardTitle")
        la.addWidget(ha)
        row_out = QHBoxLayout()
        lbl_out = QLabel("Sa\u00edda de \u00e1udio (recep\u00e7\u00e3o)")
        lbl_out.setMinimumWidth(230)
        row_out.addWidget(lbl_out)
        self.audio_out_combo = QComboBox()
        self.audio_out_combo.setSizePolicy(QSizePolicy.Policy.Expanding, QSizePolicy.Policy.Fixed)
        self.audio_out_combo.currentIndexChanged.connect(self._on_audio_output_changed)
        row_out.addWidget(self.audio_out_combo, 1)
        la.addLayout(row_out)
        row_loop = QHBoxLayout()
        lbl_loop = QLabel("Captura do sistema (transmiss\u00e3o)")
        lbl_loop.setMinimumWidth(230)
        row_loop.addWidget(lbl_loop)
        self.audio_loop_combo = QComboBox()
        self.audio_loop_combo.setSizePolicy(QSizePolicy.Policy.Expanding, QSizePolicy.Policy.Fixed)
        self.audio_loop_combo.currentIndexChanged.connect(self._on_audio_loopback_changed)
        row_loop.addWidget(self.audio_loop_combo, 1)
        la.addLayout(row_loop)
        adesc = QLabel("A recep\u00e7\u00e3o toca no dispositivo de sa\u00edda escolhido. A transmiss\u00e3o captura o "
                      "\u00e1udio do sistema (WASAPI loopback) do dispositivo escolhido. As mudan\u00e7as valem "
                      "para a pr\u00f3xima transmiss\u00e3o/recep\u00e7\u00e3o.")
        adesc.setWordWrap(True)
        adesc.setStyleSheet("color:#A9BDD6;font-size:12px;")
        la.addWidget(adesc)
        v.addWidget(c_audio)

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
        desc.setStyleSheet("color:#A9BDD6;font-size:12px;")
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
        self._reload_audio_devices()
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
        self.recv_lbl.setStyleSheet("color:#F3F7FD;font-weight:600;")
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
            #title { font-size:22px; font-weight:800; color:#F5F9FF; }
            #subtitle { color:#A9BDD6; font-size:12px; }
            QLabel, QRadioButton, QCheckBox { background:transparent; }
            #statusCard { background:#101F37; border:1px solid #24395A; border-radius:9px; }
            #statusText { font-size:13px; color:#F3F7FD; }
            #sectionTitle { font-size:16px; font-weight:700; color:#F5F9FF; }
            #countBadge { background:#13233D; border:1px solid #2A4066; border-radius:9px; color:#B9CDE6; font-weight:700; }
            #card { background:#101F37; border:1px solid #24395A; border-radius:9px; }
            #card:hover { border:1px solid #3B82F6; background:#12243F; }
            #card[dropTarget="true"] { border:2px solid #60A5FA; background:#17335A; }
            #cardTitle { font-weight:700; font-size:14px; color:#F5F9FF; }
            QLineEdit, QSpinBox, QComboBox { background:#0C1930; border:1px solid #2A4066; border-radius:9px; padding:7px 9px; color:#F3F7FD; font-size:13px; selection-background-color:#2563EB; }
            QLineEdit:focus, QSpinBox:focus, QComboBox:focus { border:1px solid #60A5FA; }
            QComboBox QAbstractItemView { background:#0F1E36; color:#F3F7FD; border:1px solid #2A4066; selection-background-color:#1E3A63; outline:0; }
            QSpinBox { padding-right: 22px; }
            QRadioButton { font-size:13px; padding:4px 0; color:#E6EEF9; spacing:8px; }
            #primaryBtn { background:#2563EB; color:white; border:none; border-radius:9px; padding:9px 14px; font-weight:700; }
            #primaryBtn:hover { background:#3B82F6; }
            #secondaryBtn { background:#13233D; color:#F3F7FD; border:1px solid #2A4066; border-radius:9px; padding:8px 14px; font-weight:600; }
            #secondaryBtn:hover { background:#1A3052; }
            #dangerBtn { background:#2A1B2B; color:#FECACA; border:1px solid #7A3340; border-radius:9px; padding:7px 12px; font-weight:700; }
            #dangerBtn:hover { background:#3A1E2A; }
            #recvBar { background:#0B1526; border-bottom:1px solid #1B2B45; }
            QScrollArea { background:transparent; border:none; }
            QScrollBar:vertical { background:#0B1526; width:10px; border-radius:5px; }
            QScrollBar::handle:vertical { background:#2A4066; border-radius:5px; min-height:24px; }
            QScrollBar::add-line:vertical, QScrollBar::sub-line:vertical { height:0; }
        """)

    # ---- services ----
    def _start_services(self):
        self.discovery = Discovery(self._device_name, self._devices_from_thread)
        self.discovery.start()
        self.cast_http = CastHttpServer(lambda host: self.bridge.remoteCast.emit(host))
        self.cast_http.start()
        self.receiver = engine.ReceiverServer(
            on_video_frame=lambda rgb, w, h: self.bridge.videoFrame.emit(rgb, w, h),
            on_video_started=lambda ip: self.bridge.videoStarted.emit(ip),
            on_video_closed=lambda: self.bridge.videoClosed.emit(),
            on_audio_started=lambda ip: self.bridge.audioStarted.emit(ip),
            on_audio_closed=lambda: None,
            on_error=lambda msg: self.bridge.sendError.emit(msg),
            get_output_device=lambda: self.settings.get("audio_output") or None,
        )
        ok = self.receiver.start()
        if not ok:
            self.status_lbl.setText("Receptor n\u00e3o iniciou (portas em uso?)")

    def _refresh_header(self):
        self.sub_lbl.setText("%s  \u2022  %s" % (self._device_name(), self.ip))

    def _refresh_devices_now(self):
        if self.discovery is not None:
            try:
                self.discovery.trigger()
            except Exception:
                pass

    def _local_device(self):
        return {"ip": self.ip, "name": self._device_name(), "model": "Windows", "type": "desktop",
                "local": True}

    def _devices_from_thread(self, devs):
        self.bridge.devices.emit(devs)

    def _on_devices(self, devs):
        merged = {}
        for d in devs:
            if d.get("ip") == self.ip:
                continue
            merged[d.get("ip")] = d
        merged[self.ip] = self._local_device()
        devs = sorted(merged.values(),
                      key=lambda d: (not d.get("local", False), (d.get("name") or "").lower(), d.get("ip", "")))
        self.devices = devs
        self.count_lbl.setText(str(len(devs)))
        self.device_cards = []
        while self.grid.count():
            item = self.grid.takeAt(0)
            w = item.widget()
            if w is not None:
                w.deleteLater()
        cols = max(1, (self.scroll.viewport().width() - 10) // 202)
        for idx, dev in enumerate(devs):
            card = DeviceCard(dev)
            card.clicked.connect(self._on_card_clicked)
            card.dropped.connect(self._on_card_dropped)
            self.device_cards.append(card)
            self.grid.addWidget(card, idx // cols, idx % cols)
        self.empty_lbl.setVisible(len(devs) == 0)

    def _on_card_clicked(self, ip, name):
        if ip == self.ip:
            return
        self.start_cast(ip, name)

    def _on_card_dropped(self, source_dev, target_dev):
        if not isinstance(source_dev, dict) or not isinstance(target_dev, dict):
            return
        sip, tip = source_dev.get("ip", ""), target_dev.get("ip", "")
        sname = source_dev.get("name", sip)
        tname = target_dev.get("name", tip)
        if not sip or not tip or sip == tip:
            self._on_status_msg("Escolha outro aparelho")
            return
        if source_dev.get("local") or sip == self.ip:
            # This PC is the dragged source: cast directly to the target device.
            self.start_cast(tip, tname)
            return
        self._on_status_msg("Pedido enviado: %s \u2192 %s" % (sname, tname))
        threading.Thread(target=self._send_cast_request, args=(sip, tip, sname), daemon=True).start()

    def _send_cast_request(self, source_ip, target_ip, source_name):
        url = "http://%s:%d/cast?host=%s" % (source_ip, P.HTTP_PORT, urllib.parse.quote(target_ip))
        ok = False
        try:
            with urllib.request.urlopen(url, timeout=3.5) as r:
                ok = 200 <= r.status < 300
        except Exception:
            ok = False
        if not ok:
            self.bridge.status.emit("N\u00e3o foi poss\u00edvel falar com %s" % source_name)

    def _on_status_msg(self, text):
        self.status_lbl.setText(text)
        self.status_dot.set_color("#FBBF24")
        QTimer.singleShot(4500, self._restore_status_if_idle)

    def _restore_status_if_idle(self):
        if self.pages.currentWidget() is self.receive_page:
            return
        self._update_cast_ui()

    def _on_remote_cast_request(self, host):
        host = (host or "").strip()
        if not host:
            return
        if host == self.ip:
            return
        if self.cast_target is not None:
            self.stop_cast(silent=True)
        self.start_cast(host, host)
        self._on_status_msg("Transmitindo para %s" % host)

    # ---- settings actions ----
    def _toggle_settings(self):
        if self.pages.currentWidget() is self.receive_page:
            return
        if self.pages.currentWidget() is self.settings_page:
            self.pages.setCurrentWidget(self.home_page)
        else:
            self._reload_audio_devices()
            self.pages.setCurrentWidget(self.settings_page)

    def _on_name_changed(self):
        n = self.name_edit.text().strip() or DEFAULT_NAME
        self.settings["name"] = n
        self._save_settings()
        self._refresh_header()
        self._on_devices(self.devices)
        self._refresh_devices_now()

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

    # ---- audio devices ----
    def _reload_audio_devices(self):
        cur_out = self.settings.get("audio_output", "") or ""
        cur_loop = self.settings.get("audio_loopback", "") or ""
        try:
            outs = engine.list_output_devices()
        except Exception:
            outs = []
        try:
            loops = engine.list_loopback_devices()
        except Exception:
            loops = []
        for combo, cur, items, default_label in (
                (self.audio_out_combo, cur_out, outs, "Padr\u00e3o do sistema"),
                (self.audio_loop_combo, cur_loop, loops,
                 "Padr\u00e3o do sistema (loopback padr\u00e3o)")):
            combo.blockSignals(True)
            combo.clear()
            combo.addItem(default_label, "")
            for name, _idx in items:
                combo.addItem(name, name)
            idx = combo.findData(cur)
            if cur and idx < 0:
                # Saved device is not connected right now: keep it visible until changed.
                combo.addItem(cur + " (indispon\u00edvel)", cur)
                idx = combo.count() - 1
            combo.setCurrentIndex(idx if idx >= 0 else 0)
            combo.blockSignals(False)

    def _on_audio_output_changed(self, _idx):
        self.settings["audio_output"] = self.audio_out_combo.currentData() or ""
        self._save_settings()

    def _on_audio_loopback_changed(self, _idx):
        self.settings["audio_loopback"] = self.audio_loop_combo.currentData() or ""
        self._save_settings()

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
        self.audio_sender = engine.AudioSender(ip, game, on_error=err_cb,
                                               loopback_device=self.settings.get("audio_loopback") or None)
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
        self.status_dot.set_color("#F87171")
        self.stop_btn.setVisible(False)

    def _on_cast_stopped(self, msg):
        self._update_cast_ui()

    def _update_cast_ui(self):
        if self.cast_target:
            self.status_lbl.setText("Transmitindo para %s (%s)" % (self.cast_name, self.cast_target))
            self.status_dot.set_color("#4ADE80")
            self.stop_btn.setVisible(True)
        elif self.pages.currentWidget() is not self.receive_page:
            self.status_lbl.setText("N\u00e3o espelhando")
            self.status_dot.set_color("#5B82F6")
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
            if self.cast_http is not None:
                self.cast_http.stop()
        except Exception:
            pass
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

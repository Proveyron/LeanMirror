# -*- coding: utf-8 -*-
"""Windows LeanMirror engines: screen+audio sender and video+audio receiver (protocol v2)."""
import collections
import os
import queue
import random
import shutil
import socket
import struct
import subprocess
import threading
import time

import av
import numpy as np

try:
    import sounddevice as sd
except Exception:
    sd = None

import protocol as P

CREATE_NO_WINDOW = 0x08000000 if os.name == "nt" else 0


def _log(*a):
    pass


# =============================================================================================
# Audio device discovery / selection (Windows WASAPI)
# =============================================================================================
def list_output_devices():
    """Playback devices usable for received audio: [(name, index)] (WASAPI preferred)."""
    if sd is None:
        return []
    try:
        devs = sd.query_devices()
        apis = sd.query_hostapis()
        wasapi = None
        for i, a in enumerate(apis):
            if "wasapi" in (a.get("name") or "").lower():
                wasapi = i
                break
        out = []
        for i, d in enumerate(devs):
            if d.get("max_output_channels", 0) <= 0:
                continue
            if wasapi is not None and d.get("hostapi") != wasapi:
                continue
            out.append((d.get("name") or ("Dispositivo %d" % i), i))
        if not out and wasapi is not None:
            for i, d in enumerate(devs):
                if d.get("max_output_channels", 0) > 0:
                    out.append((d.get("name") or ("Dispositivo %d" % i), i))
        return out
    except Exception:
        return []


def resolve_output_device(name):
    """Index of the output device whose name matches, else None (system default)."""
    if not name or sd is None:
        return None
    try:
        devs = list_output_devices()
        for dname, idx in devs:
            if dname == name:
                return idx
        low = name.lower()
        for dname, idx in devs:
            if low in dname.lower() or dname.lower() in low:
                return idx
    except Exception:
        pass
    return None


def list_loopback_devices():
    """WASAPI loopback capture devices for system audio: [(name, index)]."""
    try:
        import pyaudiowpatch as pyaudio
        pa = pyaudio.PyAudio()
        try:
            out = []
            for d in pa.get_loopback_device_info_generator():
                out.append((d.get("name") or ("Loopback %d" % d.get("index", 0)),
                            int(d.get("index", 0))))
            return out
        finally:
            try:
                pa.terminate()
            except Exception:
                pass
    except Exception:
        return []


# =============================================================================================
# SENDER: audio (WASAPI loopback -> Opus 192 kbps -> UDP/FEC, TCP fallback)
# =============================================================================================
class AudioSender:
    def __init__(self, host, low_latency, on_error=None, on_status=None, loopback_device=None):
        self.host = host
        self.low_latency = low_latency
        self.on_error = on_error
        self.on_status = on_status
        self.loopback_device = loopback_device  # loopback device name; None = system default
        self.running = False
        self.thread = None
        self.ack_thread = None
        self.tcp = None
        self.udp = None
        self.stream = None
        self.pa = None
        self.encoder = None
        self.session = 0
        self.seq = 0
        self.udp_acked = False
        self.use_tcp = False
        self.first_udp_ns = 0
        self.block = []  # list of (seq, pts, payload, samples)
        self.send_lock = threading.Lock()
        self.pa_queue = collections.deque(maxlen=25)
        self.pa_rate = 48000
        self.pa_ch = 2

    def start(self):
        self.running = True
        self.thread = threading.Thread(target=self._run, name="LMAudioSend", daemon=True)
        self.thread.start()

    def stop(self):
        self.running = False
        try:
            if self.stream is not None:
                self.stream.stop_stream()
                self.stream.close()
        except Exception:
            pass
        self.stream = None
        try:
            if self.pa is not None:
                self.pa.terminate()
        except Exception:
            pass
        self.pa = None
        try:
            if self.udp is not None:
                self.udp.close()
        except Exception:
            pass
        self.udp = None
        try:
            if self.tcp is not None:
                self.tcp.close()
        except Exception:
            pass
        self.tcp = None
        if self.thread is not None and self.thread is not threading.current_thread():
            self.thread.join(timeout=1.0)
        self.thread = None
        if self.ack_thread is not None and self.ack_thread is not threading.current_thread():
            self.ack_thread.join(timeout=0.5)
        self.ack_thread = None
        if self.encoder is not None:
            self.encoder.close()
            self.encoder = None

    def _err(self, msg):
        if self.on_error and self.running:
            try:
                self.on_error(msg)
            except Exception:
                pass

    def _run(self):
        try:
            self.session = random.randint(1, 0x7FFFFFFF)
            self.tcp = socket.create_connection((self.host, P.AUDIO_PORT), timeout=5)
            self.tcp.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
            self.tcp.sendall(P.build_audio_handshake(self.session, self.low_latency))
            self.tcp.settimeout(4.0)
            ack = self.tcp.recv(1)
            self.tcp.settimeout(None)
            if ack != b"K":
                raise RuntimeError("audio handshake rejected")
            self.udp = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
            self.udp.bind(("", 0))
            self.udp.setblocking(False)
            self.udp.connect((self.host, P.AUDIO_UDP_PORT))
            self.ack_thread = threading.Thread(target=self._ack_loop, name="LMAudioAck", daemon=True)
            self.ack_thread.start()
            self.encoder = P.OpusEncoder()
            self._capture_loop()
        except Exception as e:
            self._err("audio: %s" % e)

    def _ack_loop(self):
        while self.running and not self.use_tcp:
            u = self.udp
            if u is None:
                break
            try:
                data = u.recv(64)
                if len(data) >= 8 and data[:4] == P.AUDIO_ACK_MAGIC and \
                        struct.unpack(">I", data[4:8])[0] == self.session:
                    self.udp_acked = True
            except BlockingIOError:
                time.sleep(0.02)
            except Exception:
                break

    def _send_udp(self, payload, pts, seq, samples, flags):
        if self.use_tcp or self.udp is None:
            return False
        pkt = P.build_audio_packet(self.session, seq, pts, samples, flags, payload)
        try:
            if self.first_udp_ns == 0:
                self.first_udp_ns = time.perf_counter_ns()
            self.udp.send(pkt)
            return True
        except Exception:
            self.use_tcp = True
            if not (flags & P.AUDIO_PACKET_FLAG_FEC):
                self._send_tcp(payload, pts, seq, samples, flags)
            return False

    def _send_tcp(self, payload, pts, seq, samples, flags):
        t = self.tcp
        if t is None:
            return
        pkt = P.build_audio_packet(self.session, seq, pts, samples, flags, payload)
        try:
            with self.send_lock:
                t.sendall(struct.pack(">H", len(payload)) + pkt)
        except Exception:
            self.running = False

    def _send_frame(self, pts_us, payload, samples):
        seq = self.seq
        self.seq += 1
        if self.use_tcp:
            self._send_tcp(payload, pts_us, seq, samples, 0)
            self.block = []
            return
        ok = self._send_udp(payload, pts_us, seq, samples, 0)
        if not ok:
            self.block = []
            return
        self.block.append((seq, pts_us, payload, samples))
        if len(self.block) == P.FEC_DATA:
            lengths = [len(x[2]) for x in self.block]
            ptss = [x[1] for x in self.block]
            p0, p1 = P.fec_encode([x[2] for x in self.block], lengths)
            base = self.block[0][0]
            for parity, par in enumerate((p0, p1)):
                if self.use_tcp:
                    break
                fp = P.build_fec_payload(lengths, ptss, par)
                flags = P.AUDIO_PACKET_FLAG_FEC | (parity << 1)
                self._send_udp(fp, 0, base, 0, flags)
            self.block = []
        if not self.udp_acked and self.first_udp_ns and \
                time.perf_counter_ns() - self.first_udp_ns > 700_000_000:
            self.use_tcp = True
            try:
                if self.udp is not None:
                    self.udp.close()
            except Exception:
                pass
            self.udp = None

    def _pa_cb(self, in_data, frame_count, time_info, status):
        try:
            raw = in_data
            ch = self.pa_ch
            rate = self.pa_rate
            arr = np.frombuffer(raw, dtype="<i2")
            if ch == 1:
                arr = np.repeat(arr, 2)
            arr = arr.reshape(-1, 2).astype(np.float32)
            if rate != P.SAMPLE_RATE or len(arr) != P.PACKET_FRAMES:
                n = len(arr)
                if n > 1:
                    x_old = np.arange(n, dtype=np.float64)
                    x_new = np.linspace(0, n - 1, P.PACKET_FRAMES)
                    out = np.empty((P.PACKET_FRAMES, 2), dtype=np.float32)
                    out[:, 0] = np.interp(x_new, x_old, arr[:, 0])
                    out[:, 1] = np.interp(x_new, x_old, arr[:, 1])
                    arr = out
            pcm = np.clip(np.round(arr), -32768, 32767).astype("<i2").reshape(-1)
            self.pa_queue.append(pcm)
        except Exception:
            pass
        return (None, __import__("pyaudiowpatch").paContinue)

    def _open_loopback(self):
        import pyaudiowpatch as pyaudio
        pa = pyaudio.PyAudio()
        dev = None
        want = self.loopback_device
        if want:
            try:
                for d in pa.get_loopback_device_info_generator():
                    name = d.get("name") or ""
                    if name == want or want.lower() in name.lower():
                        dev = d
                        break
            except Exception:
                dev = None
        if dev is None:
            try:
                dev = pa.get_default_wasapi_loopback()
            except Exception:
                dev = None
        if dev is None:
            for d in pa.get_loopback_device_info_generator():
                dev = d
                break
        if dev is None:
            pa.terminate()
            return None
        rate = int(round(dev.get("defaultSampleRate", 48000)))
        ch = min(2, int(dev.get("maxInputChannels", 2))) or 2
        native_frames = int(round(P.PACKET_FRAMES * rate / 48000.0))
        self.pa_rate = rate
        self.pa_ch = ch
        stream = pa.open(format=pyaudio.paInt16, channels=ch, rate=rate, input=True,
                         input_device_index=dev["index"], frames_per_buffer=native_frames,
                         stream_callback=self._pa_cb)
        stream.start_stream()
        return pa, stream, rate, ch, native_frames

    def _capture_loop(self):
        opened = None
        try:
            opened = self._open_loopback()
        except Exception:
            opened = None
        if opened is not None:
            self.pa, self.stream, rate, ch, native_frames = opened
        silence = np.zeros(P.PACKET_FRAMES * 2, dtype="<i2")
        last_pts = 0
        next_t = time.perf_counter()
        while self.running:
            pcm = None
            if self.stream is not None:
                try:
                    if self.pa_queue:
                        pcm = self.pa_queue.popleft()
                except Exception:
                    pcm = None
            if pcm is None:
                pcm = silence
            pts = time.time_ns() // 1000
            if pts <= last_pts:
                pts = last_pts + 1000
            last_pts = pts
            try:
                for payload in self.encoder.encode(pcm):
                    self._send_frame(pts, payload, P.PACKET_FRAMES)
            except Exception as e:
                self._err("audio encode: %s" % e)
                break
            next_t += 0.02
            dt = next_t - time.perf_counter()
            if dt > 0:
                time.sleep(dt)
            else:
                next_t = time.perf_counter()


# =============================================================================================
# SENDER: video (ffmpeg gdigrab + libx264 -> Annex-B AUs -> LMV1 TCP)
# =============================================================================================
class VideoSender:
    WIDTH = 1920
    HEIGHT = 1080

    def __init__(self, host, low_latency, bitrate_mbps, on_error=None, on_status=None):
        self.host = host
        self.low_latency = low_latency
        self.bitrate = bitrate_mbps
        self.on_error = on_error
        self.on_status = on_status
        self.running = False
        self.thread = None
        self.proc = None
        self.sock = None
        self.q = queue.Queue(maxsize=240)
        self.ff_log = collections.deque(maxlen=40)
        self.config = b""

    def start(self):
        self.running = True
        self.thread = threading.Thread(target=self._run, name="LMVideoSend", daemon=True)
        self.thread.start()

    def stop(self):
        self.running = False
        try:
            if self.proc is not None:
                self.proc.terminate()
        except Exception:
            pass
        self.proc = None
        try:
            if self.sock is not None:
                self.sock.close()
        except Exception:
            pass
        self.sock = None
        if self.thread is not None and self.thread is not threading.current_thread():
            self.thread.join(timeout=1.5)
        self.thread = None

    def _err(self, msg):
        if self.on_error and self.running:
            try:
                self.on_error(msg)
            except Exception:
                pass

    def _candidates(self):
        ffmpeg = shutil.which("ffmpeg")
        if not ffmpeg:
            raise RuntimeError("FFmpeg nao encontrado no PATH")
        bitrate = max(1, int(self.bitrate))
        bufsize = max(1, bitrate // 2)
        vf_base = ("scale=%d:%d:force_original_aspect_ratio=decrease,"
                   "pad=%d:%d:(ow-iw)/2:(oh-ih)/2") % (
            self.WIDTH, self.HEIGHT, self.WIDTH, self.HEIGHT)
        common_tail = ["-g", "60", "-b:v", "%dM" % bitrate, "-maxrate", "%dM" % bitrate,
                       "-bufsize", "%dM" % bufsize]
        dd = "ddagrab=output_idx=0:framerate=60,hwdownload,format=bgra,%s" % vf_base
        return [
            # 1) Desktop Duplication (GPU) + Intel Quick Sync hardware H.264.
            ("ddagrab+qsv", [
                ffmpeg, "-hide_banner", "-loglevel", "error", "-init_hw_device", "d3d11va=dx",
                "-filter_complex", dd + ",format=nv12",
                "-c:v", "h264_qsv", "-preset", "veryfast", "-profile:v", "baseline",
                "-async_depth", "1"] + common_tail +
                ["-bsf:v", "h264_metadata=aud=insert", "-flush_packets", "1", "-f", "h264", "pipe:1"]),
            # 2) Desktop Duplication (GPU) + libx264 software encode.
            ("ddagrab+x264", [
                ffmpeg, "-hide_banner", "-loglevel", "error", "-init_hw_device", "d3d11va=dx",
                "-filter_complex", dd + ",format=yuv420p",
                "-c:v", "libx264", "-preset", "ultrafast", "-tune", "zerolatency",
                "-profile:v", "baseline", "-keyint_min", "60", "-sc_threshold", "0"] + common_tail +
                ["-x264-params", "nal-hrd=vbr:force-cfr=1:aud=1",
                 "-flush_packets", "1", "-f", "h264", "pipe:1"]),
            # 3) GDI capture fallback for systems without Desktop Duplication.
            ("gdigrab+x264", [
                ffmpeg, "-hide_banner", "-loglevel", "error",
                "-f", "gdigrab", "-framerate", "60", "-i", "desktop",
                "-vf", vf_base + ",format=yuv420p",
                "-c:v", "libx264", "-preset", "ultrafast", "-tune", "zerolatency",
                "-profile:v", "baseline", "-keyint_min", "60", "-sc_threshold", "0"] + common_tail +
                ["-x264-params", "nal-hrd=vbr:force-cfr=1:aud=1",
                 "-flush_packets", "1", "-f", "h264", "pipe:1"]),
        ]

    def _run(self):
        try:
            self.sock = socket.create_connection((self.host, P.VIDEO_PORT), timeout=5)
            self.sock.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
            self.sock.setsockopt(socket.SOL_SOCKET, socket.SO_SNDBUF, 256 * 1024)
            flags = P.VIDEO_FLAG_SET_SCALE | 0
            self.sock.sendall(P.VIDEO_MAGIC + bytes([1, 1]) +
                              struct.pack(">HII", flags, self.WIDTH, self.HEIGHT))
            last_err = None
            for name, cmd in self._candidates():
                if not self.running:
                    return
                q = queue.Queue(maxsize=240)
                self.q = q
                self.config = b""
                self.ff_log.clear()
                proc = subprocess.Popen(cmd, stdout=subprocess.PIPE, stderr=subprocess.PIPE,
                                        stdin=subprocess.DEVNULL, bufsize=0,
                                        creationflags=CREATE_NO_WINDOW)
                self.proc = proc
                threading.Thread(target=self._drain_stderr, args=(proc,), daemon=True).start()
                threading.Thread(target=self._read_ffmpeg, args=(proc, q), daemon=True).start()
                ran = self._send_loop(proc, q)
                if ran:
                    return
                try:
                    proc.terminate()
                except Exception:
                    pass
                last_err = "%s: %s" % (name, self.ff_log[-1] if self.ff_log else "sem video")
                self.proc = None
            raise RuntimeError(last_err or "captura de tela falhou")
        except Exception as e:
            self._err("video: %s" % e)

    def _drain_stderr(self, proc):
        if proc is None or proc.stderr is None:
            return
        try:
            for line in iter(proc.stderr.readline, b""):
                if not line:
                    break
                self.ff_log.append(line.decode("utf-8", "replace").strip())
        except Exception:
            pass

    def _read_ffmpeg(self, proc, q):
        parser = P.AuParser()
        if proc is None or proc.stdout is None:
            return
        try:
            while True:
                chunk = proc.stdout.read(64 * 1024)
                if not chunk:
                    break
                for au in parser.feed(chunk):
                    nals = P.split_nals(au)
                    if not nals:
                        continue
                    cfg = b"".join(nal for typ, nal in nals if typ in (7, 8))
                    if cfg:
                        self.config = cfg
                    payload = b"".join(nal for typ, nal in nals if typ not in (7, 8))
                    if not payload:
                        continue
                    key = any(typ == 5 for typ, _ in nals)
                    try:
                        q.put_nowait((payload, key, time.time_ns() // 1000))
                    except queue.Full:
                        try:
                            q.get_nowait()
                        except Exception:
                            pass
                        try:
                            q.put_nowait((payload, key, time.time_ns() // 1000))
                        except Exception:
                            pass
        except Exception:
            pass

    def _send_loop(self, proc, q):
        cfg_sent = False
        sent_any = False
        low_flag = P.FLAG_LOW_LATENCY if self.low_latency else 0
        while self.running:
            try:
                payload, key, pts = q.get(timeout=0.2)
            except queue.Empty:
                if proc.poll() is not None:
                    return sent_any
                continue
            if not cfg_sent and self.config:
                flags = P.FLAG_CODEC_CONFIG | low_flag
                hdr = struct.pack(">IQIII", len(self.config), 0, flags, self.WIDTH, self.HEIGHT)
                self.sock.sendall(hdr + self.config)
                cfg_sent = True
            flags = low_flag | (P.FLAG_KEYFRAME if key else 0)
            hdr = struct.pack(">IQIII", len(payload), pts, flags, self.WIDTH, self.HEIGHT)
            try:
                self.sock.sendall(hdr + payload)
            except Exception as e:
                self._err("video envio: %s" % e)
                return True
            sent_any = True
        return True


# =============================================================================================
# RECEIVER: audio (UDP/TCP LMA2 + FEC + Opus -> WASAPI output)
# =============================================================================================
class WinAudioPlayer:
    def __init__(self, session_id, low_latency, tcp_sock, udp_send_ack, on_finished=None,
                 output_device=None):
        self.session = session_id & 0xFFFFFFFF
        self.low_latency = low_latency
        self.tcp = tcp_sock
        self.udp_send_ack = udp_send_ack
        self.on_finished = on_finished
        self.output_device = output_device  # playback device name; None = system default
        self.running = True
        self.lock = threading.Lock()
        self.frames = {}          # seq -> (payload, pts, samples, arrival_ns)
        self.blocks = {}          # base -> {"data": [bytes|None]*3, "parity": [bytes|None]*2}
        self.next_seq = -1
        self.next_release_ns = 0
        self.in_gap = False
        self.target_ns = (45 if low_latency else 110) * 1_000_000
        self.grace_ns = (35 if low_latency else 60) * 1_000_000
        self.last_pcm = None
        self.conceal_gain = 0.7
        self.next_conceal_pts = 0
        self.ring = collections.deque()   # decoded PCM chunks (bytes, 3840)
        self.ring_frames = 0
        self.ring_lock = threading.Lock()
        self.stream = None
        self.decoder = None
        self.sched_thread = None
        self.tcp_thread = None
        self.acks = 0

    def start(self):
        self.decoder = P.OpusDecoder()
        if sd is not None:
            idx = resolve_output_device(self.output_device)
            candidates = ([idx, None] if idx is not None else [None])
            for dev in candidates:
                try:
                    self.stream = sd.OutputStream(samplerate=P.SAMPLE_RATE, channels=P.CHANNELS,
                                                  dtype="int16", blocksize=P.PACKET_FRAMES,
                                                  latency="low", device=dev, callback=self._audio_cb)
                    self.stream.start()
                    break
                except Exception:
                    self.stream = None
        self.sched_thread = threading.Thread(target=self._scheduler, name="LMAudioRecvSched", daemon=True)
        self.sched_thread.start()
        if self.tcp is not None:
            self.tcp_thread = threading.Thread(target=self._tcp_loop, name="LMAudioRecvTcp", daemon=True)
            self.tcp_thread.start()

    def stop(self):
        if not self.running:
            return
        self.running = False
        try:
            if self.tcp is not None:
                self.tcp.close()
        except Exception:
            pass
        self.tcp = None
        try:
            if self.stream is not None:
                self.stream.stop()
                self.stream.close()
        except Exception:
            pass
        self.stream = None
        with self.lock:
            self.lock.notify_all() if hasattr(self.lock, "notify_all") else None
        if self.sched_thread is not None and self.sched_thread is not threading.current_thread():
            self.sched_thread.join(timeout=0.8)
        if self.tcp_thread is not None and self.tcp_thread is not threading.current_thread():
            self.tcp_thread.join(timeout=0.5)
        if self.decoder is not None:
            self.decoder.close()
            self.decoder = None
        if self.on_finished:
            try:
                self.on_finished(self)
            except Exception:
                pass

    def _tcp_loop(self):
        s = self.tcp
        try:
            while self.running:
                hdr2 = self._recv_exact(s, 2)
                if not hdr2:
                    break
                ln = struct.unpack(">H", hdr2)[0]
                if ln <= 0 or ln > 4000:
                    break
                body = self._recv_exact(s, P.AUDIO_PACKET_HEADER_SIZE + ln)
                if not body:
                    break
                self.on_packet(body)
        except Exception:
            pass
        if self.running:
            self.stop()

    @staticmethod
    def _recv_exact(sock, n):
        buf = bytearray()
        while len(buf) < n:
            try:
                part = sock.recv(n - len(buf))
            except Exception:
                return None
            if not part:
                return None
            buf.extend(part)
        return bytes(buf)

    def on_packet(self, buf):
        parsed = P.parse_audio_packet(buf)
        if parsed is None:
            return
        session, seq, pts, samples, flags, payload = parsed
        if session != self.session or not payload or len(payload) > 4000:
            return
        now = time.monotonic_ns()
        with self.lock:
            if not self.running:
                return
            if flags & P.AUDIO_PACKET_FLAG_FEC:
                parity = (flags >> 1) & 3
                if parity >= P.FEC_PARITY:
                    return
                b = self.blocks.get(seq)
                if b is None:
                    b = {"base": seq, "data": [None, None, None], "parity": [None, None]}
                    self.blocks[seq] = b
                if b["parity"][parity] is None:
                    b["parity"][parity] = payload
                    self._try_recover(b, now)
            else:
                if self.next_seq >= 0 and seq < self.next_seq:
                    return
                if seq not in self.frames:
                    s = samples if samples > 0 else P.opus_packet_samples(payload)
                    self.frames[seq] = (payload, pts, s, now)
                base = seq - (seq % P.FEC_DATA)
                slot = seq % P.FEC_DATA
                b = self.blocks.get(base)
                if b is None:
                    b = {"base": base, "data": [None, None, None], "parity": [None, None]}
                    self.blocks[base] = b
                if b["data"][slot] is None:
                    b["data"][slot] = payload
                    self._try_recover(b, now)
                if len(self.blocks) > 64:
                    for k in sorted(self.blocks.keys())[:len(self.blocks) - 64]:
                        self.blocks.pop(k, None)

    def _try_recover(self, b, now):
        ref = b["parity"][0] if b["parity"][0] is not None else b["parity"][1]
        if ref is None:
            return
        parsed = P.parse_fec_payload(ref)
        if parsed is None:
            return
        lengths, ptss, _ = parsed
        if any(l <= 0 or l > 4000 for l in lengths):
            return
        missing = 0
        max_len = max(lengths)
        for i in range(P.FEC_DATA):
            if b["data"][i] is None:
                missing += 1
            elif len(b["data"][i]) != lengths[i]:
                return
        if missing == 0:
            return
        def parity_slice(p):
            if p is None:
                return None
            pp = P.parse_fec_payload(p)
            if pp is None or len(pp[2]) < max_len:
                return None
            return pp[2][:max_len]
        p0 = parity_slice(b["parity"][0])
        p1 = parity_slice(b["parity"][1])
        if p0 is None and p1 is None:
            return
        data = list(b["data"])
        if P.fec_recover(data, list(lengths), p0, p1) <= 0:
            return
        for i in range(P.FEC_DATA):
            b["data"][i] = data[i]
        # Need base seq: block key stored in caller; recover via parity prefix? store in b.
        base = b.get("base")
        if base is None:
            return
        for i in range(P.FEC_DATA):
            seq = base + i
            if (self.next_seq < 0 or seq >= self.next_seq) and seq not in self.frames:
                payload = b["data"][i]
                if payload is None:
                    continue
                samples = P.opus_packet_samples(payload)
                self.frames[seq] = (payload, ptss[i], samples, now - self.target_ns)
        for k in [k for k, v in self.blocks.items() if v["data"][0] is not None and
                  v["data"][1] is not None and v["data"][2] is not None]:
            self.blocks.pop(k, None)

    def _push_pcm(self, pcm):
        if not pcm:
            return
        with self.ring_lock:
            self.ring.append(pcm)
            self.ring_frames += len(pcm) // 4
            # Bound receiver latency: drop oldest 20 ms chunks above 600 ms queued.
            while self.ring_frames > P.SAMPLE_RATE * 600 // 1000 and len(self.ring) > 1:
                old = self.ring.popleft()
                self.ring_frames -= len(old) // 4

    def _audio_cb(self, outdata, frames, time_info, status):
        out = np.zeros((frames, P.CHANNELS), dtype="<i2")
        got = 0
        with self.ring_lock:
            while got < frames and self.ring:
                chunk = self.ring[0]
                avail = len(chunk) // 4
                take = min(avail, frames - got)
                arr = np.frombuffer(chunk[:take * 4], dtype="<i2").reshape(-1, P.CHANNELS)
                out[got:got + take] = arr
                got += take
                if take == avail:
                    self.ring.popleft()
                    self.ring_frames -= avail
                else:
                    self.ring[0] = chunk[take * 4:]
                    self.ring_frames -= take
                    break
        outdata[:] = out

    def _scheduler(self):
        import numpy as _np
        while self.running:
            f = None
            conceal = False
            with self.lock:
                while self.running:
                    now = time.monotonic_ns()
                    if self.next_seq < 0:
                        if not self.frames:
                            break
                        self.next_seq = min(self.frames.keys())
                    cand = self.frames.get(self.next_seq)
                    if cand is not None:
                        due = cand[3] + self.target_ns
                        release_at = due if self.next_release_ns == 0 else max(self.next_release_ns, due)
                        if release_at > now:
                            break
                        f = self.frames.pop(self.next_seq)
                        self.next_seq += 1
                        dur_ns = max(f[2], 1) * 1_000_000_000 // P.SAMPLE_RATE
                        self.next_release_ns = release_at + dur_ns
                        self.in_gap = False
                        break
                    if self.next_release_ns == 0:
                        break
                    slot = self.next_release_ns
                    deadline = slot + (0 if self.in_gap else self.grace_ns)
                    if now < deadline:
                        break
                    self.next_seq += 1
                    self.next_release_ns = slot + P.PACKET_FRAMES * 1_000_000_000 // P.SAMPLE_RATE
                    conceal = True
                    self.in_gap = True
                    break
            if not self.running:
                break
            if f is None and not conceal:
                time.sleep(0.002)
                continue
            if conceal:
                if self.last_pcm is not None and len(self.last_pcm) == P.PACKET_FRAMES * 4:
                    arr = _np.frombuffer(self.last_pcm, dtype="<i2").astype(_np.float32) * self.conceal_gain
                    pcm = _np.clip(_np.round(arr), -32768, 32767).astype("<i2").tobytes()
                    self.conceal_gain = max(0.02, self.conceal_gain * 0.5)
                else:
                    pcm = bytes(P.PACKET_FRAMES * 4)
                if self.next_conceal_pts > 0:
                    self.next_conceal_pts += 20000
                self._push_pcm(pcm)
                continue
            payload, pts, samples, _ = f
            pcm = self.decoder.decode(payload) if self.decoder is not None else b""
            if pcm:
                self.last_pcm = pcm
                self.conceal_gain = 0.7
                self.next_conceal_pts = pts + 20000
                self._push_pcm(pcm)
            else:
                pcm = self.last_pcm if self.last_pcm is not None else bytes(P.PACKET_FRAMES * 4)
                self._push_pcm(pcm)


# =============================================================================================
# RECEIVER: video (LMV1 TCP -> PyAV H.264 -> RGB frames)
# =============================================================================================
class WinVideoReceiver:
    def __init__(self, sock, on_frame=None, on_closed=None, on_error=None):
        self.sock = sock
        self.on_frame = on_frame
        self.on_closed = on_closed
        self.on_error = on_error
        self.running = True
        self.config = b""
        self.q = queue.Queue(maxsize=240)
        self.reader = None
        self.decoder_thread = None
        self.decoder = None
        self.low_latency = True

    def start(self):
        self.reader = threading.Thread(target=self._read_loop, name="LMVideoRecvRead", daemon=True)
        self.decoder_thread = threading.Thread(target=self._decode_loop, name="LMVideoRecvDec", daemon=True)
        self.reader.start()
        self.decoder_thread.start()

    def stop(self):
        if not self.running:
            return
        self.running = False
        try:
            self.sock.close()
        except Exception:
            pass
        if self.decoder is not None:
            try:
                self.decoder.close()
            except Exception:
                pass
            self.decoder = None
        if self.on_closed:
            try:
                self.on_closed(self)
            except Exception:
                pass

    def _read_exact(self, n):
        buf = bytearray()
        while len(buf) < n and self.running:
            try:
                part = self.sock.recv(n - len(buf))
            except Exception:
                return None
            if not part:
                return None
            buf.extend(part)
        return bytes(buf) if len(buf) == n else None

    def _read_loop(self):
        try:
            hdr = self._read_exact(16)
            if not hdr or hdr[:4] != P.VIDEO_MAGIC:
                raise RuntimeError("video handshake invalido")
            # version, codec, flags, width, height
            while self.running:
                fh = self._read_exact(P.VIDEO_HEADER_SIZE)
                if not fh:
                    break
                size, pts, flags, w, h = struct.unpack(">IQIII", fh)
                if size <= 0 or size > 8 * 1024 * 1024:
                    break
                payload = self._read_exact(size)
                if payload is None:
                    break
                if flags & P.FLAG_CODEC_CONFIG:
                    self.config = payload
                    continue
                self.low_latency = bool(flags & P.FLAG_LOW_LATENCY)
                key = bool(flags & P.FLAG_KEYFRAME)
                try:
                    self.q.put_nowait((payload, key, pts))
                except queue.Full:
                    try:
                        self.q.get_nowait()
                    except Exception:
                        pass
                    try:
                        self.q.put_nowait((payload, key, pts))
                    except Exception:
                        pass
        except Exception as e:
            if self.on_error:
                try:
                    self.on_error(str(e))
                except Exception:
                    pass
        if self.running:
            self.stop()

    def _decode_loop(self):
        try:
            self.decoder = av.CodecContext.create("h264", "r")
            try:
                self.decoder.thread_count = 2
            except Exception:
                pass
            self.decoder.open()
        except Exception as e:
            if self.on_error:
                self.on_error("decoder: %s" % e)
            self.stop()
            return
        first = True
        while self.running:
            try:
                payload, key, pts = self.q.get(timeout=0.2)
            except queue.Empty:
                continue
            data = payload
            if key and self.config:
                data = self.config + payload
            try:
                frames = self.decoder.decode(av.Packet(data))
            except Exception:
                continue
            for fr in frames:
                if not self.running:
                    break
                try:
                    rgb = fr.to_ndarray(format="rgb24")
                except Exception:
                    continue
                h, w = rgb.shape[:2]
                if self.on_frame:
                    try:
                        self.on_frame(rgb.tobytes(), w, h)
                    except Exception:
                        pass
                first = False


# =============================================================================================
# RECEIVER SERVER: TCP video 47811, TCP audio handshake 47812, UDP audio 47813
# =============================================================================================
class ReceiverServer:
    def __init__(self, on_video_frame=None, on_video_started=None, on_video_closed=None,
                 on_audio_started=None, on_audio_closed=None, on_error=None, get_output_device=None):
        self.on_video_frame = on_video_frame
        self.on_video_started = on_video_started
        self.on_video_closed = on_video_closed
        self.on_audio_started = on_audio_started
        self.on_audio_closed = on_audio_closed
        self.on_error = on_error
        self.get_output_device = get_output_device  # callable -> playback device name or None
        self.running = False
        self.video_srv = None
        self.audio_srv = None
        self.udp = None
        self.audio_player = None
        self.audio_lock = threading.RLock()
        self.video_receiver = None
        self.threads = []

    def start(self):
        if self.running:
            return True
        self.running = True
        try:
            self.udp = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
            self.udp.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
            try:
                self.udp.setsockopt(socket.SOL_SOCKET, socket.SO_RCVBUF, 128 * 1024)
            except Exception:
                pass
            self.udp.bind(("0.0.0.0", P.AUDIO_UDP_PORT))
            self.udp.settimeout(0.3)
            self.video_srv = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
            self.video_srv.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
            self.video_srv.bind(("0.0.0.0", P.VIDEO_PORT))
            self.video_srv.listen(2)
            self.video_srv.settimeout(0.3)
            self.audio_srv = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
            self.audio_srv.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
            self.audio_srv.bind(("0.0.0.0", P.AUDIO_PORT))
            self.audio_srv.listen(2)
            self.audio_srv.settimeout(0.3)
        except Exception as e:
            self.running = False
            if self.on_error:
                self.on_error("receptor: %s" % e)
            return False
        for target, name in ((self._udp_loop, "LMUdpRecv"), (self._video_loop, "LMVideoAccept"),
                             (self._audio_loop, "LMAudioAccept")):
            t = threading.Thread(target=target, name=name, daemon=True)
            t.start()
            self.threads.append(t)
        return True

    def stop(self):
        self.running = False
        for s in (self.udp, self.video_srv, self.audio_srv):
            try:
                if s is not None:
                    s.close()
            except Exception:
                pass
        self.udp = self.video_srv = self.audio_srv = None
        with self.audio_lock:
            p = self.audio_player
            self.audio_player = None
        if p is not None:
            p.stop()
        vr = self.video_receiver
        self.video_receiver = None
        if vr is not None:
            vr.stop()
        for t in self.threads:
            t.join(timeout=0.5)
        self.threads = []

    def end_session(self):
        with self.audio_lock:
            p = self.audio_player
            self.audio_player = None
        if p is not None:
            p.stop()
        vr = self.video_receiver
        self.video_receiver = None
        if vr is not None:
            vr.stop()

    def _udp_send_ack(self, addr, port, session):
        u = self.udp
        if u is None:
            return
        try:
            u.sendto(P.AUDIO_ACK_MAGIC + struct.pack(">I", session & 0xFFFFFFFF), (addr, port))
        except Exception:
            pass

    def _udp_loop(self):
        while self.running:
            try:
                data, addr = self.udp.recvfrom(2048)
            except socket.timeout:
                continue
            except Exception:
                break
            parsed = P.parse_audio_packet(data)
            if parsed is None:
                continue
            session, seq, pts, samples, flags, payload = parsed
            with self.audio_lock:
                p = self.audio_player
            if p is None or p.session != session:
                continue
            if p.acks < 4:
                p.acks += 1
                self._udp_send_ack(addr[0], addr[1], session)
            p.on_packet(data)

    def _video_loop(self):
        while self.running:
            try:
                s, addr = self.video_srv.accept()
            except socket.timeout:
                continue
            except Exception:
                break
            try:
                s.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
                old = self.video_receiver
                self.video_receiver = None
                if old is not None:
                    old.stop()

                def on_closed(vr, addr=addr):
                    fire = self.video_receiver is vr
                    if fire:
                        self.video_receiver = None
                    if fire and self.on_video_closed:
                        self.on_video_closed()

                vr = WinVideoReceiver(s, on_frame=self.on_video_frame, on_closed=on_closed,
                                      on_error=self.on_error)
                self.video_receiver = vr
                if self.on_video_started:
                    self.on_video_started(addr[0])
                vr.start()
            except Exception as e:
                try:
                    s.close()
                except Exception:
                    pass
                if self.on_error:
                    self.on_error("video: %s" % e)

    def _audio_loop(self):
        while self.running:
            try:
                s, addr = self.audio_srv.accept()
            except socket.timeout:
                continue
            except Exception:
                break
            try:
                s.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
                hdr = WinAudioPlayer._recv_exact(s, P.AUDIO_HEADER_SIZE)
                if hdr is None:
                    s.close()
                    continue
                info = P.parse_audio_handshake(hdr)
                if info is None:
                    s.close()
                    continue
                with self.audio_lock:
                    old = self.audio_player
                    if old is not None:
                        old.stop()

                    def on_finished(player):
                        with self.audio_lock:
                            if self.audio_player is player:
                                self.audio_player = None
                        if self.on_audio_closed:
                            self.on_audio_closed()

                    output_dev = None
                    if self.get_output_device is not None:
                        try:
                            output_dev = self.get_output_device()
                        except Exception:
                            output_dev = None
                    player = WinAudioPlayer(info["session"], info["low_latency"], s,
                                            self._udp_send_ack, on_finished=on_finished,
                                            output_device=output_dev)
                    self.audio_player = player
                player.start()
                s.sendall(b"K")
                if self.on_audio_started:
                    self.on_audio_started(addr[0])
            except Exception as e:
                try:
                    s.close()
                except Exception:
                    pass
                if self.on_error:
                    self.on_error("audio: %s" % e)

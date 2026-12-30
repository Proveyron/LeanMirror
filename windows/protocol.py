# -*- coding: utf-8 -*-
"""LeanMirror wire protocol v2 shared by the Windows build (same as Android LMV1 + LMA2)."""
import re
import struct
from fractions import Fraction

import av
import numpy as np

DISCOVERY_PORT = 47810
VIDEO_PORT = 47811
AUDIO_PORT = 47812
AUDIO_UDP_PORT = 47813
HTTP_PORT = 8080

DISCOVER_MSG = b"LEANMIRROR/1 DISCOVER\n"
HERE_PREFIX = "LEANMIRROR/1 HERE "

VIDEO_MAGIC = b"LMV1"
AUDIO_MAGIC = b"LMA2"
AUDIO_ACK_MAGIC = b"LMU2"

FLAG_KEYFRAME = 1
FLAG_CODEC_CONFIG = 2
FLAG_LOW_LATENCY = 4
VIDEO_FLAG_SET_SCALE = 0x8000
VIDEO_HEADER_SIZE = 24

SAMPLE_RATE = 48000
CHANNELS = 2
PACKET_FRAMES = 960          # 20 ms
AUDIO_BITRATE = 192000
AUDIO_VERSION = 2
AUDIO_HEADER_SIZE = 24
AUDIO_PACKET_HEADER_SIZE = 20
AUDIO_FLAG_LOW_LATENCY = 1
AUDIO_PACKET_FLAG_FEC = 1

FEC_DATA = 3
FEC_PARITY = 2
FEC_COEF = (1, 2, 4)
FEC_PREFIX = FEC_DATA * 2 + FEC_DATA * 8   # 3 lengths (u16) + 3 pts (i64) = 30 bytes

# Game = 24 Mbps default, 18 floor; Movie = 30 Mbps default, 24 floor.
GAME_BITRATE_MBPS = 24
GAME_BITRATE_FLOOR = 18
MOVIE_BITRATE_MBPS = 30
MOVIE_BITRATE_FLOOR = 24


# ---------------------------------------------------------------------------------------------
# GF(256) / FEC 3 data + 2 parity (mirrors AudioFec.java)
# ---------------------------------------------------------------------------------------------
def gf_mul(a, b):
    r = 0
    a &= 0xFF
    b &= 0xFF
    while b:
        if b & 1:
            r ^= a
        a <<= 1
        if a & 0x100:
            a ^= 0x11D
        b >>= 1
    return r & 0xFF


def gf_inv(a):
    a &= 0xFF
    if a == 0:
        return 0
    r, base, e = 1, a, 254
    while e:
        if e & 1:
            r = gf_mul(r, base)
        base = gf_mul(base, base)
        e >>= 1
    return r


def fec_encode(data, lengths):
    """data: list of 3 bytes; lengths: list of 3 ints. Returns [p0, p1] bytes."""
    max_len = max(lengths)
    p0 = bytearray(max_len)
    p1 = bytearray(max_len)
    for k in range(max_len):
        v0 = data[0][k] if k < lengths[0] else 0
        v1 = data[1][k] if k < lengths[1] else 0
        v2 = data[2][k] if k < lengths[2] else 0
        p0[k] = v0 ^ v1 ^ v2
        p1[k] = gf_mul(FEC_COEF[0], v0) ^ gf_mul(FEC_COEF[1], v1) ^ gf_mul(FEC_COEF[2], v2)
    return bytes(p0), bytes(p1)


def fec_recover(data, lens, p0, p1):
    """Rebuilds missing shards in data (None = missing). Returns number rebuilt."""
    missing = [i for i in range(FEC_DATA) if data[i] is None]
    if not missing or len(missing) > 2:
        return 0
    parity_len = max(len(p0) if p0 is not None else 0, len(p1) if p1 is not None else 0)
    if any(l < 0 or l > parity_len for l in lens):
        return 0
    if len(missing) == 1:
        i = missing[0]
        out = bytearray(lens[i])
        if p0 is not None:
            for k in range(lens[i]):
                v = p0[k]
                for j in range(FEC_DATA):
                    if j != i and k < lens[j]:
                        v ^= data[j][k]
                out[k] = v
        elif p1 is not None:
            inv = gf_inv(FEC_COEF[i])
            for k in range(lens[i]):
                v = p1[k]
                for j in range(FEC_DATA):
                    if j != i and k < lens[j]:
                        v ^= gf_mul(FEC_COEF[j], data[j][k])
                out[k] = gf_mul(v, inv)
        else:
            return 0
        data[i] = bytes(out)
        return 1
    if p0 is None or p1 is None:
        return 0
    i, j = missing
    k_idx = 3 - i - j
    dk = data[k_idx]
    lk = lens[k_idx]
    di = bytearray(lens[i])
    dj = bytearray(lens[j])
    inv = gf_inv(FEC_COEF[i] ^ FEC_COEF[j])
    if inv == 0:
        return 0
    for k in range(parity_len):
        known = dk[k] if (dk is not None and k < lk) else 0
        s0 = p0[k] ^ known
        s1 = p1[k] ^ gf_mul(FEC_COEF[k_idx], known)
        vi = gf_mul(s1 ^ gf_mul(FEC_COEF[j], s0), inv)
        vj = s0 ^ vi
        if k < lens[i]:
            di[k] = vi
        if k < lens[j]:
            dj[k] = vj
    data[i] = bytes(di)
    data[j] = bytes(dj)
    return 2


# ---------------------------------------------------------------------------------------------
# Audio packet helpers
# ---------------------------------------------------------------------------------------------
def build_audio_handshake(session_id, low_latency, bitrate=AUDIO_BITRATE):
    return (AUDIO_MAGIC + bytes([AUDIO_VERSION, 1 if low_latency else 0])
            + struct.pack(">HIHHII", 0, SAMPLE_RATE, CHANNELS, 16, bitrate, session_id & 0xFFFFFFFF))


def parse_audio_handshake(hdr):
    if len(hdr) != AUDIO_HEADER_SIZE or hdr[:4] != AUDIO_MAGIC:
        return None
    version, flags = hdr[4], hdr[5]
    reserved, rate, ch, bits, bitrate, session = struct.unpack(">HIHHII", hdr[6:24])
    if version != AUDIO_VERSION or rate != SAMPLE_RATE or ch != CHANNELS or bits != 16:
        return None
    if bitrate <= 0 or bitrate > 510000:
        return None
    return {"low_latency": bool(flags & AUDIO_FLAG_LOW_LATENCY), "bitrate": bitrate,
            "session": session}


def build_audio_packet(session_id, seq, pts_us, samples, flags, payload):
    return struct.pack(">IIqHH", session_id & 0xFFFFFFFF, seq & 0xFFFFFFFF, pts_us,
                       samples, flags) + payload


def parse_audio_packet(buf):
    if len(buf) < AUDIO_PACKET_HEADER_SIZE:
        return None
    session, seq, pts, samples, flags = struct.unpack(">IIqHH", buf[:AUDIO_PACKET_HEADER_SIZE])
    return session, seq, pts, samples, flags, buf[AUDIO_PACKET_HEADER_SIZE:]


def build_fec_payload(lengths, ptss, parity):
    return struct.pack(">HHHqqq", lengths[0], lengths[1], lengths[2], ptss[0], ptss[1], ptss[2]) + parity


def parse_fec_payload(payload):
    if len(payload) < FEC_PREFIX:
        return None
    lengths = struct.unpack(">HHH", payload[:6])
    ptss = struct.unpack(">qqq", payload[6:30])
    return lengths, ptss, payload[FEC_PREFIX:]


def opus_packet_samples(payload):
    if not payload:
        return PACKET_FRAMES
    toc = payload[0]
    config, code = toc >> 3, toc & 3
    if config < 12:
        samples = (480, 960, 1920, 2880)[config & 3]
    elif config < 16:
        samples = 480 if (config & 1) == 0 else 960
    else:
        samples = (120, 240, 480, 960)[config & 3]
    frames = 1
    if code in (1, 2):
        frames = 2
    elif code == 3:
        if len(payload) < 2:
            return PACKET_FRAMES
        frames = payload[1] & 0x3F
        if frames <= 0:
            return PACKET_FRAMES
    total = samples * frames
    return total if 0 < total <= SAMPLE_RATE else PACKET_FRAMES


# ---------------------------------------------------------------------------------------------
# Opus encode/decode via PyAV (libopus)
# ---------------------------------------------------------------------------------------------
class OpusEncoder:
    def __init__(self, bitrate=AUDIO_BITRATE):
        self.ctx = av.CodecContext.create("libopus", "w")
        self.ctx.sample_rate = SAMPLE_RATE
        self.ctx.layout = "stereo"
        self.ctx.format = "s16"
        self.ctx.bit_rate = bitrate
        self.ctx.time_base = Fraction(1, SAMPLE_RATE)
        self.ctx.options = {"application": "lowdelay"}
        self.ctx.open()
        self.pts = 0

    def encode(self, pcm_interleaved_s16):
        """pcm: numpy int16 array length 1920 (960 frames stereo). Returns list of bytes."""
        frame = av.AudioFrame(format="s16", layout="stereo", samples=PACKET_FRAMES)
        frame.sample_rate = SAMPLE_RATE
        frame.time_base = Fraction(1, SAMPLE_RATE)
        frame.pts = self.pts
        self.pts += PACKET_FRAMES
        raw = np.asarray(pcm_interleaved_s16, dtype="<i2").tobytes()
        if len(raw) != PACKET_FRAMES * 4:
            buf = np.zeros(PACKET_FRAMES * 4, dtype=np.uint8)
            buf[:min(len(raw), len(buf))] = np.frombuffer(raw[:len(buf)], dtype=np.uint8)
            raw = buf.tobytes()
        plane = np.frombuffer(frame.planes[0], dtype=np.uint8)
        plane[:len(raw)] = np.frombuffer(raw, dtype=np.uint8)
        return [bytes(p) for p in self.ctx.encode(frame)]

    def close(self):
        try:
            self.ctx.close()
        except Exception:
            pass


class OpusDecoder:
    def __init__(self):
        self.ctx = av.CodecContext.create("libopus", "r")
        self.ctx.sample_rate = SAMPLE_RATE
        self.ctx.layout = "stereo"
        self.ctx.format = "s16"
        self.ctx.open()

    def decode(self, payload):
        """Decode one Opus packet to interleaved s16 PCM bytes (or b'')."""
        try:
            frames = self.ctx.decode(av.Packet(payload))
        except Exception:
            return b""
        out = bytearray()
        for fr in frames:
            arr = fr.to_ndarray()
            out += np.asarray(arr, dtype="<i2").tobytes()
        return bytes(out)

    def close(self):
        try:
            self.ctx.close()
        except Exception:
            pass


# ---------------------------------------------------------------------------------------------
# H.264 Annex-B access-unit parser (ffmpeg -f h264 output with aud=1)
# ---------------------------------------------------------------------------------------------
_AUD_RE = re.compile(rb"(?:\x00\x00\x00\x01|\x00\x00\x01)\x09")


class AuParser:
    """Splits an Annex-B H.264 byte stream into access units delimited by AUD NALs."""

    def __init__(self):
        self.buf = bytearray()

    def feed(self, data):
        self.buf.extend(data)
        aus = []
        matches = list(_AUD_RE.finditer(self.buf))
        if len(matches) >= 2:
            for i in range(len(matches) - 1):
                start = matches[i].start()
                end = matches[i + 1].start()
                if end > start:
                    aus.append(bytes(self.buf[start:end]))
            del self.buf[:matches[-1].start()]
        elif len(self.buf) > 8 * 1024 * 1024:
            del self.buf[:-1024 * 1024]
        return aus

    def flush(self):
        if self.buf:
            out = bytes(self.buf)
            self.buf.clear()
            return out
        return b""


def split_nals(au):
    """Returns list of (nal_type, nal_bytes_with_start_code)."""
    starts = [m.start() for m in re.finditer(rb"(?:\x00\x00\x00\x01|\x00\x00\x01)", au)]
    out = []
    for i, s in enumerate(starts):
        e = starts[i + 1] if i + 1 < len(starts) else len(au)
        chunk = au[s:e]
        off = 4 if chunk.startswith(b"\x00\x00\x00\x01") else 3
        if len(chunk) > off:
            out.append((chunk[off] & 0x1F, chunk))
    return out

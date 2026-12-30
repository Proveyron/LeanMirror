package com.leanhome.mirror;

/** Wire protocol shared by the phone sender and the TV receiver. All integers big-endian. */
public final class MirrorProto {
    private MirrorProto() {}

    public static final int DISCOVERY_PORT = 47810;
    public static final int VIDEO_PORT = 47811;
    public static final int AUDIO_PORT = 47812;
    public static final int AUDIO_UDP_PORT = 47813;
    public static final int HTTP_PORT = 8080;

    public static final String DISCOVER_MSG = "LEANMIRROR/1 DISCOVER\n";
    public static final String HERE_PREFIX = "LEANMIRROR/1 HERE ";
    /** Intent extra: ask MainActivity to start casting to this host (remote drag-and-drop). */
    public static final String EXTRA_CAST_TO = "cast_to";

    public static final byte[] VIDEO_MAGIC = {'L', 'M', 'V', '1'};
    public static final byte[] AUDIO_MAGIC = {'L', 'M', 'A', '2'};
    public static final byte[] AUDIO_ACK_MAGIC = {'L', 'M', 'U', '2'};

    public static final int CODEC_H264 = 1;
    /** Reserved short in the video handshake: when set, low 2 bits carry the phone's scale mode. */
    public static final int VIDEO_FLAG_SET_SCALE = 0x8000;

    // Video frame header (24 bytes): size(4), ptsUs(8), flags(4), width(4), height(4)
    public static final int VIDEO_HEADER_SIZE = 24;
    public static final int FLAG_KEYFRAME = 1;
    public static final int FLAG_CODEC_CONFIG = 2;
    public static final int FLAG_LOW_LATENCY = 4;

    // Audio v2: Opus (192 kbps) + 16-bit PCM output. Handshake over TCP 47812 (24 bytes):
    // magic(4) version(1) flags(1) reserved(2) sampleRate(4) channels(2) bits(2) bitrate(4)
    // sessionId(4). Audio packets flow over UDP 47813 (preferred) or TCP 47812 (fallback):
    // 20-byte header sessionId(4) seq(4) ptsUs(8) frameSamples(2) flags(2) + Opus payload.
    // Over TCP fallback each packet is prefixed by a 2-byte payload length.
    public static final int AUDIO_VERSION = 2;
    public static final int AUDIO_HEADER_SIZE = 24;
    public static final int AUDIO_PACKET_HEADER_SIZE = 20;
    public static final int AUDIO_FLAG_LOW_LATENCY = 1;
    public static final int AUDIO_PACKET_FLAG_FEC = 1;
    public static final int AUDIO_PACKET_TYPE_MASK = 1;
    public static final int AUDIO_PACKET_PARITY_SHIFT = 1;
    public static final int AUDIO_BITRATE = 192000;
    public static final int AUDIO_PACKET_FRAMES = 960; // 20 ms at 48 kHz (platform Opus frame)
    public static final int AUDIO_FEC_BLOCK = AudioFec.DATA_SHARDS;

    public static final int MAX_VIDEO_FRAME = 8 * 1024 * 1024;

    public static final int SAMPLE_RATE = 48000;
    public static final int CHANNELS = 2;

    /**
     * Samples per channel in an Opus packet, parsed from the TOC byte. Returns 960 on anything
     * unexpected (the platform encoder emits 20 ms frames).
     */
    public static int opusPacketSamples(byte[] p, int off, int len) {
        if (p == null || len < 1) return AUDIO_PACKET_FRAMES;
        int toc = p[off] & 0xFF;
        int config = toc >> 3;
        int code = toc & 3;
        int samples;
        if (config < 12) {
            int idx = config & 3;
            samples = idx == 0 ? 480 : idx == 1 ? 960 : idx == 2 ? 1920 : 2880;
        } else if (config < 16) {
            samples = (config & 1) == 0 ? 480 : 960;
        } else {
            int idx = config & 3;
            samples = idx == 0 ? 120 : idx == 1 ? 240 : idx == 2 ? 480 : 960;
        }
        int frames = 1;
        if (code == 1 || code == 2) frames = 2;
        else if (code == 3) {
            if (len < 2) return AUDIO_PACKET_FRAMES;
            frames = p[off + 1] & 0x3F;
            if (frames <= 0) return AUDIO_PACKET_FRAMES;
        }
        int total = samples * frames;
        if (total <= 0 || total > SAMPLE_RATE) return AUDIO_PACKET_FRAMES;
        return total;
    }
}

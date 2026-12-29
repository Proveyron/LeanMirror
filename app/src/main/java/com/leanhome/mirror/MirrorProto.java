package com.leanhome.mirror;

/** Wire protocol shared by the phone sender and the TV receiver. All integers big-endian. */
public final class MirrorProto {
    private MirrorProto() {}

    public static final int DISCOVERY_PORT = 47810;
    public static final int VIDEO_PORT = 47811;
    public static final int AUDIO_PORT = 47812;
    public static final int HTTP_PORT = 8080;

    public static final String DISCOVER_MSG = "LEANMIRROR/1 DISCOVER\n";
    public static final String HERE_PREFIX = "LEANMIRROR/1 HERE ";

    public static final byte[] VIDEO_MAGIC = {'L', 'M', 'V', '1'};
    public static final byte[] AUDIO_MAGIC = {'L', 'M', 'A', '1'};

    public static final int CODEC_H264 = 1;
    /** Reserved short in the video handshake: when set, low 2 bits carry the phone's scale mode. */
    public static final int VIDEO_FLAG_SET_SCALE = 0x8000;

    // Video frame header (24 bytes): size(4), ptsUs(8), flags(4), width(4), height(4)
    public static final int VIDEO_HEADER_SIZE = 24;
    public static final int FLAG_KEYFRAME = 1;
    public static final int FLAG_CODEC_CONFIG = 2;
    public static final int FLAG_LOW_LATENCY = 4;

    // Audio chunk header (12 bytes): ptsUs(8), frames(4), followed by frames*channels*2 bytes PCM16 LE
    public static final int AUDIO_HEADER_SIZE = 12;

    public static final int MAX_VIDEO_FRAME = 8 * 1024 * 1024;

    public static final int SAMPLE_RATE = 48000;
    public static final int CHANNELS = 2;
}

package com.leanhome.mirror;

/**
 * Small systematic erasure code for the compressed audio stream: 3 data shards + 2 parity
 * shards over GF(256). Any two missing shards in a block can be rebuilt, which covers isolated
 * packet loss and short bursts on Wi-Fi without waiting for retransmission (TCP RTO).
 */
public final class AudioFec {
    public static final int DATA_SHARDS = 3;
    public static final int PARITY_SHARDS = 2;
    public static final int LENGTHS_BYTES = DATA_SHARDS * 2;
    /** FEC payload prefix: 3 lengths (2 bytes each) + 3 pts values (8 bytes each). */
    public static final int PREFIX_BYTES = LENGTHS_BYTES + DATA_SHARDS * 8;

    /** Evaluation coefficients for parity 1; parity 0 uses all ones. Distinct and non-zero. */
    private static final int[] COEF = {1, 2, 4};

    private AudioFec() {}

    static int gfMul(int a, int b) {
        int r = 0;
        a &= 0xFF;
        b &= 0xFF;
        while (b != 0) {
            if ((b & 1) != 0) r ^= a;
            a <<= 1;
            if ((a & 0x100) != 0) a ^= 0x11D;
            b >>= 1;
        }
        return r & 0xFF;
    }

    static int gfInv(int a) {
        a &= 0xFF;
        if (a == 0) return 0;
        // a^254 == a^-1 in GF(256)
        int r = 1, base = a, e = 254;
        while (e > 0) {
            if ((e & 1) != 0) r = gfMul(r, base);
            base = gfMul(base, base);
            e >>= 1;
        }
        return r;
    }

    /**
     * Encodes three data shards into the two parity shards. Data bytes past a shard's length are
     * treated as zero. parityLen must be >= max(l0, l1, l2).
     */
    public static void encode(byte[] d0, int l0, byte[] d1, int l1, byte[] d2, int l2,
                              byte[] p0, byte[] p1, int parityLen) {
        for (int k = 0; k < parityLen; k++) {
            int v0 = k < l0 ? (d0[k] & 0xFF) : 0;
            int v1 = k < l1 ? (d1[k] & 0xFF) : 0;
            int v2 = k < l2 ? (d2[k] & 0xFF) : 0;
            p0[k] = (byte) (v0 ^ v1 ^ v2);
            p1[k] = (byte) (gfMul(COEF[0], v0) ^ gfMul(COEF[1], v1) ^ gfMul(COEF[2], v2));
        }
    }

    /**
     * Rebuilds missing data shards in place. data[i] is null when missing; lens[i] is the true
     * length of data shard i. p0 / p1 are the parity payloads WITHOUT the 6-byte lengths prefix
     * (either may be null). Returns the number of shards rebuilt.
     */
    public static int recover(byte[][] data, int[] lens, byte[] p0, byte[] p1) {
        if (data == null || lens == null || lens.length != DATA_SHARDS) return 0;
        int missingCount = 0;
        int m0 = -1, m1 = -1;
        for (int i = 0; i < DATA_SHARDS; i++) {
            if (data[i] == null) {
                if (missingCount == 0) m0 = i;
                else if (missingCount == 1) m1 = i;
                missingCount++;
            }
        }
        if (missingCount == 0 || missingCount > 2) return 0;
        int parityLen = Math.max(p0 != null ? p0.length : 0, p1 != null ? p1.length : 0);
        for (int i = 0; i < DATA_SHARDS; i++) {
            if (lens[i] < 0 || lens[i] > parityLen) return 0;
        }
        if (missingCount == 1) {
            int i = m0;
            byte[] out = new byte[lens[i]];
            if (p0 != null) {
                for (int k = 0; k < lens[i]; k++) {
                    int v = p0[k] & 0xFF;
                    for (int j = 0; j < DATA_SHARDS; j++) {
                        if (j != i && k < lens[j]) v ^= data[j][k] & 0xFF;
                    }
                    out[k] = (byte) v;
                }
            } else if (p1 != null) {
                int inv = gfInv(COEF[i]);
                for (int k = 0; k < lens[i]; k++) {
                    int v = p1[k] & 0xFF;
                    for (int j = 0; j < DATA_SHARDS; j++) {
                        if (j != i && k < lens[j]) {
                            v ^= gfMul(COEF[j], data[j][k] & 0xFF);
                        }
                    }
                    out[k] = (byte) gfMul(v, inv);
                }
            } else {
                return 0;
            }
            data[i] = out;
            return 1;
        }
        // Two data shards missing: both parities are required.
        if (p0 == null || p1 == null) return 0;
        int i = m0, j = m1;
        int kIdx = 3 - i - j;
        byte[] dk = data[kIdx];
        int lk = lens[kIdx];
        byte[] di = new byte[lens[i]];
        byte[] dj = new byte[lens[j]];
        int inv = gfInv(COEF[i] ^ COEF[j]);
        if (inv == 0) return 0;
        for (int k = 0; k < parityLen; k++) {
            int known = k < lk ? (dk[k] & 0xFF) : 0;
            int s0 = (p0[k] & 0xFF) ^ known;
            int s1 = (p1[k] & 0xFF) ^ gfMul(COEF[kIdx], known);
            int vi = gfMul(s1 ^ gfMul(COEF[j], s0), inv);
            int vj = s0 ^ vi;
            if (k < lens[i]) di[k] = (byte) vi;
            if (k < lens[j]) dj[k] = (byte) vj;
        }
        data[i] = di;
        data[j] = dj;
        return 2;
    }
}

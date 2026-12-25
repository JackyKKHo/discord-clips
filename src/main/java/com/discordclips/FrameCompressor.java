package com.discordclips;

import java.util.Arrays;

/**
 * Fast lossless compression for frames that wait in memory. Every run of 16 bytes is stored as differences to
 * either the byte before or the same byte in the previous frame, using only as many bits as the largest one needs.
 * An unchanged run costs a single byte. Not thread-safe: it reuses its buffers to keep the garbage collector idle.
 */
final class FrameCompressor {

    /** a frame that stands on its own at least this often, so old frames can be dropped */
    static final int KEY_INTERVAL = 15;
    private static final int RUN = 16;
    private static final int FROM_PREVIOUS = 16;

    private byte[] current = {}, last = {}, packed = {};
    private ClipFrame lastFrame;
    private int sinceKey;

    /** Forgets every earlier frame; the next one stands on its own. */
    void reset() {
        lastFrame = null;
        current = last = packed = new byte[0];
    }

    /** @param rgb row-major {@code 0xRRGGBB} pixels; {@code width} and {@code height} must be even */
    ClipFrame compress(int[] rgb, int width, int height, long timestamp) {
        int size = ClipFrame.rawSize(width, height);
        if (current.length != size) {
            current = new byte[size];
            last = new byte[size];
            packed = new byte[size + size / RUN + 2];
        }
        toYuv(rgb, width, height, current);
        boolean key = lastFrame == null || lastFrame.getWidth() != width || lastFrame.getHeight() != height || sinceKey >= KEY_INTERVAL;
        byte[] data = Arrays.copyOf(packed, pack(current, key ? null : last, packed));
        ClipFrame frame = new ClipFrame(width, height, data, key ? null : lastFrame, timestamp);
        sinceKey = key ? 1 : sinceKey + 1;
        lastFrame = frame;
        byte[] t = last;
        last = current;
        current = t;
        return frame;
    }

    /** BT.709 limited range, the usual colours of an HD video */
    private static void toYuv(int[] rgb, int width, int height, byte[] out) {
        int u = width * height, v = u + u / 4;
        for (int by = 0; by < height; by += 2) {
            for (int bx = 0; bx < width; bx += 2, u++, v++) {
                int r = 0, g = 0, b = 0;
                for (int k = 0; k < 4; k++) {
                    int i = (by + (k >> 1)) * width + bx + (k & 1), p = rgb[i];
                    int cr = p >> 16 & 0xFF, cg = p >> 8 & 0xFF, cb = p & 0xFF;
                    out[i] = (byte) (16 + (11966 * cr + 40254 * cg + 4064 * cb + 32768 >> 16));
                    r += cr;
                    g += cg;
                    b += cb;
                }
                out[u] = (byte) (128 + (-6596 * r - 22189 * g + 28784 * b + 131072 >> 18));
                out[v] = (byte) (128 + (28784 * r - 26145 * g - 2639 * b + 131072 >> 18));
            }
        }
    }

    /** @return number of bytes written to {@code out} */
    private static int pack(byte[] in, byte[] previous, byte[] out) {
        int o = 0;
        for (int from = 0; from < in.length; from += RUN) {
            int to = Math.min(from + RUN, in.length);
            byte before = from == 0 ? 0 : in[from - 1], b = before;
            int spatial = 0, temporal = 0;
            for (int i = from; i < to; i++) {
                spatial |= zigzag(in[i] - b);
                b = in[i];
                if (previous != null) temporal |= zigzag(in[i] - previous[i]);
            }
            boolean usePrevious = previous != null && temporal <= spatial;
            int bits = 32 - Integer.numberOfLeadingZeros(usePrevious ? temporal : spatial);
            out[o++] = (byte) (usePrevious ? bits | FROM_PREVIOUS : bits);
            if (bits == 0) continue;
            int hold = 0, held = 0;
            b = before;
            for (int i = from; i < to; i++) {
                hold |= zigzag(in[i] - (usePrevious ? previous[i] : b)) << held;
                b = in[i];
                held += bits;
                if (held >= 8) {
                    out[o++] = (byte) hold;
                    hold >>>= 8;
                    held -= 8;
                }
            }
            if (held > 0) out[o++] = (byte) hold;
        }
        return o;
    }

    /** @param out holds the previous frame, and the unpacked one afterwards */
    static void unpack(byte[] data, byte[] out) {
        int d = 0;
        for (int from = 0; from < out.length; from += RUN) {
            int to = Math.min(from + RUN, out.length);
            int header = data[d++], bits = header & 15;
            boolean usePrevious = (header & FROM_PREVIOUS) != 0;
            byte b = from == 0 ? 0 : out[from - 1];
            int hold = 0, held = 0;
            for (int i = from; i < to; i++) {
                if (held < bits) {
                    hold |= (data[d++] & 0xFF) << held;
                    held += 8;
                }
                int z = hold & (1 << bits) - 1;
                hold >>>= bits;
                held -= bits;
                b = out[i] = (byte) ((usePrevious ? out[i] : b) + (z >>> 1 ^ -(z & 1)));
            }
        }
    }

    /** small differences of either sign become small positive numbers (0-255; differences wrap around) */
    private static int zigzag(int difference) {
        int d = (byte) difference;
        return (d << 1 ^ d >> 31) & 0xFF;
    }
}

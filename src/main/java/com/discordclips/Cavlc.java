package com.discordclips;

import java.util.Arrays;

/** H.264 bit writer: Exp-Golomb codes and CAVLC residual blocks (ITU-T H.264, 9.1 and 9.2). */
final class Cavlc {

    /** coeff_token code lengths by [nC class][4 * totalCoeff + trailingOnes]; class 3 is a fixed 6-bit code */
    private static final int[][] TOKEN_LEN = {
        {1, 0, 0, 0, 6, 2, 0, 0, 8, 6, 3, 0, 9, 8, 7, 5, 10, 9, 8, 6, 11, 10, 9, 7, 13, 11, 10, 8, 13, 13, 11, 9, 13, 13, 13, 10,
            14, 14, 13, 11, 14, 14, 14, 13, 15, 15, 14, 14, 15, 15, 15, 14, 16, 15, 15, 15, 16, 16, 16, 15, 16, 16, 16, 16, 16, 16, 16, 16},
        {2, 0, 0, 0, 6, 2, 0, 0, 6, 5, 3, 0, 7, 6, 6, 4, 8, 6, 6, 4, 8, 7, 7, 5, 9, 8, 8, 6, 11, 9, 9, 6, 11, 11, 11, 7,
            12, 11, 11, 9, 12, 12, 12, 11, 12, 12, 12, 11, 13, 13, 13, 12, 13, 13, 13, 13, 13, 14, 13, 13, 14, 14, 14, 13, 14, 14, 14, 14},
        {4, 0, 0, 0, 6, 4, 0, 0, 6, 5, 4, 0, 6, 5, 5, 4, 7, 5, 5, 4, 7, 5, 5, 4, 7, 6, 6, 4, 7, 6, 6, 4, 8, 7, 7, 5,
            8, 8, 7, 6, 9, 8, 8, 7, 9, 9, 8, 8, 9, 9, 9, 8, 10, 9, 9, 9, 10, 10, 10, 10, 10, 10, 10, 10, 10, 10, 10, 10},
    };
    private static final int[][] TOKEN_BITS = {
        {1, 0, 0, 0, 5, 1, 0, 0, 7, 4, 1, 0, 7, 6, 5, 3, 7, 6, 5, 3, 7, 6, 5, 4, 15, 6, 5, 4, 11, 14, 5, 4, 8, 10, 13, 4,
            15, 14, 9, 4, 11, 10, 13, 12, 15, 14, 9, 12, 11, 10, 13, 8, 15, 1, 9, 12, 11, 14, 13, 8, 7, 10, 9, 12, 4, 6, 5, 8},
        {3, 0, 0, 0, 11, 2, 0, 0, 7, 7, 3, 0, 7, 10, 9, 5, 7, 6, 5, 4, 4, 6, 5, 6, 7, 6, 5, 8, 15, 6, 5, 4, 11, 14, 13, 4,
            15, 10, 9, 4, 11, 14, 13, 12, 8, 10, 9, 8, 15, 14, 13, 12, 11, 10, 9, 12, 7, 11, 6, 8, 9, 8, 10, 1, 7, 6, 5, 4},
        {15, 0, 0, 0, 15, 14, 0, 0, 11, 15, 13, 0, 8, 12, 14, 12, 15, 10, 11, 11, 11, 8, 9, 10, 9, 14, 13, 9, 8, 10, 9, 8, 15, 14, 13, 13,
            11, 14, 10, 12, 15, 10, 13, 12, 11, 14, 9, 12, 8, 10, 13, 8, 13, 7, 9, 12, 9, 12, 11, 10, 5, 8, 7, 6, 1, 4, 3, 2},
    };
    private static final int[] CHROMA_DC_TOKEN_LEN = {2, 0, 0, 0, 6, 1, 0, 0, 6, 6, 3, 0, 6, 7, 7, 6, 6, 8, 8, 7};
    private static final int[] CHROMA_DC_TOKEN_BITS = {1, 0, 0, 0, 7, 1, 0, 0, 4, 6, 1, 0, 3, 3, 2, 5, 2, 3, 2, 0};
    private static final int[][] ZEROS_LEN = {
        {1, 3, 3, 4, 4, 5, 5, 6, 6, 7, 7, 8, 8, 9, 9, 9}, {3, 3, 3, 3, 3, 4, 4, 4, 4, 5, 5, 6, 6, 6, 6}, {4, 3, 3, 3, 4, 4, 3, 3, 4, 5, 5, 6, 5, 6},
        {5, 3, 4, 4, 3, 3, 3, 4, 3, 4, 5, 5, 5}, {4, 4, 4, 3, 3, 3, 3, 3, 4, 5, 4, 5}, {6, 5, 3, 3, 3, 3, 3, 3, 4, 3, 6}, {6, 5, 3, 3, 3, 2, 3, 4, 3, 6},
        {6, 4, 5, 3, 2, 2, 3, 3, 6}, {6, 6, 4, 2, 2, 3, 2, 5}, {5, 5, 3, 2, 2, 2, 4}, {4, 4, 3, 3, 1, 3}, {4, 4, 2, 1, 3}, {3, 3, 1, 2}, {2, 2, 1}, {1, 1},
    };
    private static final int[][] ZEROS_BITS = {
        {1, 3, 2, 3, 2, 3, 2, 3, 2, 3, 2, 3, 2, 3, 2, 1}, {7, 6, 5, 4, 3, 5, 4, 3, 2, 3, 2, 3, 2, 1, 0}, {5, 7, 6, 5, 4, 3, 4, 3, 2, 3, 2, 1, 1, 0},
        {3, 7, 5, 4, 6, 5, 4, 3, 3, 2, 2, 1, 0}, {5, 4, 3, 7, 6, 5, 4, 3, 2, 1, 1, 0}, {1, 1, 7, 6, 5, 4, 3, 2, 1, 1, 0}, {1, 1, 5, 4, 3, 3, 2, 1, 1, 0},
        {1, 1, 1, 3, 3, 2, 2, 1, 0}, {1, 0, 1, 3, 2, 1, 1, 1}, {1, 0, 1, 3, 2, 1, 1}, {0, 1, 1, 2, 1, 3}, {0, 1, 1, 1, 1}, {0, 1, 1, 1}, {0, 1, 1}, {0, 1},
    };
    private static final int[][] CHROMA_DC_ZEROS_LEN = {{1, 2, 3, 3}, {1, 2, 2}, {1, 1}};
    private static final int[][] CHROMA_DC_ZEROS_BITS = {{1, 1, 1, 0}, {1, 1, 0}, {1, 0}};
    private static final int[][] RUN_LEN = {{1, 1}, {1, 2, 2}, {2, 2, 2, 2}, {2, 2, 2, 3, 3}, {2, 2, 3, 3, 3, 3}, {2, 3, 3, 3, 3, 3, 3}, {3, 3, 3, 3, 3, 3, 3, 4, 5, 6, 7, 8, 9, 10, 11}};
    private static final int[][] RUN_BITS = {{1, 0}, {1, 1, 0}, {3, 2, 1, 0}, {3, 2, 1, 1, 0}, {3, 2, 3, 2, 1, 0}, {3, 0, 1, 3, 2, 5, 4}, {7, 6, 5, 4, 3, 2, 1, 1, 1, 1, 1, 1, 1, 1, 1}};

    private byte[] buf = new byte[1 << 14];
    private int size;
    private long acc;
    private int accBits;

    private final int[] levels = new int[16];
    private final int[] runs = new int[16];

    void bits(int value, int n) {
        acc = acc << n | (value & (1L << n) - 1);
        accBits += n;
        while (accBits >= 8) {
            accBits -= 8;
            if (size == buf.length) buf = Arrays.copyOf(buf, size * 2);
            buf[size++] = (byte) (acc >> accBits);
        }
    }

    int bitCount() {
        return size * 8 + accBits;
    }

    void ue(int v) {
        int len = 32 - Integer.numberOfLeadingZeros(v + 1);
        bits(0, len - 1);
        bits(v + 1, len);
    }

    void se(int v) {
        ue(v > 0 ? 2 * v - 1 : -2 * v);
    }

    /**
     * Writes one residual block.
     *
     * @param c  quantised coefficients in scan order
     * @param nC neighbour context, or -1 for chroma DC
     * @return the number of non-zero coefficients
     */
    int residual(int[] c, int from, int count, int nC) {
        int total = 0, run = 0, trailing = 0;
        boolean ones = true;
        for (int i = from + count - 1; i >= from; i--) {
            if (c[i] == 0) {
                if (total > 0) run++;
                continue;
            }
            if (total > 0) runs[total - 1] = run;
            run = 0;
            levels[total++] = c[i];
            if (ones && trailing < 3 && Math.abs(c[i]) == 1) trailing++;
            else ones = false;
        }
        int token = 4 * total + trailing;
        if (nC < 0) bits(CHROMA_DC_TOKEN_BITS[token], CHROMA_DC_TOKEN_LEN[token]);
        else if (nC >= 8) bits(total == 0 ? 3 : 4 * (total - 1) + trailing, 6);
        else {
            int k = nC < 2 ? 0 : nC < 4 ? 1 : 2;
            bits(TOKEN_BITS[k][token], TOKEN_LEN[k][token]);
        }
        if (total == 0) return 0;

        for (int i = 0; i < trailing; i++) bits(levels[i] < 0 ? 1 : 0, 1);
        int suffix = total > 10 && trailing < 3 ? 1 : 0;
        for (int i = trailing; i < total; i++) {
            int level = levels[i];
            int code = level > 0 ? 2 * level - 2 : -2 * level - 1;
            if (i == trailing && trailing < 3) code -= 2;
            if (suffix == 0 && code < 14) {
                bits(1, code + 1);
            } else if (suffix == 0 && code < 30) {
                bits(1, 15);
                bits(code - 14, 4);
            } else if (suffix > 0 && code < 15 << suffix) {
                bits(1, (code >> suffix) + 1);
                bits(code, suffix);
            } else {
                bits(1, 16);
                bits(code - (suffix == 0 ? 30 : 15 << suffix), 12);
            }
            if (suffix == 0) suffix = 1;
            if (Math.abs(level) > 3 << suffix - 1 && suffix < 6) suffix++;
        }

        // "run" now holds the zeros before the first coefficient
        int zeros = run;
        for (int i = 0; i < total - 1; i++) zeros += runs[i];
        if (total < count) {
            if (nC < 0) bits(CHROMA_DC_ZEROS_BITS[total - 1][zeros], CHROMA_DC_ZEROS_LEN[total - 1][zeros]);
            else bits(ZEROS_BITS[total - 1][zeros], ZEROS_LEN[total - 1][zeros]);
        }
        for (int i = 0; i < total - 1 && zeros > 0; i++) {
            int k = Math.min(zeros, 7) - 1;
            bits(RUN_BITS[k][runs[i]], RUN_LEN[k][runs[i]]);
            zeros -= runs[i];
        }
        return total;
    }

    /** Ends the NAL unit (stop bit) and returns it with its header byte and emulation prevention bytes. */
    byte[] finishNal(int header) {
        bits(1, 1);
        if (accBits > 0) bits(0, 8 - accBits);
        byte[] out = new byte[size + size / 2 + 2];
        int n = 0, zeros = 0;
        out[n++] = (byte) header;
        for (int i = 0; i < size; i++) {
            if (zeros == 2 && (buf[i] & 0xFF) <= 3) {
                out[n++] = 3;
                zeros = 0;
            }
            out[n++] = buf[i];
            zeros = buf[i] == 0 ? zeros + 1 : 0;
        }
        size = 0;
        return Arrays.copyOf(out, n);
    }
}

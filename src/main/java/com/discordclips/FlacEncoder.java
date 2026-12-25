package com.discordclips;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;

/** Compresses 16 bit mono sound without loss. Browsers, phones and Discord play FLAC inside an MP4. */
final class FlacEncoder {

    static final int BLOCK = 4096;
    private static final int MAX_ORDER = 4;
    private static final int PARTITION_ORDER = 4;
    private static final int MAX_RICE = 14;

    private final ByteArrayOutputStream bytes = new ByteArrayOutputStream();
    private long bits;
    private int bitCount;

    private FlacEncoder() {
    }

    /** @return one independent frame for every {@link #BLOCK} samples; only the last may be shorter */
    static List<byte[]> encode(short[] samples) {
        List<byte[]> frames = new ArrayList<>();
        for (int from = 0; from < samples.length; from += BLOCK) {
            frames.add(new FlacEncoder().frame(samples, from, Math.min(BLOCK, samples.length - from), frames.size()));
        }
        return frames;
    }

    static byte[] streamInfo(int sampleRate, int samples) {
        return ByteBuffer.allocate(34).putShort((short) BLOCK).putShort((short) BLOCK).put(new byte[6]) // frame sizes unknown
            .putLong((long) sampleRate << 44 | 15L << 36 | samples).array(); // mono, 16 bit; no checksum
    }

    private byte[] frame(short[] samples, int from, int n, int number) {
        write(0xFFF8, 16);
        write(0x70, 8); // block size follows; sample rate as in the stream info
        write(0x08, 8); // mono, 16 bit
        if (number < 0x80) write(number, 8);
        else write(0xC080 | number >> 6 << 8 | number & 0x3F, 16); // enough for 2048 blocks, or six minutes
        write(n - 1, 16);
        write(crc(8, 0x07), 8);

        int[] residual = new int[n];
        for (int i = 0; i < n; i++) residual[i] = samples[from + i];
        int order = 0;
        long best = size(residual, 0);
        int[] candidate = residual;
        for (int o = 1; o <= MAX_ORDER && o < n; o++) {
            // each order predicts a line through the samples of the order before
            int[] next = candidate.clone();
            for (int i = n - 1; i >= o; i--) next[i] = candidate[i] - candidate[i - 1];
            long size = size(next, o);
            if (size < best) {
                best = size;
                order = o;
                residual = next;
            }
            candidate = next;
        }
        if (best >= 16L * n) {
            write(0x02, 8); // stored as is
            for (int i = 0; i < n; i++) write(samples[from + i] & 0xFFFF, 16);
        } else {
            write(0x08 | order, 7);
            write(0, 1);
            for (int i = 0; i < order; i++) write(samples[from + i] & 0xFFFF, 16);
            residual(residual, order);
        }
        align();
        write(crc(16, 0x8005), 16);
        return bytes.toByteArray();
    }

    private static int partitionOrder(int n) {
        return n == BLOCK ? PARTITION_ORDER : 0;
    }

    private void residual(int[] r, int order) {
        int po = partitionOrder(r.length), size = r.length >> po;
        write(0, 2);
        write(po, 4);
        for (int p = 0; p < 1 << po; p++) {
            int start = p == 0 ? order : p * size, end = (p + 1) * size, k = rice(r, start, end);
            write(k, 4);
            for (int i = start; i < end; i++) {
                int v = r[i] << 1 ^ r[i] >> 31, q = v >>> k;
                for (; q >= 32; q -= 32) write(0, 32);
                write(1, q + 1);
                write(v & (1 << k) - 1, k);
            }
        }
    }

    /** @return estimated bits for these residuals */
    private static long size(int[] r, int order) {
        int po = partitionOrder(r.length), size = r.length >> po;
        long bits = 16L * order + 6;
        for (int p = 0; p < 1 << po; p++) {
            int start = p == 0 ? order : p * size, end = (p + 1) * size;
            bits += 4 + riceBits(r, start, end, rice(r, start, end));
        }
        return bits;
    }

    private static int rice(int[] r, int start, int end) {
        int k = 0;
        long best = Long.MAX_VALUE;
        for (int i = 0; i <= MAX_RICE; i++) {
            long bits = riceBits(r, start, end, i);
            if (bits < best) {
                best = bits;
                k = i;
            }
        }
        return k;
    }

    private static long riceBits(int[] r, int start, int end, int k) {
        long bits = (long) (end - start) * (k + 1);
        for (int i = start; i < end; i++) bits += (r[i] << 1 ^ r[i] >> 31) >>> k;
        return bits;
    }

    private void write(int value, int count) {
        bits = bits << count | value & 0xFFFFFFFFL;
        bitCount += count;
        while (bitCount >= 8) {
            bitCount -= 8;
            bytes.write((int) (bits >> bitCount));
        }
    }

    private void align() {
        if (bitCount > 0) write(0, 8 - bitCount);
    }

    private int crc(int width, int polynomial) {
        int crc = 0, top = 1 << width - 1;
        for (byte b : bytes.toByteArray()) {
            crc ^= (b & 0xFF) << width - 8;
            for (int i = 0; i < 8; i++) crc = (crc & top) != 0 ? crc << 1 ^ polynomial : crc << 1;
        }
        return crc & (1 << width) - 1;
    }
}

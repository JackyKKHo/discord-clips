package com.discordclips;

import org.junit.Test;

import java.io.ByteArrayInputStream;
import java.util.List;
import java.util.Random;

import static org.junit.Assert.*;

public class FlacEncoderTest {

    static short[] noise(int n, int amplitude) {
        Random random = new Random(n);
        short[] out = new short[n];
        for (int i = 0; i < n; i++) out[i] = (short) ((random.nextDouble() * 2 - 1) * Math.min(32767, amplitude));
        return out;
    }

    private static short[] sine(int n) {
        short[] out = new short[n];
        for (int i = 0; i < n; i++) out[i] = (short) (Math.sin(i * 0.05) * 20_000);
        return out;
    }

    private static int check(short[] samples) {
        List<byte[]> frames = FlacEncoder.encode(samples);
        assertEquals((samples.length + FlacEncoder.BLOCK - 1) / FlacEncoder.BLOCK, frames.size());
        int at = 0, size = 0;
        for (int i = 0; i < frames.size(); i++) {
            short[] block = new Decoder(frames.get(i)).frame(i);
            for (short s : block) assertEquals("sample " + at, samples[at++], s);
            size += frames.get(i).length;
        }
        assertEquals(samples.length, at);
        return size;
    }

    @Test
    public void nothingIsLost() {
        short[] extremes = new short[5000];
        for (int i = 0; i < extremes.length; i++) extremes[i] = i % 2 == 0 ? Short.MIN_VALUE : Short.MAX_VALUE;
        check(extremes);
        for (int n : new int[] {0, 1, 2, 3, 4, 5, 100, 4095, 4096, 4097, 8192, 600_000}) check(noise(n, 5_000));
        check(noise(20_000, 40_000));
    }

    @Test
    public void quietAndSmoothSoundIsSmall() {
        assertTrue(check(new short[100_000]) < 100_000 / 7);
        assertTrue(check(sine(100_000)) < 100_000);
        assertTrue("noise can't get smaller, but not much larger either", check(noise(100_000, 40_000)) < 201_000);
    }

    /** Just enough of a FLAC decoder, written from the specification. */
    private static final class Decoder {
        private final ByteArrayInputStream in;
        private int bits, count;

        private Decoder(byte[] frame) {
            in = new ByteArrayInputStream(frame);
            int crc = 0;
            for (byte b : frame) {
                crc ^= (b & 0xFF) << 8;
                for (int i = 0; i < 8; i++) crc = (crc & 0x8000) != 0 ? (crc << 1 ^ 0x8005) & 0xFFFF : crc << 1;
            }
            assertEquals("frame checksum", 0, crc);
        }

        private int read(int n) {
            int v = 0;
            for (int i = 0; i < n; i++) {
                if (count == 0) {
                    bits = in.read();
                    assertTrue("ended early", bits >= 0);
                    count = 8;
                }
                v = v << 1 | bits >> --count & 1;
            }
            return v;
        }

        private short[] frame(int number) {
            assertEquals(0xFFF8, read(16));
            assertEquals(0x7008, read(16));
            int got = read(8);
            if (got >= 0x80) got = (got & 0x1F) << 6 | read(8) & 0x3F;
            assertEquals(number, got);
            int n = read(16) + 1;
            read(8);
            int type = read(8) >> 1;
            int[] out = new int[n];
            if (type == 1) {
                for (int i = 0; i < n; i++) out[i] = (short) read(16);
            } else {
                int order = type - 8;
                assertTrue("type " + type, order >= 0 && order <= 4);
                for (int i = 0; i < order; i++) out[i] = (short) read(16);
                assertEquals(0, read(2));
                int parts = 1 << read(4), i = order;
                for (int p = 0; p < parts; p++) {
                    int k = read(4);
                    for (; i < (p + 1) * (n / parts); i++) {
                        int q = 0;
                        while (read(1) == 0) q++;
                        int v = q << k | read(k);
                        int[][] predictors = {{}, {1}, {2, -1}, {3, -3, 1}, {4, -6, 4, -1}};
                        out[i] = v >>> 1 ^ -(v & 1);
                        for (int c = 0; c < order; c++) out[i] += predictors[order][c] * out[i - 1 - c];
                    }
                }
            }
            read(count);
            read(16);
            assertEquals("nothing left over", -1, in.read());
            short[] result = new short[n];
            for (int i = 0; i < n; i++) result[i] = (short) out[i];
            return result;
        }
    }
}

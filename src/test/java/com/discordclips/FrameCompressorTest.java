package com.discordclips;

import org.junit.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;

import static org.junit.Assert.*;

public class FrameCompressorTest {

    @Test
    public void everySceneComesBackExactly() {
        for (int kind = 0; kind < TestFrames.SCENES; kind++) {
            for (int[] s : new int[][] {{2, 2}, {34, 18}, {130, 98}}) {
                List<int[]> pixels = TestFrames.pixels(kind, s[0], s[1], 65); // more than two key frames
                FrameCompressor c = new FrameCompressor();
                List<ClipFrame> frames = new ArrayList<>();
                for (int[] p : pixels) frames.add(c.compress(p, s[0], s[1], frames.size()));
                FrameReader reader = new FrameReader();
                for (int i = 0; i < frames.size(); i++) {
                    // a frame compressed on its own is the reference
                    byte[] expected = new FrameReader().read(new FrameCompressor().compress(pixels.get(i), s[0], s[1], 0));
                    assertArrayEquals("scene " + kind + " frame " + i, expected, reader.read(frames.get(i)));
                    assertEquals(i % FrameCompressor.KEY_INTERVAL == 0, frames.get(i).isKey());
                }
            }
        }
    }

    @Test
    public void everyDifferenceSurvivesPacking() {
        byte[] a = new byte[96], b = new byte[96];
        Random rnd = new Random(5);
        int[] first = new int[64], second = new int[64];
        for (int round = 0; round < 2_000; round++) {
            for (int i = 0; i < 64; i++) {
                first[i] = rnd.nextInt() >>> rnd.nextInt(24);
                second[i] = rnd.nextBoolean() ? first[i] : rnd.nextInt();
            }
            FrameCompressor c = new FrameCompressor();
            ClipFrame f1 = c.compress(first, 8, 8, 0), f2 = c.compress(second, 8, 8, 1);
            a = new FrameReader().read(new FrameCompressor().compress(second, 8, 8, 0)).clone();
            b = new FrameReader().read(f2);
            assertArrayEquals(a, b);
            assertSame(f1, f2.getPrevious());
        }
    }

    @Test
    public void readsFromTheMiddleAndOutOfOrder() {
        List<ClipFrame> frames = TestFrames.scene(1, 34, 18, 50);
        for (int start : new int[] {0, 7, 14, 15, 45}) {
            FrameReader reader = new FrameReader();
            for (int i : new int[] {start, start + 1, 3, 49}) {
                assertArrayEquals(new FrameReader().read(frames.get(i)), reader.read(frames.get(i)));
            }
        }
    }

    @Test
    public void stillPicturesTakeAlmostNoMemory() {
        int[] p = TestFrames.pixels(1, 640, 360, 1).get(0);
        FrameCompressor c = new FrameCompressor();
        int key = c.compress(p, 640, 360, 0).getData().length;
        assertTrue(key <= ClipFrame.rawSize(640, 360) * 17 / 16 + 1);
        assertEquals(ClipFrame.rawSize(640, 360) / 16, c.compress(p, 640, 360, 1).getData().length);
    }

    @Test
    public void afterAResetNothingRefersToEarlierFrames() {
        List<int[]> p = TestFrames.pixels(0, 34, 18, 2);
        FrameCompressor c = new FrameCompressor();
        c.compress(p.get(0), 34, 18, 0);
        c.reset();
        ClipFrame f = c.compress(p.get(1), 34, 18, 1);
        assertTrue(f.isKey());
        assertArrayEquals(new FrameReader().read(new FrameCompressor().compress(p.get(1), 34, 18, 0)), new FrameReader().read(f));
    }
}

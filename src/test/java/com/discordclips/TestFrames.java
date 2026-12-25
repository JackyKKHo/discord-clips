package com.discordclips;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;

final class TestFrames {

    static final int SCENES = 5;

    private TestFrames() {
    }

    /** kind 0: static with a moving square, 1: camera pan over texture, 2: pure noise, 3: hard cuts, 4: flat extremes */
    static List<int[]> pixels(int kind, int w, int h, int n) {
        Random rnd = new Random(kind * 31L + w);
        int tw = w + 400, th = h + 200;
        int[] texture = new int[tw * th];
        for (int i = 0; i < texture.length; i++) {
            int x = i % tw, y = i / tw;
            texture[i] = (x * 5 & 0xFF) << 16 | (y * 3 + x & 0xFF) << 8 | ((x / 9 + y / 7) % 2 * 200);
        }
        List<int[]> out = new ArrayList<>();
        for (int f = 0; f < n; f++) {
            int[] c = new int[w * h];
            for (int y = 0; y < h; y++) {
                for (int x = 0; x < w; x++) {
                    int p;
                    if (kind == 0) p = x >= f * 3 && x < f * 3 + 12 && y > 5 && y < 20 ? 0xFF2010 : texture[y * tw + x];
                    else if (kind == 1) p = texture[(y + f * 3) * tw + x + f * 7];
                    else if (kind == 2) p = rnd.nextInt();
                    else if (kind == 3) p = f % 3 == 0 ? texture[y * tw + x] : texture[(y + 100) * tw + (w - x)];
                    else p = (f + x / 8 + y / 8) % 2 == 0 ? 0xFFFFFF : 0;
                    c[y * w + x] = p;
                }
            }
            out.add(c);
        }
        return out;
    }

    static List<ClipFrame> scene(int kind, int w, int h, int n) {
        FrameCompressor c = new FrameCompressor();
        List<ClipFrame> out = new ArrayList<>();
        for (int[] rgb : pixels(kind, w, h, n)) out.add(c.compress(rgb, w, h, Math.round(out.size() * 1000.0 / 30)));
        return out;
    }

    static ClipFrame solid(int w, int h, int rgb, long t) {
        int[] px = new int[w * h];
        java.util.Arrays.fill(px, rgb);
        return new FrameCompressor().compress(px, w, h, t);
    }

    static ClipFrame at(ClipFrame f, long t) {
        return new ClipFrame(f.getWidth(), f.getHeight(), f.getData(), f.getPrevious(), t);
    }

    /** the pixel as a video player shows it */
    static int rgb(ClipFrame f, int x, int y) {
        byte[] p = new FrameReader().read(f);
        int luma = f.getWidth() * f.getHeight(), c = luma + y / 2 * (f.getWidth() / 2) + x / 2;
        double l = 255.0 / 219 * ((p[y * f.getWidth() + x] & 0xFF) - 16);
        double u = 255.0 / 224 * ((p[c] & 0xFF) - 128), v = 255.0 / 224 * ((p[c + luma / 4] & 0xFF) - 128);
        return clamp(l + 1.5748 * v) << 16 | clamp(l - 0.1873 * u - 0.4681 * v) << 8 | clamp(l + 1.8556 * u);
    }

    private static int clamp(double v) {
        return (int) Math.max(0, Math.min(255, Math.round(v)));
    }
}

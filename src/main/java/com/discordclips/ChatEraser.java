package com.discordclips;

import java.awt.Rectangle;
import java.util.Arrays;
import java.util.List;

/**
 * Replaces areas of a picture with a soft blend of what surrounds them. Nothing inside the areas is ever read into
 * the result, so unlike with a blur, hidden text can't be recovered.
 * <p>
 * Works on ever smaller copies ("pull-push"): each is averaged from the known pixels of the one before, until
 * nothing is unknown, and then the gaps are filled from the smaller copy on the way back.
 */
class ChatEraser {

    /** how far around the areas to look for colours */
    private static final int MARGIN = 48;
    /** fraction bits per colour, so that slow gradients have no visible steps */
    private static final int BITS = 4;

    /** red, green and blue of every size, reused for every picture; red is -1 where unknown */
    private int[][][] levels = new int[0][][];

    /** @param areas in pixels of the picture; may reach outside it */
    void erase(int[] rgb, int width, int height, List<Rectangle> areas) {
        Rectangle picture = new Rectangle(width, height), region = null;
        for (Rectangle a : areas) {
            Rectangle visible = a.intersection(picture);
            if (!visible.isEmpty()) region = region == null ? visible : region.union(visible);
        }
        if (region == null) return;
        region.grow(MARGIN, MARGIN);
        region = region.intersection(picture);

        int w = region.width, h = region.height, count = 1;
        for (int size = Math.max(w, h); size > 1; size = (size + 1) / 2) count++;
        if (levels.length < count) levels = Arrays.copyOf(levels, count);

        int[][] full = level(0, w * h);
        for (int y = 0; y < h; y++) {
            for (int x = 0, i = y * w, p = (region.y + y) * width + region.x; x < w; x++, i++, p++) {
                full[0][i] = (rgb[p] >> 16 & 0xFF) << BITS;
                full[1][i] = (rgb[p] >> 8 & 0xFF) << BITS;
                full[2][i] = (rgb[p] & 0xFF) << BITS;
            }
        }
        for (Rectangle a : areas) {
            Rectangle r = a.intersection(region);
            for (int y = r.y; y < r.y + r.height; y++) {
                int from = (y - region.y) * w + r.x - region.x;
                if (r.width > 0) Arrays.fill(full[0], from, from + r.width, -1);
            }
        }
        fill(0, w, h);

        for (Rectangle a : areas) {
            Rectangle r = a.intersection(region);
            for (int y = r.y; y < r.y + r.height; y++) {
                for (int x = r.x; x < r.x + r.width; x++) {
                    int i = (y - region.y) * w + x - region.x;
                    rgb[y * width + x] = full[0][i] >> BITS << 16 | full[1][i] >> BITS << 8 | full[2][i] >> BITS;
                }
            }
        }
    }

    private int[][] level(int n, int size) {
        if (levels[n] == null || levels[n][0].length < size) levels[n] = new int[3][size];
        return levels[n];
    }

    /** Fills the unknown pixels of a level. */
    private void fill(int n, int w, int h) {
        int[][] big = levels[n];
        if (w == 1 && h == 1) {
            if (big[0][0] < 0) big[0][0] = big[1][0] = big[2][0] = 0; // nothing to go by
            return;
        }
        int sw = (w + 1) / 2, sh = (h + 1) / 2;
        int[][] small = level(n + 1, sw * sh);
        for (int y = 0; y < sh; y++) {
            for (int x = 0; x < sw; x++) {
                int r = 0, g = 0, b = 0, known = 0;
                for (int by = y * 2; by < Math.min(h, y * 2 + 2); by++) {
                    for (int bx = x * 2; bx < Math.min(w, x * 2 + 2); bx++) {
                        int i = by * w + bx;
                        if (big[0][i] < 0) continue;
                        r += big[0][i];
                        g += big[1][i];
                        b += big[2][i];
                        known++;
                    }
                }
                int i = y * sw + x;
                small[0][i] = known == 0 ? -1 : r / known;
                small[1][i] = known == 0 ? 0 : g / known;
                small[2][i] = known == 0 ? 0 : b / known;
            }
        }
        fill(n + 1, sw, sh);

        for (int y = 0; y < h; y++) {
            // the nearest small pixel counts 3/4 and the one on the other side 1/4, in both directions
            int near = y / 2 * sw, far = Math.max(0, Math.min(sh - 1, y / 2 + (y % 2 * 2 - 1))) * sw;
            for (int x = 0; x < w; x++) {
                int i = y * w + x;
                if (big[0][i] >= 0) continue;
                int nx = x / 2, fx = Math.max(0, Math.min(sw - 1, nx + (x % 2 * 2 - 1)));
                for (int c = 0; c < 3; c++) {
                    int[] s = small[c];
                    big[c][i] = (9 * s[near + nx] + 3 * s[near + fx] + 3 * s[far + nx] + s[far + fx] + 8) >> 4;
                }
            }
        }
    }
}

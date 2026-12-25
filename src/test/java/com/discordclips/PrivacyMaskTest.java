package com.discordclips;

import org.junit.Test;

import java.awt.Color;
import java.awt.Dimension;
import java.awt.Graphics2D;
import java.awt.Rectangle;
import java.awt.image.BufferedImage;
import java.util.List;

import static org.junit.Assert.*;

/**
 * {@link FrameRecorder#toFrame} masking. The "secret" (chat text) is painted pure red inside the widget
 * bounds on a white game; after downscaling + masking, no output pixel may carry any red tint, every
 * output pixel fully inside the mask must be black, and pixels well away from it must be untouched.
 */
public class PrivacyMaskTest {

    private static final int SECRET = 0xFF0000;

    /** draws a {@code frameW x frameH} frame of a {@code game} sized client; secret rects are in game coords */
    private static BufferedImage frame(int frameW, int frameH, Dimension game, Rectangle... secrets) {
        BufferedImage img = new BufferedImage(frameW, frameH, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = img.createGraphics();
        g.setColor(Color.WHITE);
        g.fillRect(0, 0, frameW, frameH);
        g.setColor(new Color(SECRET));
        double sx = (double) frameW / game.width, sy = (double) frameH / game.height;
        for (Rectangle r : secrets) {
            int x0 = (int) Math.floor(r.x * sx), y0 = (int) Math.floor(r.y * sy);
            int x1 = (int) Math.ceil((r.x + r.width) * sx), y1 = (int) Math.ceil((r.y + r.height) * sy);
            g.fillRect(x0, y0, x1 - x0, y1 - y0);
        }
        g.dispose();
        return img;
    }

    private static int rgb(BufferedImage f, int x, int y) {
        return f.getRGB(x, y) & 0xFFFFFF;
    }

    /**
     * @param outScale output px per game px, per axis
     */
    private static void assertMasked(BufferedImage f, double outScaleX, double outScaleY, Rectangle... masks) {
        int w = f.getWidth(), h = f.getHeight();
        for (int y = 0; y < h; y++) {
            for (int x = 0; x < w; x++) {
                int c = rgb(f, x, y);
                int r = c >> 16 & 0xFF, g = c >> 8 & 0xFF, b = c & 0xFF;
                // white/black/grey mixes have r == g == b; any red tint means chat leaked
                assertTrue(String.format("secret leaked at (%d,%d): %06X", x, y, c), r - Math.min(g, b) <= 8);

                boolean inside = false, near = false;
                for (Rectangle m : masks) {
                    double gx0 = m.x * outScaleX, gy0 = m.y * outScaleY;
                    double gx1 = (m.x + m.width) * outScaleX, gy1 = (m.y + m.height) * outScaleY;
                    if (x >= gx0 && x + 1 <= gx1 && y >= gy0 && y + 1 <= gy1) inside = true;
                    if (x >= gx0 - 4 && x <= gx1 + 3 && y >= gy0 - 4 && y <= gy1 + 3) near = true;
                }
                if (inside) assertEquals(String.format("(%d,%d) inside the mask is not black: %06X", x, y, c), 0, c);
                else if (!near) assertEquals(String.format("(%d,%d) far from the mask was altered: %06X", x, y, c), 0xFFFFFF, c);
            }
        }
    }

    @Test
    public void fixedModeDownscaled() {
        // fixed mode 765x503, recorded at 560 wide: non-integer scale 0.732
        Dimension game = new Dimension(765, 503);
        Rectangle chat = new Rectangle(7, 345, 506, 130);
        BufferedImage f = scale(frame(765, 503, game, chat), List.of(chat), game, 560);
        assertEquals(560, f.getWidth());
        double s = 560.0 / 765;
        assertMasked(f, s, (double) f.getHeight() / 503, chat);
    }

    @Test
    public void fixedModeNotDownscaled() {
        Dimension game = new Dimension(765, 503);
        Rectangle chat = new Rectangle(7, 345, 506, 130);
        BufferedImage f = scale(frame(765, 503, game, chat), List.of(chat), game, 1280);
        assertEquals(764, f.getWidth());
        assertMasked(f, 1, 1, chat);
    }

    @Test
    public void resizableModeWithChatAndPrivateMessages() {
        Dimension game = new Dimension(1600, 900);
        Rectangle chat = new Rectangle(0, 758, 519, 142);
        Rectangle pms = new Rectangle(5, 600, 400, 120);
        BufferedImage f = scale(frame(1600, 900, game, chat, pms), List.of(chat, pms), game, 560);
        assertEquals(560, f.getWidth());
        assertEquals(314, f.getHeight());
        assertMasked(f, 560.0 / 1600, 315.0 / 900, chat, pms);
    }

    @Test
    public void stretchedNonUniform() {
        // game 765x503 stretched to 1920x1080 (fx 2.51, fy 2.15), then downscaled to 560
        Dimension game = new Dimension(765, 503);
        Rectangle chat = new Rectangle(7, 345, 506, 130);
        BufferedImage f = scale(frame(1920, 1080, game, chat), List.of(chat), game, 560);
        assertEquals(560, f.getWidth());
        assertMasked(f, 560.0 / 765, (double) f.getHeight() / 503, chat);
    }

    @Test
    public void stretchedUpscaledButNotDownscaled() {
        // stretched to 1000x700 but recorded at max 1280 (no downscale): mask scales by the stretch only
        Dimension game = new Dimension(800, 600);
        Rectangle pms = new Rectangle(13, 411, 333, 77);
        BufferedImage f = scale(frame(1000, 700, game, pms), List.of(pms), game, 1280);
        assertEquals(1000, f.getWidth());
        assertMasked(f, 1000.0 / 800, 700.0 / 600, pms);
    }

    @Test
    public void maskPartlyOutsideTheFrameIsClamped() {
        Dimension game = new Dimension(765, 503);
        Rectangle[] edges = {
            new Rectangle(-30, 400, 200, 200),  // off left and bottom
            new Rectangle(700, -20, 100, 60),   // off right and top
        };
        BufferedImage f = scale(frame(765, 503, game, edges), List.of(edges), game, 560);
        assertMasked(f, 560.0 / 765, (double) f.getHeight() / 503, edges);
        // the extreme corners covered by the masks are black
        assertEquals(0, rgb(f, 0, f.getHeight() - 1));
        assertEquals(0, rgb(f, f.getWidth() - 1, 0));
    }

    @Test
    public void maskEntirelyOutsideTheFrameIsHarmless() {
        Dimension game = new Dimension(765, 503);
        Rectangle away = new Rectangle(2000, 2000, 50, 50);
        BufferedImage f = scale(frame(765, 503, game), List.of(away), game, 560);
        for (int y = 0; y < f.getHeight(); y++) for (int x = 0; x < f.getWidth(); x++) assertEquals(0xFFFFFF, rgb(f, x, y));
    }

    @Test
    public void oneGamePixelMaskStillHidesItsPixel() {
        // a 1x1 game-pixel secret at a 0.37 scale must still be blacked out (no sub-pixel bleed)
        Dimension game = new Dimension(1513, 851);
        Rectangle dot = new Rectangle(777, 431, 1, 1);
        BufferedImage f = scale(frame(1513, 851, game, dot), List.of(dot), game, 560);
        assertMasked(f, 560.0 / 1513, (double) f.getHeight() / 851, dot);
    }

    @Test
    public void noGameDimensionsAssumesUnstretched() {
        Dimension game = new Dimension(765, 503);
        Rectangle chat = new Rectangle(7, 345, 506, 130);
        BufferedImage f = scale(frame(765, 503, game, chat), List.of(chat), null, 560);
        assertMasked(f, 560.0 / 765, (double) f.getHeight() / 503, chat);
    }

    @Test
    public void zeroSizedGameDimensionsDoNotDivideByZero() {
        Dimension game = new Dimension(765, 503);
        Rectangle chat = new Rectangle(7, 345, 506, 130);
        BufferedImage f = scale(frame(765, 503, game, chat), List.of(chat), new Dimension(0, 0), 560);
        assertMasked(f, 560.0 / 765, (double) f.getHeight() / 503, chat);
    }

    @Test
    public void tinyAndOddSourceFrames() {
        Dimension game = new Dimension(3, 1);
        Rectangle all = new Rectangle(0, 0, 3, 1);
        BufferedImage f = scale(frame(3, 1, game, all), List.of(all), game, 560);
        assertEquals(2, f.getWidth());
        for (int y = 0; y < f.getHeight(); y++) for (int x = 0; x < f.getWidth(); x++) assertEquals(0, rgb(f, x, y));

        // very wide source downscaled hard: height must not collapse to 0
        BufferedImage thin = scale(new BufferedImage(5000, 2, BufferedImage.TYPE_INT_RGB), List.of(), null, 160);
        assertEquals(160, thin.getWidth());
        assertEquals(2, thin.getHeight());
    }

    private static BufferedImage scale(BufferedImage src, List<Rectangle> masks, Dimension game, int maxWidth) {
        return new FrameRecorder.Session().scale(src, masks, game, maxWidth);
    }

    @Test
    public void nothingOfTheFrameBeforeShowsThrough() {
        FrameRecorder.Session s = new FrameRecorder.Session();
        Dimension game = new Dimension(64, 64);
        s.scale(frame(64, 64, game, new Rectangle(0, 0, 64, 64)), List.of(), game, 640);
        BufferedImage clear = new BufferedImage(64, 64, BufferedImage.TYPE_INT_ARGB);
        assertEquals(0, rgb(s.scale(clear, List.of(), game, 640), 32, 32));
    }
}

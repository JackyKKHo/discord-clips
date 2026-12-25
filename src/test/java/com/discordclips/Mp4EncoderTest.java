package com.discordclips;

import org.junit.Assume;
import org.junit.Test;

import java.io.File;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;

import static com.discordclips.TestFrames.at;
import static com.discordclips.TestFrames.scene;
import static org.junit.Assert.*;

public class Mp4EncoderTest {

    private static final int MAX = 8_000_000;

    private static int find(byte[] data, String type) {
        byte[] t = type.getBytes(StandardCharsets.US_ASCII);
        for (int i = 4; i + 4 <= data.length; i++) {
            if (data[i] == t[0] && data[i + 1] == t[1] && data[i + 2] == t[2] && data[i + 3] == t[3]) return i + 4;
        }
        throw new AssertionError("no " + type + " box");
    }

    @Test
    public void indexPointsAtEverySample() {
        byte[] mp4 = Mp4Encoder.encode(scene(0, 96, 64, 12), MAX, new short[0], () -> false);
        assertNotNull(mp4);
        ByteBuffer b = ByteBuffer.wrap(mp4);
        int pos = 0;
        List<String> top = new ArrayList<>();
        while (pos < mp4.length) {
            top.add(new String(mp4, pos + 4, 4, StandardCharsets.US_ASCII));
            pos += b.getInt(pos);
        }
        assertEquals(mp4.length, pos);
        assertEquals("the index must come before the video", List.of("ftyp", "moov", "mdat"), top);
        int stsz = find(mp4, "stsz"), n = b.getInt(stsz + 8), at = b.getInt(find(mp4, "stco") + 8);
        assertEquals(12, n);
        for (int i = 0; i < n; i++) {
            int size = b.getInt(stsz + 12 + 4 * i);
            assertEquals(size - 4, b.getInt(at));
            assertEquals("NAL type of sample " + i, i == 0 ? 0x65 : 0x61, mp4[at + 4]);
            at += size;
        }
        assertEquals(mp4.length, at);
    }

    @Test
    public void keepsRealTimingAcrossAPause() {
        List<ClipFrame> frames = new ArrayList<>(scene(0, 32, 32, 3));
        ClipFrame last = frames.get(2);
        frames.set(2, at(last, 2_000));
        byte[] mp4 = Mp4Encoder.encode(frames, MAX, new short[0], () -> false);
        ByteBuffer b = ByteBuffer.wrap(mp4);
        int stts = find(mp4, "stts");
        assertEquals(33, b.getInt(stts + 12));
        assertEquals(1_967, b.getInt(stts + 20));
    }

    @Test
    public void respectsTheSizeLimit() {
        List<ClipFrame> noise = scene(2, 160, 96, 10);
        int best = Mp4Encoder.encode(noise, MAX, new short[0], () -> false).length;
        byte[] smaller = Mp4Encoder.encode(noise, best - 1, new short[0], () -> false);
        assertNotNull(smaller);
        assertTrue(smaller.length < best);
        assertNull(Mp4Encoder.encode(noise, 1_000, new short[0], () -> false));
        assertNull(Mp4Encoder.encode(noise.subList(0, 1), MAX, new short[0], () -> false));
    }

    @Test
    public void soundNeverCostsTheVideo() {
        List<ClipFrame> frames = scene(0, 96, 64, 50);
        int silent = Mp4Encoder.encode(frames, MAX, new short[0], 34, () -> false).length;
        byte[] mp4 = Mp4Encoder.encode(frames, silent, FlacEncoderTest.noise(100_000, 40_000), () -> false);
        assertNotNull(mp4);
        assertFalse(new String(mp4, java.nio.charset.StandardCharsets.ISO_8859_1).contains("dfLa"));
    }

    @Test
    public void soundEndsWithTheVideo() {
        List<ClipFrame> frames = scene(0, 96, 64, 5);
        long ms = frames.get(4).getTimestamp() - frames.get(0).getTimestamp();
        int samples = (int) ((ms + ms / 4) * SoundEffect.SAMPLE_RATE / 1000);
        assertArrayEquals(Mp4Encoder.encode(frames, MAX, new short[samples], () -> false), Mp4Encoder.encode(frames, MAX, new short[samples * 5], () -> false));
    }

    @Test
    public void stopsWhenCancelled() {
        int[] asked = {0};
        assertNull(Mp4Encoder.encode(scene(0, 96, 64, 50), MAX, new short[0], () -> ++asked[0] > 5));
        assertTrue("asked " + asked[0], asked[0] < 10);
    }

    @Test
    public void unchangedFramesCostAlmostNothing() {
        ClipFrame f = scene(1, 320, 200, 1).get(0);
        List<ClipFrame> still = new ArrayList<>();
        for (int i = 0; i < 30; i++) still.add(at(f, i * 33L));
        int one = Mp4Encoder.encode(still.subList(0, 2), MAX, new short[0], () -> false).length;
        assertTrue(Mp4Encoder.encode(still, MAX, new short[0], () -> false).length - one < 6_000);
    }

    @Test
    public void oversizedMacroblocksForceALowerQuality() {
        List<ClipFrame> noise = new ArrayList<>();
        Random rnd = new Random(1);
        byte[] raw = new byte[ClipFrame.rawSize(160, 96)];
        for (int i = 0; i < 3; i++) {
            rnd.nextBytes(raw);
            // 8 bits per byte, as differences to the byte before
            byte[] data = new byte[raw.length / 16 * 17];
            for (int n = 0, d = 0; n < raw.length; n++) {
                if (n % 16 == 0) data[d++] = 8;
                data[d++] = raw[n];
            }
            noise.add(new ClipFrame(160, 96, data, null, i * 33L));
        }
        assertNull("noise at this quality breaks the 3200 bit limit", Mp4Encoder.encode(noise, MAX, new short[0], 12, () -> false));
        assertNotNull(Mp4Encoder.encode(noise, MAX, new short[0], () -> false));
    }

    @Test
    public void levelFollowsSizeSpeedAndBitrate() {
        assertEquals(30, level(640, 360, 33, 1_000));
        assertEquals(31, level(640, 360, 20, 1_000)); // 46,000 macroblocks/s
        assertEquals(41, level(640, 360, 33, 100_000)); // 25 Mbit/s
        assertEquals(42, level(1280, 720, 11, 1_000));
        assertEquals(51, level(1280, 720, 1, 1_000)); // spread out to 6 ms
    }

    private static int level(int w, int h, int interval, int bytes) {
        ClipFrame f = TestFrames.solid(w, h, 0, 0);
        List<ClipFrame> frames = new ArrayList<>();
        List<byte[]> samples = new ArrayList<>();
        for (int i = 0; i < 60; i++) {
            frames.add(at(f, (long) i * interval));
            samples.add(new byte[bytes]);
        }
        return Mp4Encoder.level(frames, samples);
    }

    /** Opt-in: FFMPEG=path. A real decoder must reproduce the encoder's own reconstruction bit for bit. */
    @Test
    public void realDecoderAgreesExactly() throws Exception {
        Assume.assumeTrue(System.getenv("FFMPEG") != null);
        int[][] sizes = {{16, 16}, {34, 18}, {130, 98}, {354, 210}};
        for (int kind = 0; kind < 5; kind++) {
            for (int[] s : sizes) {
                for (int qp : new int[] {12, 17, 21, 26, 34, 47}) {
                    int n = s[0] == 16 ? 262 : 9; // the small one also wraps frame_num
                    check(scene(kind, s[0], s[1], kind == 1 ? Math.min(n, 50) : n), qp, "kind " + kind + " " + s[0] + "x" + s[1] + " qp " + qp);
                }
            }
        }
    }

    private static void check(List<ClipFrame> frames, int qp, String name) throws Exception {
        Path f = Files.createTempFile("clip-test", ".mp4");
        try {
            short[] sound = frames.size() > 9 ? new short[0] : FlacEncoderTest.noise(100 + 1000 * qp, qp * 500);
            byte[] mp4 = Mp4Encoder.encode(frames, Integer.MAX_VALUE, sound, qp, () -> false);
            if (mp4 == null) {
                assertTrue(name + " should have fitted the macroblock limit", qp < 26);
                return;
            }
            Files.write(f, mp4);
            Process p = new ProcessBuilder(System.getenv("FFMPEG"), "-v", "error", "-xerror", "-threads", "1", "-i", f.toString(), "-fps_mode", "passthrough", "-f", "rawvideo", "-pix_fmt", "yuv420p", "-")
                .redirectError(new File("build/ffmpeg-err.txt")).start();
            byte[] got = p.getInputStream().readAllBytes();
            assertEquals(name, 0, p.waitFor());
            int fw = frames.get(0).getWidth(), fh = frames.get(0).getHeight();
            H264Encoder e = new H264Encoder(fw, fh, qp);
            FrameReader reader = new FrameReader();
            int o = 0;
            for (int i = 0; i < frames.size(); i++) {
                e.encode(reader.read(frames.get(i)));
                for (int c = 0; c < 3; c++) {
                    int w = c == 0 ? fw : fw / 2, h = c == 0 ? fh : fh / 2, stride = e.planeStrides()[c == 0 ? 0 : 1];
                    for (int y = 0; y < h; y++) {
                        for (int x = 0; x < w; x++, o++) {
                            if (o >= got.length || got[o] != e.reconstructed()[c][y * stride + x]) fail(name + ": frame " + i + " plane " + c + " at " + x + "," + y);
                        }
                    }
                }
            }
            assertEquals(name, got.length, o);
            if (sound.length == 0) return;
            p = new ProcessBuilder(System.getenv("FFMPEG"), "-v", "error", "-xerror", "-i", f.toString(), "-vn", "-f", "s16be", "-")
                .redirectError(new File("build/ffmpeg-err.txt")).start();
            got = p.getInputStream().readAllBytes();
            assertEquals(name, 0, p.waitFor());
            short[] heard = new short[got.length / 2];
            java.nio.ByteBuffer.wrap(got).asShortBuffer().get(heard);
            assertTrue(name + " " + heard.length, heard.length > 0 && heard.length <= sound.length);
            assertArrayEquals(name, java.util.Arrays.copyOf(sound, heard.length), heard);
        } finally {
            Files.delete(f);
        }
    }
}

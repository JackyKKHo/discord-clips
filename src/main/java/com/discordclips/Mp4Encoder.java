package com.discordclips;

import javax.annotation.Nullable;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.function.BooleanSupplier;

/** Turns recorded frames and their sound into an MP4 (H.264 and FLAC), in memory and in plain Java. */
final class Mp4Encoder {

    /** quality steps tried until the clip fits: lower is better */
    private static final int[] QP = {21, 25, 29, 34};
    private static final int TIMESCALE = 1000;
    /** no rotation or scaling */
    private static final byte[] MATRIX = ints(0x10000, 0, 0, 0, 0x10000, 0, 0, 0, 0x40000000);
    /** H.264 allows at most 172 frames per second; closer frames (after a hiccup) are spread out */
    private static final int MIN_FRAME_MS = 6;
    /** level, macroblocks per frame, macroblocks per second, kbit/s (H.264 table A-1) */
    private static final int[][] LEVELS = {
        {30, 1620, 40500, 10000}, {31, 3600, 108000, 14000}, {32, 5120, 216000, 20000}, {40, 8192, 245760, 20000},
        {41, 8192, 245760, 50000}, {42, 8704, 522240, 50000}, {50, 22080, 589824, 135000}, {51, 36864, 983040, 240000},
    };

    private Mp4Encoder() {
    }

    /**
     * @param sound from the first frame on, see {@link SoundEffect#SAMPLE_RATE}; may be empty
     * @return MP4 bytes no larger than {@code maxBytes}, or {@code null} if there are too few frames, nothing fits or it was cancelled
     */
    @Nullable
    static byte[] encode(List<ClipFrame> frames, int maxBytes, short[] sound, BooleanSupplier cancelled) {
        if (frames.size() < 2) return null;
        for (int qp : QP) {
            byte[] mp4 = encode(frames, maxBytes, sound, qp, cancelled);
            if (mp4 != null || cancelled.getAsBoolean()) return mp4;
        }
        // better a silent clip than none
        return sound.length == 0 ? null : encode(frames, maxBytes, new short[0], cancelled);
    }

    @Nullable
    static byte[] encode(List<ClipFrame> frames, int maxBytes, short[] sound, int qp, BooleanSupplier cancelled) {
        ClipFrame first = frames.get(0);
        H264Encoder encoder = new H264Encoder(first.getWidth(), first.getHeight(), qp);
        FrameReader reader = new FrameReader();
        List<byte[]> samples = new ArrayList<>(frames.size());
        long total = 0;
        for (ClipFrame f : frames) {
            if (cancelled.getAsBoolean()) return null;
            byte[] nal = encoder.encode(reader.read(f));
            samples.add(nal);
            total += nal.length + 4;
            if (total > maxBytes || encoder.largestMacroblock() > H264Encoder.MAX_MB_BITS) return null;
        }
        byte[] sps = encoder.sps(level(frames, samples)), pps = encoder.pps();
        byte[] mp4 = mux(frames, samples, sound, sps, pps, first.getWidth(), first.getHeight());
        return mp4.length <= maxBytes ? mp4 : null;
    }

    /** The lowest H.264 level whose limits hold for this clip; players use it to decide whether they can play it. */
    static int level(List<ClipFrame> frames, List<byte[]> samples) {
        ClipFrame first = frames.get(0);
        long mbs = (long) (first.getWidth() + 15 >> 4) * (first.getHeight() + 15 >> 4);
        long shortest = 1000, window = 0, peak = 0; // peak: most bytes within any one second
        for (int i = 0, from = 0; i < frames.size(); i++) {
            long t = frames.get(i).getTimestamp();
            if (i > 0) shortest = Math.max(MIN_FRAME_MS, Math.min(shortest, t - frames.get(i - 1).getTimestamp()));
            window += samples.get(i).length;
            while (t - frames.get(from).getTimestamp() >= 1000) window -= samples.get(from++).length;
            peak = Math.max(peak, window);
        }
        for (int[] l : LEVELS) {
            if (mbs <= l[1] && mbs * 1000 <= l[2] * shortest && peak * 8 <= l[3] * 1000L) return l[0];
        }
        return 52;
    }

    private static byte[] mux(List<ClipFrame> frames, List<byte[]> samples, short[] sound, byte[] sps, byte[] pps, int w, int h) {
        int n = samples.size();
        ByteBuffer stts = ByteBuffer.allocate(8 + 8 * n).putInt(0).putInt(n);
        ByteBuffer stsz = ByteBuffer.allocate(12 + 4 * n).putInt(0).putInt(0).putInt(n);
        int duration = 0, data = 0;
        for (int i = 0; i < n; i++) {
            // real capture times, so a loading pause keeps its length; the last frame repeats the average
            long d = i + 1 < n ? frames.get(i + 1).getTimestamp() - frames.get(i).getTimestamp() : duration / Math.max(1, n - 1);
            int ticks = (int) Math.max(MIN_FRAME_MS, d);
            stts.putInt(1).putInt(ticks);
            stsz.putInt(samples.get(i).length + 4);
            duration += ticks;
            data += samples.get(i).length + 4;
        }
        int soundLength = Math.min(sound.length, (int) ((long) duration * SoundEffect.SAMPLE_RATE / TIMESCALE));
        List<byte[]> soundFrames = FlacEncoder.encode(Arrays.copyOf(sound, soundLength));
        int soundData = 0;
        for (byte[] f : soundFrames) soundData += f.length;
        byte[] ftyp = box("ftyp", ascii("isom"), ints(512), ascii("isomiso2avc1mp41"));
        byte[] moov = null;
        // the index goes first so players can start at once; its size doesn't depend on the offset inside it
        for (int offset = 0, pass = 0; pass < 2; pass++) {
            moov = moov(stts.array(), stsz.array(), n, duration, offset + soundData, sps, pps, w, h, soundFrames.isEmpty() ? new byte[0] : soundTrack(soundFrames, soundLength, offset));
            offset = ftyp.length + moov.length + 8;
        }
        ByteBuffer out = ByteBuffer.allocate(ftyp.length + moov.length + 8 + soundData + data).put(ftyp).put(moov).putInt(8 + soundData + data).put(ascii("mdat"));
        for (byte[] f : soundFrames) out.put(f); // small, so first: then playing can start before everything is loaded
        for (byte[] s : samples) out.putInt(s.length).put(s);
        return out.array();
    }

    private static byte[] moov(byte[] stts, byte[] stsz, int n, int duration, int offset, byte[] sps, byte[] pps, int w, int h, byte[] soundTrack) {
        byte[] avcC = box("avcC", new byte[] {1, sps[1], sps[2], sps[3], (byte) 0xFF, (byte) 0xE1}, shorts(sps.length), sps, new byte[] {1}, shorts(pps.length), pps);
        byte[] colr = box("colr", ascii("nclx"), shorts(1, 1, 1), new byte[1]);
        byte[] avc1 = box("avc1", shorts(0, 0, 0, 1), new byte[16], shorts(w, h), ints(0x480000, 0x480000, 0), shorts(1), new byte[32], shorts(24, 0xFFFF), avcC, colr);
        byte[] stbl = box("stbl", box("stsd", ints(0, 1), avc1), box("stts", stts), box("stss", ints(0, 1, 1)),
            box("stsc", ints(0, 1, 1, n, 1)), box("stsz", stsz), box("stco", ints(0, 1, offset)));
        byte[] mdia = mdia("vide", TIMESCALE, duration, box("vmhd", ints(1, 0, 0)), stbl);
        byte[] tkhd = box("tkhd", ints(3, 0, 0, 1, 0, duration, 0, 0, 0, 0), MATRIX, ints(w << 16, h << 16));
        byte[] mvhd = box("mvhd", ints(0, 0, 0, TIMESCALE, duration, 0x10000), shorts(0x100, 0), ints(0, 0), MATRIX, new byte[24], ints(3));
        return box("moov", mvhd, box("trak", tkhd, mdia), soundTrack);
    }

    private static byte[] soundTrack(List<byte[]> frames, int samples, int offset) {
        int n = frames.size(), last = samples - (n - 1) * FlacEncoder.BLOCK;
        ByteBuffer stsz = ByteBuffer.allocate(12 + 4 * n).putInt(0).putInt(0).putInt(n);
        for (byte[] f : frames) stsz.putInt(f.length);
        byte[] dfLa = box("dfLa", ints(0), ints(0x80000000 | 34), FlacEncoder.streamInfo(SoundEffect.SAMPLE_RATE, samples));
        byte[] flac = box("fLaC", shorts(0, 0, 0, 1), ints(0, 0), shorts(1, 16, 0, 0), ints(SoundEffect.SAMPLE_RATE << 16), dfLa);
        byte[] stbl = box("stbl", box("stsd", ints(0, 1), flac), box("stts", n == 1 ? ints(0, 1, 1, last) : ints(0, 2, n - 1, FlacEncoder.BLOCK, 1, last)),
            box("stsc", ints(0, 1, 1, n, 1)), box("stsz", stsz.array()), box("stco", ints(0, 1, offset)));
        byte[] mdia = mdia("soun", SoundEffect.SAMPLE_RATE, samples, box("smhd", ints(0, 0)), stbl);
        int duration = (int) ((long) samples * TIMESCALE / SoundEffect.SAMPLE_RATE);
        return box("trak", box("tkhd", ints(3, 0, 0, 2, 0, duration, 0, 0, 0), shorts(0x100, 0), MATRIX, ints(0, 0)), mdia);
    }

    private static byte[] mdia(String type, int timescale, int duration, byte[] header, byte[] stbl) {
        byte[] minf = box("minf", header, box("dinf", box("dref", ints(0, 1), box("url ", ints(1)))), stbl);
        return box("mdia", box("mdhd", ints(0, 0, 0, timescale, duration), shorts(0x55C4, 0)),
            box("hdlr", ints(0, 0), ascii(type), new byte[12], ascii(type + "\0")), minf);
    }

    private static byte[] box(String type, byte[]... parts) {
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        int size = 8;
        for (byte[] p : parts) size += p.length;
        body.writeBytes(ints(size));
        body.writeBytes(ascii(type));
        for (byte[] p : parts) body.writeBytes(p);
        return body.toByteArray();
    }

    private static byte[] ascii(String s) {
        return s.getBytes(StandardCharsets.US_ASCII);
    }

    private static byte[] ints(int... v) {
        ByteBuffer b = ByteBuffer.allocate(4 * v.length);
        for (int i : v) b.putInt(i);
        return b.array();
    }

    private static byte[] shorts(int... v) {
        ByteBuffer b = ByteBuffer.allocate(2 * v.length);
        for (int i : v) b.putShort((short) i);
        return b.array();
    }
}

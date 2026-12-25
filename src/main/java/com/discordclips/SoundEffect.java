package com.discordclips;

import java.nio.ByteBuffer;
import java.util.Random;

/**
 * Plays one of the game's sound effects into memory. They are stored as instructions for a small synthesizer rather
 * than as recordings: up to ten tones, each with envelopes for pitch and volume, an echo and a filter.
 */
final class SoundEffect {

    static final int SAMPLE_RATE = 22_050;
    private static final int MAX_TONES = 10;
    /** the filter changes at most this often, in samples */
    private static final int FILTER_STEP = 128;
    private static final int[] SINE = new int[32768];
    private static final int[] NOISE = new int[32768];

    static {
        Random random = new Random(0);
        for (int i = 0; i < 32768; i++) {
            SINE[i] = (int) (Math.sin(i * 2 * Math.PI / 32768) * 16384);
            NOISE[i] = random.nextBoolean() ? 1 : -1;
        }
    }

    private SoundEffect() {
    }

    /**
     * @param maxSamples where to stop
     * @return 16 bit mono samples, which may exceed 16 bits where tones overlap
     */
    static int[] synthesize(byte[] data, int maxSamples) {
        ByteBuffer in = ByteBuffer.wrap(data);
        Tone[] tones = new Tone[MAX_TONES];
        int length = 0;
        for (int i = 0; i < MAX_TONES; i++) {
            if (!isPresent(in)) continue;
            tones[i] = new Tone(in);
            length = Math.max(length, tones[i].offset + tones[i].duration);
        }
        int[] out = new int[Math.min(maxSamples, samples(length))];
        for (Tone t : tones) {
            if (t == null) continue;
            int offset = samples(t.offset);
            if (offset >= out.length) continue;
            int[] tone = t.play(out.length - offset);
            for (int i = 0; i < tone.length && offset + i < out.length; i++) out[offset + i] += tone[i];
        }
        return out;
    }

    private static int samples(int ms) {
        return (int) ((long) ms * SAMPLE_RATE / 1000);
    }

    /** Optional parts start with a byte that isn't 0; that byte belongs to the part. */
    private static boolean isPresent(ByteBuffer in) {
        if (in.get(in.position()) != 0) return true;
        in.get();
        return false;
    }

    private static int u8(ByteBuffer in) {
        return in.get() & 0xFF;
    }

    private static int u16(ByteBuffer in) {
        return in.getShort() & 0xFFFF;
    }

    /** one byte for small numbers, otherwise two */
    private static int smart(ByteBuffer in) {
        return in.get(in.position()) >= 0 ? u8(in) : u16(in) - 32768;
    }

    private static int signedSmart(ByteBuffer in) {
        return in.get(in.position()) >= 0 ? u8(in) - 64 : u16(in) - 49152;
    }

    /** A line through points over the length of a tone, and which kind of wave it controls. */
    private static final class Envelope {
        private int form, start, end;
        private int[] times = {0, 65535}, levels = {0, 65535};

        private static Envelope read(ByteBuffer in) {
            Envelope e = new Envelope();
            e.form = u8(in);
            e.start = in.getInt();
            e.end = in.getInt();
            e.readPoints(in);
            return e;
        }

        private void readPoints(ByteBuffer in) {
            int n = u8(in);
            times = new int[n];
            levels = new int[n];
            for (int i = 0; i < n; i++) {
                times[i] = u16(in);
                levels[i] = u16(in);
            }
        }

        /** @return the level at the first {@code count} of {@code samples} samples, 0 to 65535 */
        private int[] line(int samples, int count) {
            int[] out = new int[count];
            if (levels.length == 0) return out;
            int from = 0, level = levels[0];
            for (int p = 1; p < levels.length; p++) {
                int to = (int) (times[p] / 65536.0 * samples);
                for (int i = from; i < Math.min(to, count); i++) out[i] = level + (int) ((long) (levels[p] - level) * (i - from) / (to - from));
                from = Math.max(from, to);
                level = levels[p];
            }
            for (int i = from; i < count; i++) out[i] = level;
            return out;
        }
    }

    private static final class Tone {
        private final Envelope pitch, volume;
        /** speed and depth of each; null if not used */
        private Envelope vibrato, vibratoDepth, tremolo, tremoloDepth, silence, sounding;
        private final int[] partVolume = new int[MAX_TONES], partPitch = new int[MAX_TONES], partDelay = new int[MAX_TONES];
        private final int echoDelay, echoVolume, duration, offset;
        private final Filter filter;

        private Tone(ByteBuffer in) {
            pitch = Envelope.read(in);
            volume = Envelope.read(in);
            if (isPresent(in)) {
                vibrato = Envelope.read(in);
                vibratoDepth = Envelope.read(in);
            }
            if (isPresent(in)) {
                tremolo = Envelope.read(in);
                tremoloDepth = Envelope.read(in);
            }
            if (isPresent(in)) {
                silence = Envelope.read(in);
                sounding = Envelope.read(in);
            }
            for (int i = 0; i < MAX_TONES; i++) {
                int v = smart(in);
                if (v == 0) break;
                partVolume[i] = v;
                partPitch[i] = signedSmart(in);
                partDelay[i] = smart(in);
            }
            echoDelay = smart(in);
            echoVolume = smart(in);
            duration = u16(in);
            offset = u16(in);
            filter = Filter.read(in);
        }

        private int[] play(int maxSamples) {
            int full = samples(duration), n = Math.min(full, maxSamples);
            int[] out = new int[n];
            if (duration < 10) return out;
            double perMs = full / (double) duration;
            int[] pitches = pitch.line(full, n), volumes = volume.line(full, n);
            if (vibrato != null) {
                int[] wave = wave(vibrato, vibratoDepth, full, n, perMs);
                for (int i = 0; i < n; i++) pitches[i] += wave[i];
            }
            if (tremolo != null) {
                int[] wave = wave(tremolo, tremoloDepth, full, n, perMs);
                for (int i = 0; i < n; i++) volumes[i] = (int) ((long) volumes[i] * (wave[i] + 32768) >> 15);
            }
            for (int part = 0; part < MAX_TONES && partVolume[part] != 0; part++) {
                int delay = (int) (partDelay[part] * perMs), partLevel = (partVolume[part] << 14) / 100;
                double halfTone = Math.pow(1.0057929410678534, partPitch[part]);
                int step = (int) ((pitch.end - pitch.start) * 32.768 * halfTone / perMs), base = (int) (pitch.start * 32.768 * halfTone / perMs);
                for (int i = 0, phase = 0; i + delay < n; i++) {
                    out[i + delay] += sample((int) ((long) volumes[i] * partLevel >> 15), phase, pitch.form);
                    phase += (int) ((long) pitches[i] * step >> 16) + base;
                }
            }
            if (silence != null) gate(out, full);
            int echo = (int) (echoDelay * perMs);
            if (echo > 0 && echoVolume > 0) {
                for (int i = echo; i < n; i++) out[i] += (int) ((long) out[i - echo] * echoVolume / 100);
            }
            filter.apply(out, full);
            for (int i = 0; i < n; i++) out[i] = Math.max(-32768, Math.min(32767, out[i]));
            return out;
        }

        /** @return a slow wave that changes the pitch or the volume */
        private static int[] wave(Envelope speed, Envelope depth, int full, int n, double perMs) {
            int[] out = new int[n], speeds = speed.line(full, n), depths = depth.line(full, n);
            int step = (int) ((speed.end - speed.start) * 32.768 / perMs), base = (int) (speed.start * 32.768 / perMs);
            for (int i = 0, phase = 0; i < n; i++) {
                out[i] = sample(depths[i], phase, speed.form) >> 1;
                phase += (int) ((long) speeds[i] * step >> 16) + base;
            }
            return out;
        }

        /** Switches the tone on and off, for rattles and stutters. */
        private void gate(int[] out, int full) {
            int[] off = silence.line(full, out.length), on = sounding.line(full, out.length);
            boolean muted = true;
            for (int i = 0, counter = 0; i < out.length; i++) {
                int level = muted ? off[i] : on[i];
                counter += 256;
                if (counter >= silence.start + ((long) (silence.end - silence.start) * level >> 8)) {
                    counter = 0;
                    muted = !muted;
                }
                if (muted) out[i] = 0;
            }
        }

        private static int sample(int level, int phase, int form) {
            int p = phase & 0x7FFF;
            switch (form) {
                case 1:
                    return p < 16384 ? level : -level;
                case 2:
                    return (int) ((long) SINE[p] * level >> 14);
                case 3:
                    return (int) ((long) p * level >> 14) - level;
                case 4:
                    return NOISE[phase / 2607 & 0x7FFF] * level;
                default:
                    return 0;
            }
        }
    }

    /** Resonances and notches that move from one setting to another during the tone. */
    private static final class Filter {
        /** [0] weakens and [1] strengthens frequencies; [kind][start or end][pair] */
        private final int[] pairs = new int[2], gain = new int[2];
        private final int[][][] frequency = new int[2][2][15], strength = new int[2][2][15];
        private final Envelope progress = new Envelope();

        private static Filter read(ByteBuffer in) {
            Filter f = new Filter();
            int counts = u8(in);
            if (counts == 0) return f;
            f.pairs[0] = counts >> 4;
            f.pairs[1] = counts & 15;
            f.gain[0] = u16(in);
            f.gain[1] = u16(in);
            int moving = u8(in);
            for (int kind = 0; kind < 2; kind++) {
                for (int p = 0; p < f.pairs[kind]; p++) {
                    f.frequency[kind][0][p] = u16(in);
                    f.strength[kind][0][p] = u16(in);
                }
            }
            for (int kind = 0; kind < 2; kind++) {
                for (int p = 0; p < f.pairs[kind]; p++) {
                    boolean moves = (moving & 1 << kind * 4 << p) != 0;
                    f.frequency[kind][1][p] = moves ? u16(in) : f.frequency[kind][0][p];
                    f.strength[kind][1][p] = moves ? u16(in) : f.strength[kind][0][p];
                }
            }
            if (moving != 0 || f.gain[0] != f.gain[1]) f.progress.readPoints(in);
            return f;
        }

        private void apply(int[] samples, int full) {
            if (pairs[0] == 0 && pairs[1] == 0) return;
            int n = samples.length;
            int[] line = progress.line(full + 1, n);
            double[] in = new double[n], out = new double[n];
            for (int i = 0; i < n; i++) in[i] = samples[i];
            double[] weaken = null, strengthen = null;
            double level = 0;
            for (int i = 0; i < n; i++) {
                if (i % FILTER_STEP == 0) {
                    double at = line[i] / 65536.0;
                    weaken = polynomial(0, at);
                    strengthen = polynomial(1, at);
                    level = Math.pow(0.1, (gain[0] + (gain[1] - gain[0]) * at) * 0.0030517578 / 20);
                }
                double v = in[i];
                for (int k = 1; k < weaken.length && k <= i; k++) v += weaken[k] * in[i - k];
                v *= level;
                for (int k = 1; k < strengthen.length && k <= i; k++) v -= strengthen[k] * out[i - k];
                // an unstable filter must not grow without limit
                out[i] = Math.max(-1e6, Math.min(1e6, v));
                samples[i] = (int) out[i];
            }
        }

        /** Multiplies the pairs, each 1 - 2r cos(f) z + r² z², into one polynomial. */
        private double[] polynomial(int kind, double at) {
            double[] all = {1};
            for (int p = 0; p < pairs[kind]; p++) {
                double r = 1 - Math.pow(10, -mix(strength[kind], p, at) * 0.0015258789 / 20);
                double f = 32.703197 * Math.pow(2, mix(frequency[kind], p, at) * 1.2207031E-4) * Math.PI * 2 / SAMPLE_RATE;
                double a = -2 * r * Math.cos(f), b = r * r;
                double[] next = new double[all.length + 2];
                for (int i = 0; i < all.length; i++) {
                    next[i] += all[i];
                    next[i + 1] += all[i] * a;
                    next[i + 2] += all[i] * b;
                }
                all = next;
            }
            return all;
        }

        private static double mix(int[][] startEnd, int p, double at) {
            return startEnd[0][p] + (startEnd[1][p] - startEnd[0][p]) * at;
        }
    }
}

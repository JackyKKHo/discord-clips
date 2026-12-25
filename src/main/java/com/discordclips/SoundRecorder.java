package com.discordclips;

import lombok.Value;
import lombok.extern.slf4j.Slf4j;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.function.BooleanSupplier;

/**
 * Remembers which sound effects the game played in the last few seconds, and rebuilds them for a clip. Plugins can't
 * record what comes out of the speakers, and this way nothing but the game can end up in a clip.
 */
@Slf4j
class SoundRecorder {

    /** longer than a clip, since a sound can be announced before it plays */
    private static final long KEEP_MS = 10_000;
    private static final int MAX_SOUNDS = 500;

    private final Deque<Played> recent = new ArrayDeque<>();

    /** @param volume 0 to 1 */
    synchronized void played(int id, long time, double volume) {
        recent.addLast(new Played(id, time, volume));
        while (recent.size() > MAX_SOUNDS || recent.peekFirst().time < time - KEEP_MS) recent.removeFirst();
    }

    /** @return sounds that started within a clip; earlier ones may belong to a screen that must not be recorded */
    synchronized List<Played> between(long from, long to) {
        List<Played> out = new ArrayList<>();
        for (Played p : recent) {
            if (p.time >= from && p.time < to) out.add(p);
        }
        return out;
    }

    synchronized void clear() {
        recent.clear();
    }

    /**
     * @param sounds  from {@link #between} the same times
     * @param effects the game's data of every sound effect; missing ones stay silent
     * @return the sound of a clip, or an empty array if it has none
     */
    static short[] mix(List<Played> sounds, Map<Integer, byte[]> effects, long from, long to, BooleanSupplier cancelled) {
        double[] sum = new double[(int) ((to - from) * SoundEffect.SAMPLE_RATE / 1000)];
        for (Map.Entry<Integer, byte[]> e : effects.entrySet()) {
            if (cancelled.getAsBoolean()) return new short[0];
            int[] effect;
            try {
                effect = SoundEffect.synthesize(e.getValue(), sum.length);
            } catch (RuntimeException ex) {
                log.debug("Unreadable sound effect {}", e.getKey(), ex);
                continue;
            }
            for (Played p : sounds) {
                if (p.id != e.getKey()) continue;
                int offset = (int) ((p.time - from) * SoundEffect.SAMPLE_RATE / 1000);
                for (int i = 0; i < effect.length && offset + i < sum.length; i++) sum[offset + i] += effect[i] * p.volume;
            }
        }
        double loudest = 0;
        for (double v : sum) loudest = Math.max(loudest, Math.abs(v));
        if (loudest < 1) return new short[0];
        // many sounds at once: turn everything down rather than distort
        double gain = Math.min(1, 32767 / loudest);
        short[] out = new short[sum.length];
        for (int i = 0; i < out.length; i++) out[i] = (short) (sum[i] * gain);
        return out;
    }

    @Value
    static class Played {
        int id;
        long time;
        double volume;
    }
}

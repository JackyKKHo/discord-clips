package com.discordclips;

import org.junit.Test;

import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

import static org.junit.Assert.*;

public class SoundRecorderTest {

    /** the simplest effect: one steady tone */
    static byte[] tone(int form, int hertz, int volume, int ms, int offset) {
        ByteBuffer b = ByteBuffer.allocate(100);
        b.put((byte) form).putInt(hertz).putInt(hertz).put((byte) 2).putShort((short) 0).putShort((short) 0xFFFF).putShort((short) 0xFFFF).putShort((short) 0xFFFF);
        b.put((byte) 0).putInt(0).putInt(0).put((byte) 2).putShort((short) 0).putShort((short) 0xFFFF).putShort((short) 0xFFFF).putShort((short) 0xFFFF);
        b.put(new byte[3]); // no vibrato, tremolo or gate
        b.put((byte) volume).put((byte) 64).put((byte) 0).put((byte) 0); // one part, not shifted or delayed
        b.put(new byte[2]).putShort((short) ms).putShort((short) offset).put((byte) 0); // no echo or filter
        b.put(new byte[9 + 4]); // no other tones or loop
        return Arrays.copyOf(b.array(), b.position());
    }

    private static int crossings(int[] s) {
        int n = 0;
        for (int i = 1; i < s.length; i++) if (s[i - 1] < 0 != s[i] < 0) n++;
        return n;
    }

    @Test
    public void tonesHaveTheRightPitchLengthAndVolume() {
        for (int form = 1; form <= 3; form++) {
            int[] s = SoundEffect.synthesize(tone(form, 440, 50, 1000, 0), 100_000);
            assertEquals(SoundEffect.SAMPLE_RATE, s.length);
            assertEquals("form " + form, 880, crossings(s), 4);
            assertEquals("form " + form, 16_384, Arrays.stream(s).max().getAsInt(), 60);
        }
    }

    @Test
    public void tonesCanStartLater() {
        int[] s = SoundEffect.synthesize(tone(1, 440, 50, 100, 200), 100_000);
        assertEquals(SoundEffect.SAMPLE_RATE * 3 / 10, s.length);
        assertEquals(0, s[SoundEffect.SAMPLE_RATE / 5 - 1]);
        assertNotEquals(0, s[SoundEffect.SAMPLE_RATE / 5]);
    }

    @Test
    public void soundsStartWhenTheyWerePlayed() {
        SoundRecorder r = new SoundRecorder();
        r.played(1, 1_500, 1);
        short[] s = SoundRecorder.mix(r.between(1_000, 3_000), Map.of(1, tone(1, 440, 50, 100, 0)), 1_000, 3_000, () -> false);
        int half = SoundEffect.SAMPLE_RATE / 2;
        assertEquals(SoundEffect.SAMPLE_RATE * 2, s.length);
        assertEquals(0, s[half - 1]);
        assertNotEquals(0, s[half]);
        assertNotEquals(0, s[half + SoundEffect.SAMPLE_RATE / 10 - 1]);
        assertEquals(0, s[half + SoundEffect.SAMPLE_RATE / 10]);
    }

    @Test
    public void onlySoundsThatStartInTheClipAreHeard() {
        SoundRecorder r = new SoundRecorder();
        r.played(1, 900, 1);
        r.played(1, 1_950, 0.5);
        r.played(1, 5_000, 1);
        short[] s = SoundRecorder.mix(r.between(1_000, 2_000), Map.of(1, tone(1, 440, 50, 200, 0)), 1_000, 2_000, () -> false);
        assertEquals(0, s[0]);
        assertEquals(8_192, Math.abs(s[s.length - 1]), 60);
    }

    @Test
    public void stoppingEarlyDoesNotChangeTheStart() {
        byte[] slide = tone(2, 440, 80, 2_000, 100);
        int[] all = SoundEffect.synthesize(slide, 100_000), some = SoundEffect.synthesize(slide, 10_000);
        assertArrayEquals(Arrays.copyOf(all, 10_000), some);
    }

    @Test
    public void stopsWhenCancelled() {
        SoundRecorder r = new SoundRecorder();
        r.played(1, 0, 1);
        assertEquals(0, SoundRecorder.mix(r.between(0, 100), Map.of(1, tone(1, 440, 50, 50, 0)), 0, 100, () -> true).length);
    }

    @Test
    public void manySoundsAtOnceDontDistort() {
        SoundRecorder r = new SoundRecorder();
        for (int i = 0; i < 20; i++) r.played(1, 0, 1);
        short[] s = SoundRecorder.mix(r.between(0, 500), Map.of(1, tone(2, 440, 100, 500, 0)), 0, 500, () -> false);
        long loudest = 0;
        for (short v : s) if (Math.abs(v) >= 32_700) loudest++;
        assertTrue("a sine only touches its peak: " + loudest, loudest > 0 && loudest < s.length / 10);
    }

    @Test
    public void unknownOrBrokenSoundsAreSkipped() {
        SoundRecorder r = new SoundRecorder();
        r.played(1, 0, 1);
        r.played(2, 0, 1);
        assertEquals(0, SoundRecorder.mix(r.between(0, 100), Map.of(), 0, 100, () -> false).length);
        assertEquals(0, SoundRecorder.mix(r.between(0, 100), Map.of(2, new byte[] {5, 1}), 0, 100, () -> false).length);
        assertEquals(SoundEffect.SAMPLE_RATE / 10, SoundRecorder.mix(r.between(0, 100), Map.of(1, tone(1, 440, 50, 50, 0), 2, new byte[] {5}), 0, 100, () -> false).length);
    }

    @Test
    public void onlyTheLastSecondsAreRemembered() {
        SoundRecorder r = new SoundRecorder();
        for (int i = 0; i < 100; i++) r.played(i, i * 1_000, 1);
        assertEquals(11, r.between(0, 1_000_000).size());
        for (int i = 0; i < 5_000; i++) r.played(i, 100_000, 1);
        List<SoundRecorder.Played> recent = r.between(0, 1_000_000);
        assertEquals(500, recent.size());
        assertEquals(4_999, recent.get(499).getId());
        r.clear();
        assertEquals(0, r.between(0, 1_000_000).size());
    }
}

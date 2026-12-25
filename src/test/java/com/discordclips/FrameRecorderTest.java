package com.discordclips;

import net.runelite.api.Client;
import net.runelite.api.GameState;
import net.runelite.api.gameval.InterfaceID;
import net.runelite.api.widgets.Widget;
import net.runelite.client.ui.DrawManager;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.awt.Color;
import java.awt.Dimension;
import java.awt.Graphics2D;
import java.awt.Image;
import java.awt.Rectangle;
import java.awt.image.BufferedImage;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

import static org.junit.Assert.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** Capture is throttled on the real clock, so some short waits are unavoidable. */
public class FrameRecorderTest {

    private final DiscordClipsConfig config = mock(DiscordClipsConfig.class);
    private final DrawManager drawManager = mock(DrawManager.class);
    private final Client client = mock(Client.class);
    private final List<Consumer<Image>> requests = new CopyOnWriteArrayList<>();
    private FrameRecorder recorder;

    @Before
    public void setUp() {
        when(config.fps()).thenReturn(20);
        when(config.maxWidth()).thenReturn(560);
        when(config.chatPrivacy()).thenReturn(ChatPrivacy.SHOW_ALL);
        when(client.getGameState()).thenReturn(GameState.LOGGED_IN);
        when(client.getRealDimensions()).thenReturn(new Dimension(765, 503));
        doAnswer(i -> requests.add(i.getArgument(0))).when(drawManager).requestNextFrameListener(any());
        recorder = new FrameRecorder(client, drawManager, config);
        recorder.start();
        recorder.onEveryFrame(); // settles the chat setting
        requests.get(0).accept(white());
        await(1);
    }

    @After
    public void tearDown() {
        recorder.stop();
    }

    private void tick() throws InterruptedException {
        Thread.sleep(60);
        recorder.onEveryFrame();
    }

    private void await(int n) {
        long end = System.nanoTime() + 5_000_000_000L;
        while (recorder.size() != n && System.nanoTime() < end) Thread.onSpinWait();
        assertEquals(n, recorder.size());
    }

    private void staysEmpty() throws InterruptedException {
        Thread.sleep(150);
        assertEquals(0, recorder.size());
    }

    private static BufferedImage white() {
        BufferedImage img = new BufferedImage(765, 503, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = img.createGraphics();
        g.setColor(Color.WHITE);
        g.fillRect(0, 0, 765, 503);
        g.dispose();
        return img;
    }

    private void show(int widget, boolean visible) {
        Widget w = mock(Widget.class);
        when(w.isHidden()).thenReturn(!visible);
        when(w.getBounds()).thenReturn(new Rectangle(7, 345, 506, 130));
        when(client.getWidget(widget)).thenReturn(w);
    }

    private void add(ClipFrame f) {
        recorder.add(f, recorder.epoch());
    }

    // ------------------------------------------------------------------ privacy

    @Test
    public void privateScreensDropEverythingAtOnce() throws Exception {
        for (int screen : new int[] {InterfaceID.BankpinKeypad.UNIVERSE, InterfaceID.BankpinSettings.SETTINGS, InterfaceID.WelcomeScreen.UNIVERSE}) {
            add(TestFrames.solid(2, 2, 0, FrameRecorder.now()));
            show(screen, true);
            int before = requests.size();
            recorder.onEveryFrame(); // even between captures
            assertEquals(0, recorder.size());
            tick();
            assertEquals("no frame of a private screen may be requested", before, requests.size());
            show(screen, false);
        }
    }

    @Test
    public void leavingTheGameDropsEverythingAtOnce() {
        for (GameState state : new GameState[] {GameState.LOGIN_SCREEN, GameState.HOPPING, GameState.CONNECTION_LOST}) {
            add(TestFrames.solid(2, 2, 0, FrameRecorder.now()));
            when(client.getGameState()).thenReturn(state);
            recorder.onEveryFrame();
            assertEquals(0, recorder.size());
        }
    }

    @Test
    public void frameOnItsWayWhenThePinOpensIsDropped() throws Exception {
        tick();
        show(InterfaceID.BankpinKeypad.UNIVERSE, true);
        requests.get(1).accept(white());
        staysEmpty();
    }

    @Test
    public void frameFromBeforeThePinDoesNotComeBackAfterIt() throws Exception {
        tick();
        show(InterfaceID.BankpinKeypad.UNIVERSE, true);
        recorder.onEveryFrame();
        show(InterfaceID.BankpinKeypad.UNIVERSE, false);
        requests.get(1).accept(white());
        staysEmpty();
        tick();
        requests.get(2).accept(white());
        await(1);
        assertTrue("must not build on a dropped frame", recorder.window(0, Long.MAX_VALUE).get(0).isKey());
    }

    @Test
    public void hidingChatDropsFramesThatStillShowIt() throws Exception {
        tick();
        when(config.chatPrivacy()).thenReturn(ChatPrivacy.HIDE_ALL);
        recorder.onEveryFrame();
        assertEquals(0, recorder.size());
        requests.get(1).accept(white());
        staysEmpty();
    }

    @Test
    public void chatAndItsTabsAreRemoved() throws Exception {
        when(config.chatPrivacy()).thenReturn(ChatPrivacy.HIDE_ALL);
        show(InterfaceID.Chatbox.CHATAREA, true);
        show(InterfaceID.Chatbox.CONTROLS, true);
        Rectangle chat = client.getWidget(InterfaceID.Chatbox.CHATAREA).getBounds();
        Rectangle tabs = new Rectangle(chat.x, chat.y + chat.height, chat.width, 23);
        when(client.getWidget(InterfaceID.Chatbox.CONTROLS).getBounds()).thenReturn(tabs);
        BufferedImage image = white();
        Graphics2D g = image.createGraphics();
        g.setColor(java.awt.Color.RED);
        g.fill(chat.union(tabs));
        g.dispose();
        tick();
        requests.get(1).accept(image);
        await(1);
        ClipFrame f = recorder.window(0, Long.MAX_VALUE).get(0);
        assertEquals(560, f.getWidth());
        byte[] yuv = new FrameReader().read(f);
        for (int i = 0; i < f.getWidth() * f.getHeight(); i++) assertTrue("dark at " + i, (yuv[i] & 0xFF) > 225);
        assertEquals(0xFFFFFF, TestFrames.rgb(f, 20, 20));
    }

    // ------------------------------------------------------------------ capture

    @Test
    public void capturesAtTheChosenRate() throws Exception {
        tick();
        for (int i = 0; i < 20; i++) recorder.onEveryFrame();
        assertEquals(2, requests.size());
    }

    @Test
    public void loadingPausesButKeepsHistory() throws Exception {
        when(client.getGameState()).thenReturn(GameState.LOADING);
        tick();
        assertEquals(1, requests.size());
        assertEquals(1, recorder.size());
    }

    @Test
    public void slowFramesAreSkippedAndLostOnesForgotten() throws Exception {
        for (int i = 0; i < 4; i++) tick(); // DrawManager never answers
        assertEquals(3, requests.size());
        Thread.sleep(1_050);
        recorder.onEveryFrame();
        assertEquals(4, requests.size());
        requests.get(1).accept(white()); // too late
        Thread.sleep(150);
        assertEquals(1, recorder.size());
    }

    @Test
    public void framesFromBeforeARestartAreIgnored() throws Exception {
        tick();
        recorder.stop();
        verify(drawManager).unregisterEveryFrameListener(any());
        requests.get(1).accept(white());
        recorder.start();
        requests.get(1).accept(white());
        staysEmpty();
    }

    @Test
    public void nothingIsRecordedWhenStopped() throws Exception {
        recorder.stop();
        tick();
        add(TestFrames.solid(2, 2, 0, FrameRecorder.now()));
        assertEquals(1, requests.size());
        assertEquals(0, recorder.size());
        assertNull(recorder.collect());
    }

    @Test
    public void veryLargeWindowsAreRecordedLessOften() throws Exception {
        tick();
        requests.get(1).accept(new BufferedImage(8000, 4500, BufferedImage.TYPE_BYTE_BINARY)); // enough for 300 ms
        tick();
        assertEquals(3, requests.size());
        tick();
        tick();
        assertEquals(3, requests.size());
        Thread.sleep(250);
        recorder.onEveryFrame();
        assertEquals(4, requests.size());
    }

    // ------------------------------------------------------------------ buffer

    @Test
    public void keepsJustEnoughAndNeverHalfAGroup() {
        long t = FrameRecorder.now();
        List<ClipFrame> scene = TestFrames.scene(0, 32, 18, 600); // 20 s
        for (ClipFrame f : scene) {
            add(TestFrames.at(f, t + f.getTimestamp()));
            assertTrue(recorder.window(0, Long.MAX_VALUE).get(0).isKey());
        }
        long oldest = recorder.window(0, Long.MAX_VALUE).get(0).getTimestamp() - t;
        assertTrue("oldest at " + oldest, oldest <= 20_000 - 5_300 && oldest > 20_000 - 6_000);
        assertEquals(recorder.window(0, Long.MAX_VALUE).stream().mapToLong(f -> f.getData().length).sum(), recorder.bufferBytes());
    }

    @Test
    public void memoryLimitHolds() {
        long t = FrameRecorder.now();
        for (int i = 0; i < 400; i++) {
            ClipFrame key = i % 15 == 0 ? null : recorder.window(0, Long.MAX_VALUE).get(0);
            add(new ClipFrame(1280, 720, new byte[700_000], key, t + i * 16));
            assertTrue(recorder.bufferBytes() <= FrameRecorder.MAX_BUFFER_BYTES);
        }
        assertTrue(recorder.size() > 80);
    }

    @Test
    public void recordsLessOftenWhenFramesAreLarge() throws Exception {
        // room for about 5 of these a second, so one every 210 ms instead of every 50
        add(new ClipFrame(560, 368, new byte[2_000_000], null, FrameRecorder.now()));
        tick();
        int n = requests.size();
        tick();
        tick();
        assertEquals(n, requests.size());
        Thread.sleep(150);
        recorder.onEveryFrame();
        assertEquals(n + 1, requests.size());
    }

    @Test
    public void resizingTheWindowStartsOver() {
        add(TestFrames.solid(12, 6, 0, FrameRecorder.now()));
        assertEquals(1, recorder.size());
        assertEquals(12, recorder.window(0, Long.MAX_VALUE).get(0).getWidth());
    }

    @Test
    public void collectsFourSecondsBeforeAndOneAfter() throws Exception {
        long t = FrameRecorder.now();
        for (int ms = -6_000; ms <= 0; ms += 100) add(TestFrames.solid(560, 368, 0, t + ms));
        CompletableFuture<List<ClipFrame>> collected = recorder.collect();
        for (int ms = 100; ms <= 1_100; ms += 100) add(TestFrames.solid(560, 368, 0, t + ms));
        List<ClipFrame> frames = collected.get(5, TimeUnit.SECONDS);
        assertEquals(-4_000, frames.get(0).getTimestamp() - t, 100);
        assertEquals(1_000, frames.get(frames.size() - 1).getTimestamp() - t, 150);
        assertNotNull(Mp4Encoder.encode(frames, DiscordSender.MAX_VIDEO_BYTES, new short[0], () -> false));
    }
}

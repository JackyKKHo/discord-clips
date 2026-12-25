package com.discordclips;

import com.google.common.util.concurrent.ThreadFactoryBuilder;
import lombok.extern.slf4j.Slf4j;
import net.runelite.api.Client;
import net.runelite.api.GameState;
import net.runelite.api.gameval.InterfaceID;
import net.runelite.api.widgets.Widget;
import net.runelite.client.ui.DrawManager;
import net.runelite.client.util.ImageUtil;
import javax.annotation.Nullable;

import javax.inject.Inject;
import java.awt.Color;
import java.awt.Dimension;
import java.awt.Graphics2D;
import java.awt.Image;
import java.awt.Rectangle;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.awt.image.DataBufferInt;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.Iterator;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Keeps the last few seconds of the game as small compressed frames in memory, so a clip can include what
 * happened <i>before</i> the moment that triggers it. Nothing is written to disk.
 * <p>
 * {@link #onEveryFrame()} runs on the client thread and only checks state and requests a frame. Scaling, hiding
 * chat and compressing happen on a low-priority worker thread.
 */
@Slf4j
class FrameRecorder {

    static final long BEFORE_MS = 4_000;
    static final long AFTER_MS = 1_000;
    /** how long after the moment the last frames are certainly in the buffer */
    static final long COLLECT_DELAY_MS = AFTER_MS + 150;
    private static final long KEEP_MS = BEFORE_MS + COLLECT_DELAY_MS + 150;
    static final int MAX_FPS = 60;
    /** Limit for buffered frames, out of the 768 MB that RuneLite has for everything. Only constant movement needs it. */
    static final long MAX_BUFFER_BYTES = 64L * 1024 * 1024;
    /** leaves room for the group of frames that is about to be dropped, and for frames growing suddenly */
    private static final long TARGET_BUFFER_BYTES = MAX_BUFFER_BYTES * 3 / 4;
    /** frames on their way into the buffer (each holds a full-size image); above this, new frames are skipped */
    private static final int MAX_IN_FLIGHT = 2;
    /** RuneLite reads frames back from the GPU at full size while drawing, so very large windows are recorded less often */
    private static final long MAX_PIXELS_PER_SECOND = 120_000_000;
    /** stretched mode smooths the picture, which spreads text by up to this many game pixels */
    private static final int STRETCH_BLEED = 2;
    /** a requested frame that never arrived (e.g. a failed GPU readback) is forgotten after this */
    private static final long IN_FLIGHT_STALE_MS = 1_000;

    private final Client client;
    private final DrawManager drawManager;
    private final DiscordClipsConfig config;
    private final Runnable everyFrame = this::onEveryFrame;

    private final Deque<ClipFrame> buffer = new ArrayDeque<>();
    private long bufferBytes;
    /** bumped whenever recorded frames are discarded, so frames still on their way are discarded too */
    private int epoch;
    /** whether a frame was requested since the last discard */
    private boolean dirty;
    /** the current start()..stop() run, or null */
    private volatile Session session;
    private long nextCaptureMicros;
    /** size of the last full-size image, which display scaling can make larger than the game's own size */
    private volatile int imagePixels;
    private volatile long lastRequest;
    /** the chat setting that the buffered frames were made with */
    private ChatPrivacy recordedPrivacy;

    @Inject
    FrameRecorder(Client client, DrawManager drawManager, DiscordClipsConfig config) {
        this.client = client;
        this.drawManager = drawManager;
        this.config = config;
    }

    synchronized void start() {
        if (session != null) return;
        session = new Session();
        drawManager.registerEveryFrameListener(everyFrame);
    }

    synchronized void stop() {
        if (session == null) return;
        drawManager.unregisterEveryFrameListener(everyFrame);
        discard();
        session.worker.shutdownNow();
        session = null;
    }

    /** @return the frames around now, once {@link #AFTER_MS} more is recorded (never, if stopped before); null if not recording */
    @Nullable
    synchronized CompletableFuture<List<ClipFrame>> collect() {
        Session s = session;
        if (s == null) return null;
        CompletableFuture<List<ClipFrame>> result = new CompletableFuture<>();
        long now = now();
        s.worker.schedule(() -> result.complete(window(now - BEFORE_MS, now + AFTER_MS)), COLLECT_DELAY_MS, TimeUnit.MILLISECONDS);
        return result;
    }

    void onEveryFrame() {
        Session s = session;
        if (s == null) return;
        // checked on every frame, not just when a capture is due, so nothing private lingers in the buffer
        ChatPrivacy privacy = config.chatPrivacy();
        if (isPrivate() || privacy != recordedPrivacy) {
            recordedPrivacy = privacy;
            discard();
        }
        long nowMicros = System.nanoTime() / 1_000;
        if (nowMicros < nextCaptureMicros) return;
        long readbackInterval = 1_000_000L * imagePixels / MAX_PIXELS_PER_SECOND;
        long interval = Math.max(readbackInterval, Math.max(1_000_000L / Math.max(1, Math.min(config.fps(), MAX_FPS)), slowestIntervalMicros()));
        // one interval after the previous deadline, not after now, so the average rate is right
        nextCaptureMicros = nextCaptureMicros + interval <= nowMicros ? nowMicros + interval : nextCaptureMicros + interval;

        // while a region loads (teleports), pause but keep what was recorded
        if (client.getGameState() != GameState.LOGGED_IN || isPrivate()) return;
        long now = now();
        if (s.inFlight.get() + s.queued.get() >= MAX_IN_FLIGHT) {
            if (s.queued.get() > 0 || now - lastRequest < IN_FLIGHT_STALE_MS) return;
            s.generation.incrementAndGet();
            s.inFlight.set(0);
        }

        List<Rectangle> masks = privacyMasks(privacy);
        Dimension game = client.getRealDimensions();
        int maxWidth = config.maxWidth(), generation = s.generation.get(), requestEpoch = startRequest();
        s.inFlight.incrementAndGet();
        lastRequest = now;
        drawManager.requestNextFrameListener(image -> {
            if (s != session || generation != s.generation.get()) return;
            s.inFlight.decrementAndGet();
            imagePixels = image.getWidth(null) * image.getHeight(null);
            // this frame was drawn after the checks above: a private screen may have opened in between
            if (isPrivate()) {
                discard();
                return;
            }
            s.queued.incrementAndGet();
            try {
                s.worker.execute(() -> {
                    try {
                        process(s, image, masks, game, maxWidth, now, requestEpoch);
                    } catch (RuntimeException e) {
                        log.debug("Failed to process a frame", e);
                    } finally {
                        s.queued.decrementAndGet();
                    }
                });
            } catch (RejectedExecutionException e) {
                log.debug("Stopped while a frame arrived");
            }
        });
    }

    private void process(Session s, Image image, List<Rectangle> masks, Dimension game, int maxWidth, long time, int frameEpoch) {
        if (frameEpoch != epoch()) return;
        BufferedImage scaled = s.scale(ImageUtil.bufferedImageFromImage(image), masks, game, maxWidth);
        int[] rgb = ((DataBufferInt) scaled.getRaster().getDataBuffer()).getData();
        add(s.compressor.compress(rgb, scaled.getWidth(), scaled.getHeight(), time), frameEpoch);
    }

    synchronized void add(ClipFrame frame, int frameEpoch) {
        if (session == null || frameEpoch != epoch) return;
        if (!buffer.isEmpty() && (buffer.peekLast().getWidth() != frame.getWidth() || buffer.peekLast().getHeight() != frame.getHeight())) {
            clear(); // the window was resized: a video has one size
        }
        buffer.addLast(frame);
        bufferBytes += frame.getData().length;
        // frames need the ones before them, back to a key frame, so drop whole groups
        for (ClipFrame key; (key = secondKey()) != null && (key.getTimestamp() <= frame.getTimestamp() - KEEP_MS || bufferBytes > MAX_BUFFER_BYTES); ) {
            while (buffer.peekFirst() != key) bufferBytes -= buffer.pollFirst().getData().length;
        }
    }

    /** Frames that compress badly are recorded less often: rather a less smooth clip than a shorter one. */
    private synchronized long slowestIntervalMicros() {
        if (buffer.isEmpty()) return 0;
        long frameBytes = Math.max(bufferBytes / buffer.size(), buffer.peekLast().getData().length);
        return KEEP_MS * 1_000 * frameBytes / TARGET_BUFFER_BYTES;
    }

    @Nullable
    private ClipFrame secondKey() {
        Iterator<ClipFrame> it = buffer.iterator();
        it.next();
        while (it.hasNext()) {
            ClipFrame f = it.next();
            if (f.isKey()) return f;
        }
        return null;
    }

    synchronized List<ClipFrame> window(long from, long to) {
        List<ClipFrame> out = new ArrayList<>();
        for (ClipFrame f : buffer) {
            if (f.getTimestamp() >= from && f.getTimestamp() <= to) out.add(f);
        }
        return out;
    }

    private synchronized void discard() {
        if (dirty) {
            dirty = false;
            Session s = session;
            if (s != null) s.worker.execute(s::forget);
        }
        epoch++;
        clear();
    }

    /** @return the epoch that the requested frame belongs to */
    private synchronized int startRequest() {
        dirty = true;
        return epoch;
    }

    private void clear() {
        buffer.clear();
        bufferBytes = 0;
    }

    synchronized int epoch() {
        return epoch;
    }

    synchronized long bufferBytes() {
        return bufferBytes;
    }

    synchronized int size() {
        return buffer.size();
    }

    /** Never keep a frame of the login, welcome or bank PIN screens, nor what led up to them. */
    private boolean isPrivate() {
        GameState state = client.getGameState();
        return state != GameState.LOGGED_IN && state != GameState.LOADING
            || isVisible(client.getWidget(InterfaceID.BankpinKeypad.UNIVERSE))
            || isVisible(client.getWidget(InterfaceID.BankpinSettings.SETTINGS))
            || isVisible(client.getWidget(InterfaceID.WelcomeScreen.UNIVERSE));
    }

    private static boolean isVisible(@Nullable Widget w) {
        return w != null && !w.isHidden();
    }

    /** areas to erase, in game coordinates */
    private List<Rectangle> privacyMasks(ChatPrivacy privacy) {
        List<Rectangle> masks = new ArrayList<>();
        if (privacy == ChatPrivacy.HIDE_ALL) {
            // with the tab buttons, which would look lost on their own
            for (int id : new int[] {InterfaceID.Chatbox.CHATAREA, InterfaceID.Chatbox.CONTROLS}) {
                Widget w = client.getWidget(id);
                if (isVisible(w)) masks.add(w.getBounds());
            }
        }
        if (privacy != ChatPrivacy.SHOW_ALL) addTextBounds(masks, client.getWidget(InterfaceID.PmChat.CONTAINER), 0);
        return masks;
    }

    /** Split private messages are lines inside an invisible layer that spans much of the game view, so hide only the lines. */
    static void addTextBounds(List<Rectangle> masks, @Nullable Widget w, int depth) {
        if (!isVisible(w) || depth > 4) return;
        if (w.getText() != null && !w.getText().isBlank()) masks.add(w.getBounds());
        for (Widget[] children : new Widget[][] {w.getDynamicChildren(), w.getStaticChildren(), w.getNestedChildren()}) {
            if (children == null) continue;
            for (Widget c : children) addTextBounds(masks, c, depth + 1);
        }
    }

    static long now() {
        return System.nanoTime() / 1_000_000;
    }

    /** What belongs to one start()..stop() run, so that late frames of an earlier run can't disturb the next. */
    static final class Session {
        private final ScheduledExecutorService worker = Executors.newSingleThreadScheduledExecutor(
            new ThreadFactoryBuilder().setNameFormat("discord-clips-frames").setDaemon(true).setPriority(Thread.NORM_PRIORITY - 1).build());
        /** frames requested that have not arrived yet */
        private final AtomicInteger inFlight = new AtomicInteger();
        /** frames that wait for the worker */
        private final AtomicInteger queued = new AtomicInteger();
        /** bumped when requested frames are given up on, so they are ignored if they do arrive */
        private final AtomicInteger generation = new AtomicInteger();

        // only used by the worker, and reused for every frame to keep the garbage collector idle
        private final FrameCompressor compressor = new FrameCompressor();
        private ChatEraser eraser = new ChatEraser();
        private BufferedImage scaled;

        /** Wipes what is left of earlier frames. */
        private void forget() {
            compressor.reset();
            eraser = new ChatEraser();
            scaled = null;
        }

        /** Scales down to {@code maxWidth} (and at most as high) and erases {@code masks}, which are in game coordinates. */
        BufferedImage scale(BufferedImage src, List<Rectangle> masks, @Nullable Dimension game, int maxWidth) {
            int sw = src.getWidth(), sh = src.getHeight();
            double scale = Math.min(1.0, (double) maxWidth / Math.max(sw, sh));
            int fullW = Math.max(2, (int) Math.round(sw * scale)), fullH = Math.max(2, (int) Math.round(sh * scale));
            // video needs even sizes: cut off an odd last pixel, since stretching by one would blur everything
            int w = fullW & ~1, h = fullH & ~1;
            if (scaled == null || scaled.getWidth() != w || scaled.getHeight() != h) scaled = new BufferedImage(w, h, BufferedImage.TYPE_INT_RGB);
            Graphics2D g = scaled.createGraphics();
            try {
                g.setColor(Color.BLACK);
                g.fillRect(0, 0, w, h); // the source may have transparent pixels
                g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);
                g.drawImage(src, 0, 0, fullW, fullH, null);
                // in stretched mode the image is larger than the game's own coordinates
                double gx = (double) fullW / (game != null && game.width > 0 ? game.width : sw);
                double gy = (double) fullH / (game != null && game.height > 0 ? game.height : sh);
                List<Rectangle> areas = new ArrayList<>();
                for (Rectangle mask : masks) {
                    Rectangle r = new Rectangle(mask);
                    r.grow(STRETCH_BLEED, STRETCH_BLEED);
                    int x = (int) Math.floor(r.x * gx) - 1, y = (int) Math.floor(r.y * gy) - 1;
                    areas.add(new Rectangle(x, y, (int) Math.ceil(r.width * gx) + 3, (int) Math.ceil(r.height * gy) + 3));
                }
                eraser.erase(((DataBufferInt) scaled.getRaster().getDataBuffer()).getData(), w, h, areas);
            } finally {
                g.dispose();
            }
            return scaled;
        }
    }
}

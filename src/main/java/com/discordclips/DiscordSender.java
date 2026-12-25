package com.discordclips;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import okhttp3.Call;
import okhttp3.Callback;
import okhttp3.HttpUrl;
import okhttp3.MediaType;
import okhttp3.MultipartBody;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;
import javax.annotation.Nullable;

import javax.inject.Inject;
import java.io.IOException;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/** Posts a clip to a Discord webhook. */
@Slf4j
class DiscordSender {

    /** Discord's limit is 10 MB for the whole message */
    static final int MAX_VIDEO_BYTES = 8 * 1024 * 1024;
    static final int MAX_ATTEMPTS = 3;
    private static final MediaType JSON = MediaType.parse("application/json; charset=utf-8");
    private static final MediaType MP4 = MediaType.parse("video/mp4");
    private static final String FILE_NAME = "clip.mp4";
    private static final int ACCENT_COLOR = 0xDC8A00;
    // https://docs.discord.com/developers/components/reference
    private static final int IS_COMPONENTS_V2 = 1 << 15;
    private static final int CONTAINER = 17, TEXT = 10, GALLERY = 12;

    private final Gson gson;
    private final OkHttpClient http;
    private final ScheduledExecutorService executor;
    private final Set<Delivery> deliveries = new HashSet<>();
    long retryDelayMs = 3_000;

    @Inject
    DiscordSender(Gson gson, OkHttpClient http, ScheduledExecutorService executor) {
        this.gson = gson;
        this.http = http.newBuilder().writeTimeout(60, TimeUnit.SECONDS).readTimeout(30, TimeUnit.SECONDS).build();
        this.executor = executor;
    }

    /** @return the webhook's address, or null if this isn't a Discord webhook URL */
    @Nullable
    static HttpUrl parseWebhook(String url) {
        HttpUrl u = HttpUrl.parse(url.trim());
        if (u == null || !u.isHttps() || !u.encodedPath().contains("/webhooks/")) return null;
        String host = u.host();
        boolean discord = host.equals("discord.com") || host.endsWith(".discord.com") || host.equals("discordapp.com");
        return discord ? u : null;
    }

    /**
     * @param lines  the first is the heading
     * @param video  MP4 bytes, or null to send only the text
     * @param result told whether it arrived, on some other thread
     */
    synchronized void send(HttpUrl webhook, List<String> lines, @Nullable byte[] video, Consumer<Boolean> result) {
        Delivery d = new Delivery(webhook, lines, video, result);
        deliveries.add(d);
        d.attempt();
    }

    /** Stops everything that is being sent or waits for another try, without telling the results. */
    synchronized void cancelAll() {
        for (Delivery d : deliveries) {
            d.call.cancel();
            if (d.nextTry != null) d.nextTry.cancel(false);
        }
        deliveries.clear();
    }

    /** One message on its way. Its state is guarded by the sender. */
    @RequiredArgsConstructor
    private final class Delivery implements Callback {
        private final HttpUrl webhook;
        private final List<String> lines;
        private final byte[] video;
        private final Consumer<Boolean> result;
        private boolean videoInBox = true;
        private int attempts;
        private Call call;
        private ScheduledFuture<?> nextTry;

        private void attempt() {
            synchronized (DiscordSender.this) {
                if (!deliveries.contains(this)) return; // cancelled
                call = http.newCall(request(webhook, lines, video, videoInBox));
                call.enqueue(this);
            }
        }

        @Override
        public void onFailure(Call call, IOException e) {
            retry(e.getClass().getSimpleName(), retryDelayMs);
        }

        @Override
        public void onResponse(Call call, Response response) {
            try (Response r = response) {
                if (r.isSuccessful()) {
                    finish(true);
                } else if (r.code() == 400 && videoInBox) {
                    log.debug("Discord refused the layout; sending a plain message");
                    videoInBox = false;
                    attempt();
                } else if (r.code() == 429 || r.code() >= 500) {
                    retry("HTTP " + r.code(), Math.max(retryDelayMs, retryAfterMs(r)));
                } else {
                    log.warn("Discord refused the clip: HTTP {}", r.code());
                    finish(false);
                }
            }
        }

        private void retry(String reason, long delayMs) {
            synchronized (DiscordSender.this) {
                if (!deliveries.contains(this)) return;
                if (++attempts < MAX_ATTEMPTS) {
                    nextTry = executor.schedule(this::attempt, delayMs, TimeUnit.MILLISECONDS);
                    return;
                }
            }
            log.warn("Could not send the clip to Discord: {}", reason);
            finish(false);
        }

        private void finish(boolean arrived) {
            synchronized (DiscordSender.this) {
                if (!deliveries.remove(this)) return;
            }
            result.accept(arrived);
        }
    }

    private static long retryAfterMs(Response r) {
        try {
            return Math.min(60_000, (long) (Double.parseDouble(r.header("Retry-After", "0")) * 1_000));
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    private Request request(HttpUrl webhook, List<String> lines, @Nullable byte[] video, boolean videoInBox) {
        JsonObject json = new JsonObject();
        JsonObject mentions = new JsonObject();
        mentions.add("parse", new JsonArray()); // never ping anyone
        json.add("allowed_mentions", mentions);
        String text = "### " + String.join("\n", lines);
        HttpUrl.Builder url = webhook.newBuilder().setQueryParameter("wait", "true"); // or errors go unnoticed
        if (videoInBox) {
            // an ordinary embed can't hold a video, a container can
            json.addProperty("flags", IS_COMPONENTS_V2);
            url.setQueryParameter("with_components", "true");
            json.add("components", components(text, video != null));
        } else {
            json.addProperty("content", text);
        }
        String payload = gson.toJson(json);
        RequestBody body = video == null ? RequestBody.create(JSON, payload) : new MultipartBody.Builder()
            .setType(MultipartBody.FORM)
            .addFormDataPart("payload_json", payload)
            .addFormDataPart("file", FILE_NAME, RequestBody.create(MP4, video))
            .build();
        return new Request.Builder().url(url.build()).post(body).build();
    }

    private static JsonArray components(String text, boolean video) {
        JsonArray inside = new JsonArray();
        JsonObject label = component(TEXT);
        label.addProperty("content", text);
        inside.add(label);
        if (video) {
            JsonObject media = new JsonObject();
            media.addProperty("url", "attachment://" + FILE_NAME);
            JsonObject item = new JsonObject();
            item.add("media", media);
            JsonArray items = new JsonArray();
            items.add(item);
            JsonObject gallery = component(GALLERY);
            gallery.add("items", items);
            inside.add(gallery);
        }
        JsonObject container = component(CONTAINER);
        container.addProperty("accent_color", ACCENT_COLOR);
        container.add("components", inside);
        JsonArray components = new JsonArray();
        components.add(container);
        return components;
    }

    private static JsonObject component(int type) {
        JsonObject c = new JsonObject();
        c.addProperty("type", type);
        return c;
    }
}

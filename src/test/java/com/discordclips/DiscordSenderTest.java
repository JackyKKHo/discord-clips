package com.discordclips;

import com.google.gson.Gson;
import com.google.gson.JsonObject;
import okhttp3.MediaType;
import okhttp3.MultipartBody;
import okhttp3.OkHttpClient;
import okhttp3.Protocol;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;
import okhttp3.ResponseBody;
import okio.Buffer;
import org.junit.After;
import org.junit.Test;

import java.io.IOException;
import java.util.ArrayDeque;
import java.util.List;
import java.util.Queue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.*;

public class DiscordSenderTest {

    private static final String URL = "https://discord.com/api/webhooks/1/token";
    private static final byte[] VIDEO = {1, 2, 3};

    private final List<Request> sent = new CopyOnWriteArrayList<>();
    /** status codes to answer with, 0 for a lost connection; then 204 */
    private final Queue<Integer> answers = new ArrayDeque<>();
    private final ScheduledExecutorService executor = Executors.newSingleThreadScheduledExecutor();
    private final DiscordSender sender = new DiscordSender(new Gson(), new OkHttpClient.Builder().addInterceptor(chain -> {
        sent.add(chain.request());
        int code = answers.isEmpty() ? 204 : answers.poll();
        if (code == 0) throw new IOException("lost");
        return new Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(code).message("")
            .body(ResponseBody.create(MediaType.parse("text/plain"), "")).build();
    }).build(), executor);

    {
        sender.retryDelayMs = 1;
    }

    @After
    public void tearDown() {
        executor.shutdownNow();
    }

    private boolean send(byte[] video) throws Exception {
        CompletableFuture<Boolean> result = new CompletableFuture<>();
        sender.send(DiscordSender.parseWebhook(URL), List.of("Zezima died", "<@123> 1 x Bones"), video, result::complete);
        return result.get(5, TimeUnit.SECONDS);
    }

    private static byte[] bytes(RequestBody body) throws IOException {
        Buffer b = new Buffer();
        body.writeTo(b);
        return b.readByteArray();
    }

    private static JsonObject json(Request r) throws IOException {
        RequestBody body = r.body() instanceof MultipartBody ? ((MultipartBody) r.body()).part(0).body() : r.body();
        return new Gson().fromJson(new String(bytes(body), "UTF-8"), JsonObject.class);
    }

    @Test
    public void videoIsInsideTheMessage() throws Exception {
        assertTrue(send(VIDEO));
        assertEquals(1, sent.size());
        assertEquals("true", sent.get(0).url().queryParameter("with_components"));
        assertEquals("true", sent.get(0).url().queryParameter("wait"));
        JsonObject json = json(sent.get(0));
        assertEquals("{\"allowed_mentions\":{\"parse\":[]},\"flags\":32768,\"components\":[{\"type\":17,\"accent_color\":14453248,\"components\":["
            + "{\"type\":10,\"content\":\"### Zezima died\\n<@123> 1 x Bones\"},"
            + "{\"type\":12,\"items\":[{\"media\":{\"url\":\"attachment://clip.mp4\"}}]}]}]}", new com.google.gson.GsonBuilder().disableHtmlEscaping().create().toJson(json));
        MultipartBody.Part file = ((MultipartBody) sent.get(0).body()).part(1);
        assertTrue(file.headers().get("Content-Disposition").contains("filename=\"clip.mp4\""));
        assertArrayEquals(VIDEO, bytes(file.body()));
    }

    @Test
    public void refusedLayoutBecomesAPlainMessage() throws Exception {
        answers.add(400);
        assertTrue(send(VIDEO));
        assertEquals(2, sent.size());
        assertNull(sent.get(1).url().queryParameter("with_components"));
        assertEquals("### Zezima died\n<@123> 1 x Bones", json(sent.get(1)).get("content").getAsString());
        assertEquals("{\"parse\":[]}", json(sent.get(1)).get("allowed_mentions").toString());
        assertArrayEquals(VIDEO, bytes(((MultipartBody) sent.get(1).body()).part(1).body()));
    }

    @Test
    public void withoutAVideoTheTextIsStillSent() throws Exception {
        assertTrue(send(null));
        assertFalse(sent.get(0).body() instanceof MultipartBody);
        assertFalse(json(sent.get(0)).toString().contains("attachment"));
    }

    @Test
    public void temporaryProblemsAreRetried() throws Exception {
        answers.addAll(List.of(0, 429));
        assertTrue(send(VIDEO));
        assertEquals(3, sent.size());
    }

    @Test
    public void givesUpInTheEnd() throws Exception {
        answers.addAll(List.of(500, 500, 500));
        assertFalse(send(VIDEO));
        assertEquals(DiscordSender.MAX_ATTEMPTS, sent.size());
        sent.clear();
        answers.add(404); // deleted webhook
        assertFalse(send(VIDEO));
        assertEquals(1, sent.size());
    }

    @Test
    public void nothingIsSentAfterCancelling() throws Exception {
        sender.retryDelayMs = 200;
        answers.add(500);
        CompletableFuture<Boolean> result = new CompletableFuture<>();
        sender.send(DiscordSender.parseWebhook(URL), List.of("Zezima died"), VIDEO, result::complete);
        Thread.sleep(100);
        sender.cancelAll();
        Thread.sleep(300);
        assertEquals(1, sent.size());
        assertFalse(result.isDone());
        assertTrue("later messages still work", send(VIDEO));
    }

    @Test
    public void onlyDiscordWebhooksAreAccepted() {
        for (String ok : new String[] {URL, " " + URL + "\n", "https://canary.discord.com/api/webhooks/1/t", "https://discordapp.com/api/webhooks/1/t?thread_id=5"}) {
            assertNotNull(ok, DiscordSender.parseWebhook(ok));
        }
        for (String bad : new String[] {"", "hello", "http://discord.com/api/webhooks/1/t", "https://evil.example/api/webhooks/1/t",
            "https://notdiscord.com/api/webhooks/1/t", "https://discord.com.evil.example/api/webhooks/1/t", "https://discord.com/channels/1"}) {
            assertNull(bad, DiscordSender.parseWebhook(bad));
        }
    }
}

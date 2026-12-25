package com.discordclips;

import com.google.common.util.concurrent.ThreadFactoryBuilder;
import com.google.inject.Provides;
import lombok.Value;
import lombok.extern.slf4j.Slf4j;
import net.runelite.api.ChatMessageType;
import net.runelite.api.Client;
import net.runelite.api.Constants;
import net.runelite.api.GameState;
import net.runelite.api.IndexDataBase;
import net.runelite.api.Perspective;
import net.runelite.api.Player;
import net.runelite.api.ScriptID;
import net.runelite.api.coords.LocalPoint;
import net.runelite.api.events.ActorDeath;
import net.runelite.api.events.AreaSoundEffectPlayed;
import net.runelite.api.events.ChatMessage;
import net.runelite.api.events.GameTick;
import net.runelite.api.events.ScriptPreFired;
import net.runelite.api.events.SoundEffectPlayed;
import net.runelite.api.gameval.VarClientID;
import net.runelite.api.gameval.VarbitID;
import net.runelite.client.callback.ClientThread;
import net.runelite.client.chat.ChatMessageManager;
import net.runelite.client.chat.QueuedMessage;
import net.runelite.client.config.ConfigManager;
import net.runelite.client.eventbus.Subscribe;
import net.runelite.client.events.ConfigChanged;
import net.runelite.client.game.ItemManager;
import net.runelite.client.game.ItemStack;
import net.runelite.client.input.KeyManager;
import net.runelite.client.plugins.Plugin;
import net.runelite.client.plugins.PluginDescriptor;
import net.runelite.client.plugins.loottracker.LootReceived;
import net.runelite.client.util.HotkeyListener;
import net.runelite.client.util.QuantityFormatter;
import net.runelite.client.util.Text;
import net.runelite.http.api.loottracker.LootRecordType;
import okhttp3.HttpUrl;

import javax.annotation.Nullable;
import javax.inject.Inject;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

@Slf4j
@PluginDescriptor(
    name = "Discord Clips",
    description = "Posts a 5 second video of your drops, pets, collection log slots, personal bests and deaths to your Discord channel",
    tags = {"clip", "video", "mp4", "loot", "drop", "pet", "collection", "pb", "personal best", "death", "webhook", "replay"}
)
public class DiscordClipsPlugin extends Plugin {

    private static final String COLLECTION_LOG = "New item added to your collection log: ";
    private static final String COLLECTION_LOG_POPUP = "New item:";
    private static final List<String> PET_MESSAGES = List.of(
        "You have a funny feeling like you're being followed",
        "You feel something weird sneaking into your backpack",
        "You have a funny feeling like you would have been followed"
    );
    /** Raids with a "total completion time" announce the completion time as well, which is the one that counts. */
    private static final Pattern PERSONAL_BEST = Pattern.compile("(?i)(?:duration:|subdued in|(?:floor \\d|overall) time:|(?<!total )completion time:|the fractured archive: total completion time:)"
        + " ?(?:@.+?@)?([0-9:]+(?:\\.[0-9]+)?) \\(new personal best\\)");
    /** names what a personal best was for, e.g. "Your Zulrah kill count is: 4" */
    private static final Pattern KILL_COUNT = Pattern.compile("^Your (?:completion count for |subdued |completed )?(.+?) (?:(?:(?:kill|harvest|lap|completion|success) )?count )?is: ?(?:@.+?@)?[0-9,]+");
    /** where the game keeps its sound effects */
    private static final int SOUND_EFFECTS_INDEX = 4;
    /** more different sounds than this in one clip are left out, to keep loading them quick */
    private static final int MAX_EFFECTS = 40;
    private static final int MAX_LISTED_ITEMS = 5;
    /** clips being made or uploaded at once; they take memory, so any more are posted without a video */
    private static final int MAX_CLIPS = 2;

    @Inject
    private Client client;
    @Inject
    private ClientThread clientThread;
    @Inject
    private DiscordClipsConfig config;
    @Inject
    private FrameRecorder recorder;
    @Inject
    private SoundRecorder sounds;
    @Inject
    private DiscordSender sender;
    @Inject
    private ItemManager itemManager;
    @Inject
    private KeyManager keyManager;
    @Inject
    private ChatMessageManager chatMessageManager;

    private HotkeyListener hotkey;
    /** whether the plugin is on; guarded by this */
    private boolean active;
    /** exists while recording; guarded by this */
    private ExecutorService encoder;
    /** replaced whenever recording stops, so clips from before don't count; guarded by this */
    private AtomicInteger clipsInProgress = new AtomicInteger();
    /** what happened during the clip that is still being recorded; guarded by this */
    private List<String> moments;
    /** where clips go, or null while not recording; guarded by this */
    private HttpUrl webhook;
    private boolean popupStarted;
    /** time of a new personal best and what was completed, from the messages of the current game tick; guarded by this */
    private String personalBest, completed;

    @Provides
    DiscordClipsConfig provideConfig(ConfigManager configManager) {
        return configManager.getConfig(DiscordClipsConfig.class);
    }

    @Override
    protected void startUp() {
        hotkey = new HotkeyListener(config::hotkey) {
            @Override
            public void hotkeyPressed() {
                clientThread.invoke(() -> {
                    if (client.getGameState() != GameState.LOGGED_IN) return;
                    if (DiscordSender.parseWebhook(config.webhook()) == null) say("Set your Discord webhook URL in the plugin's settings first.");
                    else clip("Clip from " + playerName());
                });
            }
        };
        keyManager.registerKeyListener(hotkey);
        synchronized (this) {
            active = true;
            restartRecording();
        }
    }

    @Override
    protected void shutDown() {
        keyManager.unregisterKeyListener(hotkey);
        synchronized (this) {
            active = false;
            stopRecording();
        }
        popupStarted = false;
    }

    @Subscribe
    public void onConfigChanged(ConfigChanged e) {
        if (DiscordClipsConfig.GROUP.equals(e.getGroup()) && "webhook".equals(e.getKey())) {
            restartRecording(); // nothing meant for the old channel may reach the new one, or the other way around
        }
    }

    private synchronized void restartRecording() {
        stopRecording();
        // settings can also change on another thread, just after the plugin was turned off
        webhook = active ? DiscordSender.parseWebhook(config.webhook()) : null;
        if (webhook == null) return;
        encoder = Executors.newSingleThreadExecutor(
            new ThreadFactoryBuilder().setNameFormat("discord-clips-video").setDaemon(true).setPriority(Thread.MIN_PRIORITY).build());
        recorder.start();
    }

    private void stopRecording() {
        if (webhook == null) return;
        webhook = null;
        encoder.shutdownNow();
        recorder.stop();
        sounds.clear();
        sender.cancelAll();
        moments = null;
        personalBest = completed = null;
        clipsInProgress = new AtomicInteger();
    }

    @Subscribe
    public void onLootReceived(LootReceived e) {
        if (!config.loot()) return;
        List<Drop> drops = new ArrayList<>();
        long total = 0;
        for (ItemStack i : e.getItems()) {
            Drop d = new Drop(itemManager.getItemComposition(i.getId()).getName(), i.getQuantity(), itemManager.getItemPrice(i.getId()) * i.getQuantity());
            drops.add(d);
            total += d.value;
        }
        if (total < config.minLootValue()) return;
        // no other player's name leaves the game in text
        String source = e.getType() == LootRecordType.PLAYER ? "another player" : e.getName();
        clip(playerName() + " got loot from " + source + "\n" + describe(drops, total));
    }

    static String describe(List<Drop> drops, long total) {
        List<Drop> sorted = new ArrayList<>(drops);
        sorted.sort((a, b) -> Long.compare(b.value, a.value));
        StringBuilder s = new StringBuilder();
        for (Drop d : sorted.subList(0, Math.min(MAX_LISTED_ITEMS, sorted.size()))) {
            s.append(QuantityFormatter.formatNumber(d.quantity)).append(" x ").append(d.name)
                .append(" (").append(QuantityFormatter.quantityToStackSize(d.value)).append(")\n");
        }
        if (sorted.size() > MAX_LISTED_ITEMS) s.append("and ").append(sorted.size() - MAX_LISTED_ITEMS).append(" more\n");
        return s.append("**Total: ").append(QuantityFormatter.formatNumber(total)).append(" gp**").toString();
    }

    @Subscribe
    public void onChatMessage(ChatMessage e) {
        // Chambers of Xeric times are friends chat notifications
        if (e.getType() != ChatMessageType.GAMEMESSAGE && e.getType() != ChatMessageType.SPAM && e.getType() != ChatMessageType.FRIENDSCHATNOTIFICATION) return;
        String message = Text.removeTags(e.getMessage());
        findPersonalBest(message);
        if (config.pets() && PET_MESSAGES.stream().anyMatch(message::startsWith)) {
            clip(playerName() + " got a pet!");
        } else if (config.collectionLog() && message.startsWith(COLLECTION_LOG) && client.getVarbitValue(VarbitID.OPTION_COLLECTION_NEW_ITEM) == 1) {
            // with any other value there is a popup as well, see below
            collectionLog(message.substring(COLLECTION_LOG.length()));
        }
    }

    private synchronized void findPersonalBest(String message) {
        if (webhook == null) return;
        Matcher time = PERSONAL_BEST.matcher(message), count = KILL_COUNT.matcher(message);
        while (time.find()) personalBest = time.group(1); // the last one is the overall time
        if (count.find()) completed = count.group(1);
    }

    /** The time and the kill count come in either order, so wait for both. */
    @Subscribe
    public synchronized void onGameTick(GameTick e) {
        if (personalBest != null && config.personalBests()) {
            clip(playerName() + " got a new personal best" + (completed == null ? "" : " at " + completed) + "\n**" + personalBest + "**");
        }
        personalBest = completed = null;
    }

    @Subscribe
    public void onScriptPreFired(ScriptPreFired e) {
        if (e.getScriptId() == ScriptID.NOTIFICATION_START) {
            popupStarted = true;
        } else if (e.getScriptId() == ScriptID.NOTIFICATION_DELAY && popupStarted) {
            popupStarted = false;
            String text = Text.removeTags(client.getVarcStrValue(VarClientID.NOTIFICATION_MAIN));
            if (config.collectionLog() && "Collection log".equalsIgnoreCase(client.getVarcStrValue(VarClientID.NOTIFICATION_TITLE)) && text.startsWith(COLLECTION_LOG_POPUP)) {
                collectionLog(text.substring(COLLECTION_LOG_POPUP.length()));
            }
        }
    }

    private void collectionLog(String item) {
        clip(playerName() + " filled a collection log slot\n" + item.trim());
    }

    @Subscribe
    public void onActorDeath(ActorDeath e) {
        if (config.deaths() && e.getActor() == client.getLocalPlayer()) clip(playerName() + " died");
    }

    // after plugins that mute sounds
    @Subscribe(priority = -1)
    public void onSoundEffectPlayed(SoundEffectPlayed e) {
        if (!e.isConsumed()) sound(e.getSoundId(), e.getDelay(), 1);
    }

    @Subscribe(priority = -1)
    public void onAreaSoundEffectPlayed(AreaSoundEffectPlayed e) {
        Player p = client.getLocalPlayer();
        if (e.isConsumed() || p == null) return;
        // quieter with distance, like in the game
        LocalPoint here = p.getLocalLocation(), there = LocalPoint.fromScene(e.getSceneX(), e.getSceneY(), p.getWorldView());
        int distance = Math.max(0, Math.abs(here.getX() - there.getX()) + Math.abs(here.getY() - there.getY()) - Perspective.LOCAL_TILE_SIZE);
        int range = Math.max(1, e.getRange() * Perspective.LOCAL_TILE_SIZE);
        if (distance < range) sound(e.getSoundId(), e.getDelay(), 1 - (double) distance / range);
    }

    private synchronized void sound(int id, int delay, double volume) {
        if (webhook != null && config.sound()) sounds.played(id, FrameRecorder.now() + (long) delay * Constants.CLIENT_TICK_LENGTH, volume);
    }

    private String playerName() {
        Player p = client.getLocalPlayer();
        return p == null || p.getName() == null ? "You" : p.getName();
    }

    /** Posts a clip of now. A drop can also be a pet and a collection log slot: moments close together share a clip. */
    private synchronized void clip(String moment) {
        if (moments != null) {
            if (!moments.contains(moment)) moments.add(moment);
            return;
        }
        CompletableFuture<List<ClipFrame>> frames = recorder.collect();
        if (frames == null) return;
        moments = new ArrayList<>(List.of(moment));
        AtomicInteger inProgress = clipsInProgress;
        frames.thenAccept(f -> makeVideo(f, inProgress));
    }

    private synchronized void makeVideo(List<ClipFrame> frames, AtomicInteger inProgress) {
        if (inProgress != clipsInProgress) return; // stopped meanwhile
        List<String> lines = moments;
        moments = null;
        List<ClipFrame> toEncode = inProgress.incrementAndGet() <= MAX_CLIPS ? frames : List.of();
        List<SoundRecorder.Played> played = toEncode.isEmpty() || !config.sound() ? List.of()
            : sounds.between(toEncode.get(0).getTimestamp(), toEncode.get(toEncode.size() - 1).getTimestamp());
        if (played.isEmpty()) encode(lines, toEncode, played, Map.of(), inProgress);
        else clientThread.invoke(() -> {
            if (isCurrent(inProgress)) encode(lines, toEncode, played, loadEffects(played), inProgress);
        });
    }

    private synchronized boolean isCurrent(AtomicInteger inProgress) {
        return inProgress == clipsInProgress;
    }

    private Map<Integer, byte[]> loadEffects(List<SoundRecorder.Played> played) {
        Map<Integer, byte[]> effects = new HashMap<>();
        try {
            IndexDataBase index = client.getIndex(SOUND_EFFECTS_INDEX);
            int[] ids = played.stream().mapToInt(SoundRecorder.Played::getId).distinct().limit(MAX_EFFECTS).toArray();
            for (int id : ids) {
                int[] files = index.getFileIds(id);
                byte[] data = files == null || files.length == 0 ? null : index.loadData(id, files[0]);
                if (data != null) effects.put(id, data);
            }
        } catch (RuntimeException e) {
            log.warn("Failed to load the clip's sound effects", e); // better a silent clip than none
        }
        return effects;
    }

    private synchronized void encode(List<String> lines, List<ClipFrame> frames, List<SoundRecorder.Played> played, Map<Integer, byte[]> effects, AtomicInteger inProgress) {
        if (inProgress != clipsInProgress) return;
        ExecutorService encoder = this.encoder;
        encoder.execute(() -> {
            byte[] video = null;
            try {
                short[] sound = effects.isEmpty() ? new short[0]
                    : SoundRecorder.mix(played, effects, frames.get(0).getTimestamp(), frames.get(frames.size() - 1).getTimestamp(), encoder::isShutdown);
                video = Mp4Encoder.encode(frames, DiscordSender.MAX_VIDEO_BYTES, sound, encoder::isShutdown);
            } catch (RuntimeException e) {
                log.warn("Failed to make the video", e);
            }
            send(lines, video, inProgress);
        });
    }

    private synchronized void send(List<String> lines, @Nullable byte[] video, AtomicInteger inProgress) {
        if (inProgress != clipsInProgress) return;
        sender.send(webhook, lines, video, arrived -> {
            inProgress.decrementAndGet();
            if (!arrived) say("Your clip could not be sent to Discord. Check the webhook URL in the plugin's settings.");
        });
    }

    private void say(String message) {
        chatMessageManager.queue(QueuedMessage.builder().type(ChatMessageType.CONSOLE).runeLiteFormattedMessage("Discord Clips: " + message).build());
    }

    @Value
    static class Drop {
        String name;
        int quantity;
        long value;
    }
}

package com.discordclips;

import net.runelite.api.ChatMessageType;
import net.runelite.api.Client;
import net.runelite.api.GameState;
import net.runelite.api.ItemComposition;
import net.runelite.api.NPC;
import net.runelite.api.Player;
import net.runelite.api.ScriptID;
import net.runelite.api.events.ActorDeath;
import net.runelite.api.events.ChatMessage;
import net.runelite.api.events.GameTick;
import net.runelite.api.events.ScriptPreFired;
import net.runelite.api.gameval.VarClientID;
import net.runelite.api.gameval.VarbitID;
import net.runelite.client.callback.ClientThread;
import net.runelite.client.chat.ChatMessageManager;
import net.runelite.client.events.ConfigChanged;
import net.runelite.client.game.ItemManager;
import net.runelite.client.game.ItemStack;
import net.runelite.client.input.KeyManager;
import net.runelite.client.plugins.loottracker.LootReceived;
import net.runelite.http.api.loottracker.LootRecordType;
import net.runelite.api.IndexDataBase;
import net.runelite.api.WorldView;
import net.runelite.api.coords.LocalPoint;
import net.runelite.api.events.AreaSoundEffectPlayed;
import net.runelite.api.events.SoundEffectPlayed;
import java.util.ArrayList;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.Spy;
import org.mockito.junit.MockitoJUnitRunner;

import java.util.List;
import java.util.concurrent.CompletableFuture;

import static org.junit.Assert.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.after;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@RunWith(MockitoJUnitRunner.Silent.class)
public class DiscordClipsPluginEventsTest {

    @Mock
    private Client client;
    @Mock
    private ClientThread clientThread;
    @Mock
    private DiscordClipsConfig config;
    @Mock
    private FrameRecorder recorder;
    @Mock
    private DiscordSender sender;
    @Mock
    private ItemManager itemManager;
    @Mock
    private KeyManager keyManager;
    @Mock
    private ChatMessageManager chatMessageManager;
    @Spy
    private SoundRecorder sounds = new SoundRecorder();
    @InjectMocks
    private DiscordClipsPlugin plugin;

    private final Player me = mock(Player.class);
    private CompletableFuture<List<ClipFrame>> collected = new CompletableFuture<>();

    @Before
    public void setUp() {
        when(config.webhook()).thenReturn("https://discord.com/api/webhooks/1/token");
        when(config.loot()).thenReturn(true);
        when(config.pets()).thenReturn(true);
        when(config.deaths()).thenReturn(true);
        when(config.collectionLog()).thenReturn(true);
        when(config.minLootValue()).thenReturn(1_000);
        when(me.getName()).thenReturn("Zezima");
        when(client.getLocalPlayer()).thenReturn(me);
        when(client.getGameState()).thenReturn(GameState.LOGGED_IN);
        when(recorder.collect()).thenAnswer(i -> collected);
        ItemComposition bones = mock(ItemComposition.class);
        when(bones.getName()).thenReturn("Bones");
        when(itemManager.getItemComposition(anyInt())).thenReturn(bones);
        when(itemManager.getItemPrice(anyInt())).thenReturn(100L);
        plugin.startUp();
    }

    @After
    public void tearDown() {
        plugin.shutDown();
    }

    @SuppressWarnings("unchecked")
    private String sent() {
        collected.complete(TestFrames.scene(0, 32, 18, 5));
        ArgumentCaptor<List<String>> lines = ArgumentCaptor.forClass(List.class);
        ArgumentCaptor<byte[]> video = ArgumentCaptor.forClass(byte[].class);
        verify(sender, timeout(5_000)).send(any(), lines.capture(), video.capture(), any());
        assertNotNull("video", video.getValue());
        return String.join("\n", lines.getValue());
    }

    private void chat(String message) {
        ChatMessage e = new ChatMessage();
        e.setType(ChatMessageType.GAMEMESSAGE);
        e.setMessage(message);
        plugin.onChatMessage(e);
    }

    private static LootReceived loot(LootRecordType type, int quantity) {
        return new LootReceived("Vorkath", 1, type, List.of(new ItemStack(526, quantity)), 1, null);
    }

    @Test
    public void valuableLoot() {
        plugin.onLootReceived(loot(LootRecordType.NPC, 25));
        assertEquals("Zezima got loot from Vorkath\n25 x Bones (2,500)\n**Total: 2,500 gp**", sent());
    }

    @Test
    public void playersAreNotNamed() {
        plugin.onLootReceived(loot(LootRecordType.PLAYER, 25));
        assertTrue(sent().startsWith("Zezima got loot from another player\n"));
    }

    @Test
    public void nothingToClip() {
        plugin.onLootReceived(loot(LootRecordType.NPC, 9));
        when(config.loot()).thenReturn(false);
        plugin.onLootReceived(loot(LootRecordType.NPC, 99));
        chat("You have a funny feeling about this place");
        plugin.onActorDeath(new ActorDeath(mock(NPC.class)));
        when(config.deaths()).thenReturn(false);
        plugin.onActorDeath(new ActorDeath(me));
        ChatMessage fake = new ChatMessage();
        fake.setType(ChatMessageType.PUBLICCHAT);
        fake.setMessage("You have a funny feeling like you're being followed");
        plugin.onChatMessage(fake);
        verify(recorder, never()).collect();
    }

    @Test
    public void momentsCloseTogetherShareAClip() {
        when(client.getVarbitValue(VarbitID.OPTION_COLLECTION_NEW_ITEM)).thenReturn(1);
        plugin.onLootReceived(loot(LootRecordType.NPC, 25));
        chat("<col=ff0000>You have a funny feeling like you're being followed.</col>");
        chat("New item added to your collection log: <col=ff0000>Vorki</col>");
        chat("New item added to your collection log: <col=ff0000>Vorki</col>");
        String text = sent();
        assertTrue(text, text.endsWith("gp**\nZezima got a pet!\nZezima filled a collection log slot\nVorki"));
        collected = new CompletableFuture<>();
        plugin.onActorDeath(new ActorDeath(me));
        verify(recorder, org.mockito.Mockito.times(2)).collect();
    }

    @Test
    public void collectionLogPopupCountsOnce() {
        when(client.getVarbitValue(VarbitID.OPTION_COLLECTION_NEW_ITEM)).thenReturn(3); // chat and popup
        when(client.getVarcStrValue(VarClientID.NOTIFICATION_TITLE)).thenReturn("Collection log");
        when(client.getVarcStrValue(VarClientID.NOTIFICATION_MAIN)).thenReturn("New item:<br><col=ffffff>Vorki</col>");
        chat("New item added to your collection log: Vorki");
        verify(recorder, never()).collect();
        plugin.onScriptPreFired(new ScriptPreFired(ScriptID.NOTIFICATION_DELAY));
        verify(recorder, never()).collect();
        plugin.onScriptPreFired(new ScriptPreFired(ScriptID.NOTIFICATION_START));
        plugin.onScriptPreFired(new ScriptPreFired(ScriptID.NOTIFICATION_DELAY));
        assertEquals("Zezima filled a collection log slot\nVorki", sent());
    }

    @Test
    public void tooFewFramesStillSendsTheText() {
        plugin.onActorDeath(new ActorDeath(me));
        collected.complete(List.of());
        verify(sender, timeout(5_000)).send(any(), any(), isNull(), any());
    }

    @Test
    public void nothingIsRecordedWithoutAWebhook() {
        verify(recorder).start();
        when(config.webhook()).thenReturn("nonsense");
        ConfigChanged e = new ConfigChanged();
        e.setGroup("discord-clips");
        e.setKey("webhook");
        plugin.onConfigChanged(e);
        verify(recorder).stop();
        verify(recorder).start(); // not again
        plugin.onConfigChanged(e);
        verify(recorder).stop(); // nothing left to stop
    }

    @Test
    public void triggersWhileNotRecordingDoNotBlockLaterClips() {
        collected = null;
        plugin.onActorDeath(new ActorDeath(me));
        collected = new CompletableFuture<>();
        plugin.onActorDeath(new ActorDeath(me));
        assertEquals("Zezima died", sent());
    }

    @SuppressWarnings("unchecked")
    @Test
    public void clipsInProgressAreLimitedUntilTheyAreUploaded() {
        for (int i = 0; i < 4; i++) {
            collected = new CompletableFuture<>();
            plugin.onActorDeath(new ActorDeath(me));
            collected.complete(TestFrames.scene(0, 32, 18, 5));
        }
        ArgumentCaptor<byte[]> video = ArgumentCaptor.forClass(byte[].class);
        ArgumentCaptor<java.util.function.Consumer<Boolean>> done = ArgumentCaptor.forClass(java.util.function.Consumer.class);
        verify(sender, timeout(5_000).times(4)).send(any(), any(), video.capture(), done.capture());
        assertNotNull(video.getAllValues().get(1));
        assertNull(video.getAllValues().get(2));
        assertNull(video.getAllValues().get(3));
        done.getAllValues().forEach(d -> d.accept(true));
        collected = new CompletableFuture<>();
        plugin.onActorDeath(new ActorDeath(me));
        collected.complete(TestFrames.scene(0, 32, 18, 5));
        verify(sender, timeout(5_000).times(5)).send(any(), any(), video.capture(), any());
        assertNotNull(video.getValue());
    }

    @Test
    public void removingTheWebhookDuringAClipDoesNotBlockLaterOnes() {
        plugin.onActorDeath(new ActorDeath(me)); // never completes, as the recorder stops
        ConfigChanged e = new ConfigChanged();
        e.setGroup("discord-clips");
        e.setKey("webhook");
        when(config.webhook()).thenReturn("");
        plugin.onConfigChanged(e);
        when(config.webhook()).thenReturn("https://discord.com/api/webhooks/2/token");
        plugin.onConfigChanged(e);
        verify(sender).cancelAll();
        CompletableFuture<List<ClipFrame>> old = collected;
        collected = new CompletableFuture<>();
        plugin.onActorDeath(new ActorDeath(me));
        old.complete(TestFrames.scene(0, 32, 18, 5)); // for the old channel: must go nowhere
        assertEquals("Zezima died", sent());
        verify(sender).send(org.mockito.ArgumentMatchers.eq(DiscordSender.parseWebhook("https://discord.com/api/webhooks/2/token")), any(), any(), any());
    }

    @Test
    public void lateSettingsChangeDoesNotRecordWhileOff() {
        plugin.shutDown();
        ConfigChanged e = new ConfigChanged();
        e.setGroup("discord-clips");
        e.setKey("webhook");
        plugin.onConfigChanged(e);
        verify(recorder).start();
        plugin.startUp();
        verify(recorder, org.mockito.Mockito.times(2)).start();
    }

    @Test
    public void nothingIsSentAfterTurningThePluginOff() {
        plugin.onActorDeath(new ActorDeath(me));
        plugin.shutDown();
        collected.complete(TestFrames.scene(0, 32, 18, 5));
        verify(sender, after(300).never()).send(any(), any(), any(), any());
    }

    @Test
    public void longLootIsShortened() {
        List<DiscordClipsPlugin.Drop> drops = new java.util.ArrayList<>();
        for (int i = 1; i <= 7; i++) drops.add(new DiscordClipsPlugin.Drop("Item " + i, i, i * 1_000_000L));
        String text = DiscordClipsPlugin.describe(drops, 28_000_000);
        assertTrue(text, text.startsWith("7 x Item 7 (7,000K)\n") || text.startsWith("7 x Item 7 (7M)\n"));
        assertTrue(text, text.endsWith("and 2 more\n**Total: 28,000,000 gp**"));
    }

    private void assertPersonalBest(String expected, String... messages) {
        when(config.personalBests()).thenReturn(true);
        for (String m : messages) chat(m);
        plugin.onGameTick(new GameTick());
        assertEquals(expected, sent());
    }

    @Test
    public void personalBest() {
        assertPersonalBest("Zezima got a new personal best at Zulrah\n**1:01.20**",
            "Your Zulrah kill count is: <col=ff0000>4</col>.", "Fight duration: <col=ff0000>1:01.20</col> (new personal best).");
    }

    @Test
    public void personalBestBeforeTheKillCount() {
        assertPersonalBest("Zezima got a new personal best at Theatre of Blood\n**17:00**",
            "Theatre of Blood completion time: <col=ff0000>17:00</col> (new personal best)", "Your completed Theatre of Blood count is: <col=ff0000>73</col>.");
    }

    @Test
    public void personalBestLap() {
        assertPersonalBest("Zezima got a new personal best at Prifddinas Agility Course\n**1:01**",
            "Your Prifddinas Agility Course lap count is: @mes_hl_red@2</col>.", "Lap duration: @mes_hl_red@1:01</col> (new personal best).");
    }

    @Test
    public void personalBestWithoutAKillCount() {
        assertPersonalBest("Zezima got a new personal best\n**5:03**",
            "Floor 5 time: <col=ff0000>1:47</col> (new personal best)<br>Overall time: <col=ff0000>5:03</col> (new personal best)");
    }

    @Test
    public void personalBestInARaid() {
        ChatMessage raid = new ChatMessage();
        raid.setType(ChatMessageType.FRIENDSCHATNOTIFICATION);
        raid.setMessage("<col=ef20ff>Congratulations - your raid is complete!</col><br>Team size: <col=ff0000>24+ players</col> Duration:</col> <col=ff0000>37:04.20</col> (new personal best)</col>>");
        plugin.onChatMessage(raid);
        assertPersonalBest("Zezima got a new personal best at Chambers of Xeric\n**37:04.20**", "Your completed Chambers of Xeric count is: <col=ff0000>51</col>.");
    }

    @Test
    public void noClipWithoutANewPersonalBest() {
        when(config.personalBests()).thenReturn(true);
        chat("Your Zulrah kill count is: <col=ff0000>4</col>.");
        chat("Fight duration: <col=ff0000>2:01</col>. Personal best: 1:01");
        plugin.onGameTick(new GameTick());
        when(config.personalBests()).thenReturn(false);
        chat("Fight duration: <col=ff0000>1:00</col> (new personal best)");
        plugin.onGameTick(new GameTick());
        when(config.personalBests()).thenReturn(true);
        plugin.onGameTick(new GameTick());
        ChatMessage fake = new ChatMessage();
        fake.setType(ChatMessageType.PUBLICCHAT);
        fake.setMessage("1:00 (new personal best)");
        plugin.onChatMessage(fake);
        plugin.onGameTick(new GameTick());
        verify(recorder, never()).collect();
    }

    @Test
    public void totalCompletionTimeIsNotTheRaidTime() {
        assertPersonalBest("Zezima got a new personal best at Theatre of Blood\n**17:00**",
            "Theatre of Blood completion time: <col=ff0000>17:00</col> (new personal best)",
            "Theatre of Blood total completion time: <col=ff0000>21:30</col> (new personal best)",
            "Your completed Theatre of Blood count is: <col=ff0000>73</col>.");
    }

    @Test
    public void personalBestIsForgottenWhenTheWebhookChanges() {
        when(config.personalBests()).thenReturn(true);
        chat("Fight duration: <col=ff0000>1:00</col> (new personal best)");
        when(config.webhook()).thenReturn("https://discord.com/api/webhooks/2/token");
        ConfigChanged e = new ConfigChanged();
        e.setGroup("discord-clips");
        e.setKey("webhook");
        plugin.onConfigChanged(e);
        plugin.onGameTick(new GameTick());
        verify(recorder, never()).collect();
    }

    private byte[] videoAfter(SoundEffectPlayed sound) {
        IndexDataBase index = mock(IndexDataBase.class);
        when(client.getIndex(4)).thenReturn(index);
        when(index.getFileIds(77)).thenReturn(new int[] {0});
        when(index.loadData(77, 0)).thenReturn(SoundRecorderTest.tone(1, 440, 50, 8_000, 0));
        doAnswer(i -> {
            ((Runnable) i.getArgument(0)).run();
            return null;
        }).when(clientThread).invoke(any(Runnable.class));
        long now = FrameRecorder.now();
        plugin.onSoundEffectPlayed(sound);
        plugin.onActorDeath(new ActorDeath(me));
        List<ClipFrame> frames = new ArrayList<>();
        FrameCompressor c = new FrameCompressor();
        for (int i = 0; i < 5; i++) frames.add(c.compress(new int[32 * 18], 32, 18, now + i * 100));
        collected.complete(frames);
        ArgumentCaptor<byte[]> video = ArgumentCaptor.forClass(byte[].class);
        verify(sender, timeout(5_000)).send(any(), any(), video.capture(), any());
        return video.getValue();
    }

    private static SoundEffectPlayed soundEffect() {
        SoundEffectPlayed e = new SoundEffectPlayed(null);
        e.setSoundId(77);
        return e;
    }

    private static boolean hasSound(byte[] mp4) {
        return new String(mp4, java.nio.charset.StandardCharsets.ISO_8859_1).contains("dfLa");
    }

    @Test
    public void soundIsAddedWhenTurnedOn() {
        when(config.sound()).thenReturn(true);
        assertTrue(hasSound(videoAfter(soundEffect())));
    }

    @Test
    public void noSoundByDefault() {
        assertFalse(hasSound(videoAfter(soundEffect())));
        assertEquals(0, sounds.between(0, Long.MAX_VALUE).size());
    }

    @Test
    public void soundsMutedByOtherPluginsStayMuted() {
        when(config.sound()).thenReturn(true);
        SoundEffectPlayed e = soundEffect();
        e.consume();
        assertFalse(hasSound(videoAfter(e)));
    }

    @Test
    public void aClipIsStillMadeWhenSoundsCantBeLoaded() {
        when(config.sound()).thenReturn(true);
        SoundEffectPlayed e = soundEffect();
        e.setSoundId(78); // the mock has no data for it
        assertFalse(hasSound(videoAfter(e)));
    }

    @Test
    public void areaSoundsGetQuieterWithDistance() {
        when(config.sound()).thenReturn(true);
        WorldView world = mock(WorldView.class);
        when(me.getWorldView()).thenReturn(world);
        LocalPoint here = LocalPoint.fromScene(50, 50, world);
        when(me.getLocalLocation()).thenReturn(here);
        for (int x : new int[] {50, 51, 56, 61, 90}) {
            AreaSoundEffectPlayed e = new AreaSoundEffectPlayed(null);
            e.setSoundId(77);
            e.setSceneX(x);
            e.setSceneY(50);
            e.setRange(10);
            plugin.onAreaSoundEffectPlayed(e);
        }
        List<SoundRecorder.Played> heard = sounds.between(0, Long.MAX_VALUE);
        assertEquals(3, heard.size());
        assertEquals(1, heard.get(0).getVolume(), 0);
        assertEquals(1, heard.get(1).getVolume(), 0);
        assertEquals(0.5, heard.get(2).getVolume(), 0.001);
    }
}

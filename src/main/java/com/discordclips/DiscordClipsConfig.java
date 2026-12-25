package com.discordclips;

import net.runelite.client.config.Config;
import net.runelite.client.config.ConfigGroup;
import net.runelite.client.config.ConfigItem;
import net.runelite.client.config.ConfigSection;
import net.runelite.client.config.Keybind;
import net.runelite.client.config.Range;
import net.runelite.client.config.Units;

@ConfigGroup(DiscordClipsConfig.GROUP)
public interface DiscordClipsConfig extends Config {

    String GROUP = "discord-clips";

    @ConfigItem(
        keyName = "webhook",
        name = "Discord webhook URL",
        description = "Where clips are posted. In Discord: Channel settings > Integrations > Webhooks > Copy Webhook URL.<br/>" +
            "Nothing is recorded or sent while this is empty.",
        warning = "This feature submits your IP address to a 3rd-party server not controlled or verified by RuneLite developers",
        secret = true,
        position = 0
    )
    default String webhook() {
        return "";
    }

    @ConfigSection(name = "Clip these moments", description = "What to post a clip of", position = 1)
    String momentsSection = "moments";

    @ConfigItem(keyName = "loot", name = "Valuable loot", description = "Loot worth at least the minimum value.<br/>Needs RuneLite's Loot Tracker plugin, which is on by default.", section = momentsSection, position = 0)
    default boolean loot() {
        return true;
    }

    @ConfigItem(keyName = "minLootValue", name = "Minimum loot value", description = "Total Grand Exchange value of the loot", section = momentsSection, position = 1)
    @Units(" gp")
    default int minLootValue() {
        return 1_000_000;
    }

    @ConfigItem(keyName = "collectionLog", name = "Collection log", description = "New collection log items.<br/>Needs the game setting 'Collection log - New addition notification' to be on.", section = momentsSection, position = 2)
    default boolean collectionLog() {
        return true;
    }

    @ConfigItem(keyName = "pets", name = "Pets", description = "Getting a pet, also as a duplicate", section = momentsSection, position = 3)
    default boolean pets() {
        return true;
    }

    @ConfigItem(keyName = "personalBests", name = "Personal bests", description = "New personal best times, such as boss kills, raids and agility laps", section = momentsSection, position = 4)
    default boolean personalBests() {
        return true;
    }

    @ConfigItem(keyName = "deaths", name = "Deaths", description = "Your own deaths", section = momentsSection, position = 5)
    default boolean deaths() {
        return true;
    }

    @ConfigItem(keyName = "hotkey", name = "Clip that hotkey", description = "Posts a clip of the last few seconds whenever you press this", section = momentsSection, position = 6)
    default Keybind hotkey() {
        return Keybind.NOT_SET;
    }

    @ConfigSection(name = "Video", description = "How clips look and sound", position = 2)
    String videoSection = "video";

    @ConfigItem(keyName = "chatPrivacy", name = "Chat", description = "Removes the chat box and split private messages from clips and fills the area with colours from around it", section = videoSection, position = 0)
    default ChatPrivacy chatPrivacy() {
        return ChatPrivacy.HIDE_ALL;
    }

    @ConfigItem(keyName = "fps", name = "Frame rate", description = "Frames per second. Higher is smoother, but every recorded frame costs your GPU and memory a little:<br/>lower it if the game stutters. Very large game windows are recorded at a lower rate.", section = videoSection, position = 1)
    @Range(min = 10, max = FrameRecorder.MAX_FPS)
    @Units(" fps")
    default int fps() {
        return 30;
    }

    @ConfigItem(keyName = "maxWidth", name = "Maximum width", description = "Wider game windows are scaled down to this. Wider is sharper, but uses more memory and larger files.", section = videoSection, position = 2)
    @Range(min = 320, max = 1280)
    @Units(Units.PIXELS)
    default int maxWidth() {
        return 800;
    }

    @ConfigItem(keyName = "sound", name = "Game sound", description = "Adds the game's sound effects to clips, but no music.<br/>The game's own sound effects have to be turned on.", section = videoSection, position = 3)
    default boolean sound() {
        return false;
    }
}

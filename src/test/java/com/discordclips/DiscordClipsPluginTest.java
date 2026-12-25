package com.discordclips;

import net.runelite.client.RuneLite;
import net.runelite.client.externalplugins.ExternalPluginManager;

/** Starts RuneLite with the plugin: {@code ./gradlew run} */
public class DiscordClipsPluginTest {

    public static void main(String[] args) throws Exception {
        ExternalPluginManager.loadBuiltin(DiscordClipsPlugin.class);
        RuneLite.main(args);
    }
}

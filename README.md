# Discord Clips

Posts a 5 second video of your best (and worst) moments straight to your Discord channel: 4 seconds before it
happened and 1 second after. The video plays right inside the message. No recording software needed.

## What gets clipped

- **Valuable loot**, from a value you choose (1M by default)
- **Collection log** slots
- **Pets**
- **Personal bests**: new best times that the game announces, such as boss kills, raids and agility laps
- **Deaths**
- **Anything else**, when you press the *Clip that* hotkey

Things that happen together, such as a drop that also fills a collection log slot, share one clip.

## Setup

1. In Discord, open your channel's settings, then **Integrations > Webhooks > New Webhook > Copy Webhook URL**.
   You need the *Manage Webhooks* permission, so use your own server if you're not an admin.
2. Paste it into **Discord webhook URL** in the plugin's settings.
3. Optional: set the *Clip that* hotkey and press it in game to see if it works.

For collection log clips, the game setting *Collection log - New addition notification* has to be on. Loot comes from
RuneLite's *Loot Tracker* plugin, which is on by default.

## Privacy

- Clips go only to your own webhook, and nothing is recorded until you set one. Discord sees your IP address, as with
  anything you do there.
- The last few seconds are kept in memory only. Nothing is written to disk.
- The chat box and split private messages are **removed** unless you change *Chat*. The area is filled with colours from
  the scene around it, not a blur of the text, so nothing can be read back.
- Nothing is recorded on the login, welcome and bank PIN screens, and opening one of them drops what was
  recorded before it. (A clip that was already triggered is still posted.)
- Like in a screenshot, other players' names and your overlays can be visible.

## Performance

| | |
| --- | --- |
| Memory | About 10 MB in calm scenes, 50 MB when the camera never stops moving, never more than 64 MB. A clip that is being made keeps its own frames until it is done (at most two at a time). |
| Processor | Around 5 ms for each recorded frame, on a low-priority background thread |
| Graphics card | Every recorded frame is read back from the GPU at full size, like a screenshot, 30 times a second. Windows above about 2560 x 1440 are recorded at a lower rate to keep the game smooth. |

If your game stutters, lower *Frame rate* first; *Maximum width* saves memory. When a scene is too busy for the memory limit, the clip
gets less smooth instead of shorter.

Clips have no sound.

## How it works

Everything is plain Java, without extra libraries or programs.

- `FrameRecorder` asks RuneLite for frames, scales them down, hides chat and keeps the last 5 seconds.
- `FrameCompressor` / `FrameReader` store frames losslessly as differences to the frame before.
- `H264Encoder` / `Cavlc` make the video (H.264 Constrained Baseline), `Mp4Encoder` wraps it in an MP4 and lowers the
  quality if it would be over 8 MB.
- `DiscordSender` posts it, and tries again if the connection drops or Discord is busy.

`./gradlew run` starts RuneLite with the plugin and `./gradlew test` runs the tests. With `FFMPEG=<path to ffmpeg>`, the
tests also check that a real decoder shows every pixel exactly as the encoder intended.

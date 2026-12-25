package com.discordclips;

import lombok.Getter;
import lombok.RequiredArgsConstructor;
import javax.annotation.Nullable;

/** One recorded frame, losslessly compressed by {@link FrameCompressor} and read back by {@link FrameReader}. */
@Getter
@RequiredArgsConstructor
class ClipFrame {
    /** always even */
    private final int width, height;
    private final byte[] data;
    /** the frame that this one stores its differences to, or null if it stands on its own */
    @Nullable
    private final ClipFrame previous;
    /** capture time in milliseconds, see {@link FrameRecorder#now()} */
    private final long timestamp;

    boolean isKey() {
        return previous == null;
    }

    /** size of a frame in the video format used throughout: full-size brightness, then half-size colour (YUV 4:2:0) */
    static int rawSize(int width, int height) {
        return width * height * 3 / 2;
    }
}

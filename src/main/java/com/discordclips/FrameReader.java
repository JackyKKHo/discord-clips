package com.discordclips;

import java.util.ArrayDeque;
import java.util.Deque;

/** Unpacks frames; reading them in recorded order is fast, as each one builds on the one before. */
final class FrameReader {

    private byte[] yuv = {};
    private ClipFrame last;

    /** @return the frame's pixels (see {@link ClipFrame#rawSize}); valid until the next call */
    byte[] read(ClipFrame frame) {
        int size = ClipFrame.rawSize(frame.getWidth(), frame.getHeight());
        if (yuv.length != size) {
            yuv = new byte[size];
            last = null;
        }
        Deque<ClipFrame> missing = new ArrayDeque<>();
        for (ClipFrame f = frame; f != null && f != last; f = f.getPrevious()) missing.push(f);
        for (ClipFrame f : missing) FrameCompressor.unpack(f.getData(), yuv);
        last = frame;
        return yuv;
    }
}

package com.discordclips;

import lombok.RequiredArgsConstructor;

@RequiredArgsConstructor
public enum ChatPrivacy {
    HIDE_ALL("Hide all chat"),
    HIDE_SPLIT_PMS("Hide split PMs"),
    SHOW_ALL("Show all chat");

    private final String label;

    @Override
    public String toString() {
        return label;
    }
}

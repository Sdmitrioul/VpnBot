package com.dskroba.vpn.principal;

import java.util.Objects;

/**
 * Principal key. Named after the former Telegram bot: its field names are part of the JSON stored in the principal DB,
 * so they must not change. Configurations created from the web UI belong to {@link #WEB}.
 */
public record TelegramId(
        Long telegramId,
        String telegramHandle,
        Long chatId
) {
    /**
     * Owner of configurations created without Telegram. Telegram user ids are positive, so id 0 can't collide.
     */
    public static final TelegramId WEB = new TelegramId(0L, "web", null);

    public boolean isResolved() {
        return telegramId != null;
    }

    public boolean hasSameMetadata(TelegramId other) {
        if (other == null) return false;
        return Objects.equals(this.telegramHandle, other.telegramHandle)
                && Objects.equals(this.chatId, other.chatId);
    }
}

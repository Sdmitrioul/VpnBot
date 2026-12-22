package com.dskroba.vpn.type;

/**
 * A device configuration stored in the principal DB (as JSON, with Gson: the field names are part of the stored
 * format and must not change).
 * <p>
 * Only public data is stored: the client's private key is shown once, at creation, and never stored. Records written
 * by the Telegram bot and by earlier versions of the app have only {@code name} and {@code content}, the whole client
 * configuration with its {@code PrivateKey}; they are converted at startup ({@code StoredConfigMigration}).
 *
 * @param name      the configuration's name, unique per owner
 * @param content   a placeholder client configuration without any key, holding only the address
 *                  ({@code StoredConfigMigration#placeholder}): kept so that an older version of the app or the
 *                  Telegram bot, after a rollback, can still list the configuration and read its address. In records
 *                  not converted yet, the whole client configuration
 * @param publicKey the client's public key, base64; {@code null} in records not converted yet, or when it couldn't be
 *                  derived from the stored private key
 * @param address   the client's address without prefix length, e.g. {@code 10.7.0.2}; {@code null} in records not
 *                  converted yet, or when unknown
 */
public record UserVpnConfiguration(String name, byte[] content, String publicKey, String address) {
    /**
     * A record in the format of the Telegram bot and of earlier versions of the app.
     */
    public static UserVpnConfiguration legacy(String name, byte[] content) {
        return new UserVpnConfiguration(name, content, null, null);
    }
}

package com.dskroba.vpn.type;

/**
 * A client's WireGuard keys, base64-encoded.
 */
public record VpnKeys(String publicKey, String privateKey, String presharedKey) {
    /**
     * Shows only the public key: the default record {@code toString()} would put the secrets in logs.
     */
    @Override
    public String toString() {
        return "VpnKeys[publicKey=" + publicKey + ", privateKey=<hidden>, presharedKey=<hidden>]";
    }
}

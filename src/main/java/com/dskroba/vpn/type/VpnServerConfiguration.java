package com.dskroba.vpn.type;

import com.dskroba.vpn.utils.WireGuardCli;

/**
 * @param minClientIp optional lower bound of client addresses ({@code VPN_MIN_CLIENT_IP}): {@code null} for none
 *                    (a blank value is taken as none)
 */
public record VpnServerConfiguration(String publicIp, int port, String publicKey, String dnsServers, String vpnInterface, String minClientIp) {
    public VpnServerConfiguration {
        if (minClientIp != null) {
            minClientIp = minClientIp.isBlank() ? null : minClientIp.trim();
        }
        if (minClientIp != null && !WireGuardCli.isValidIpv4(minClientIp)) {
            throw new IllegalArgumentException("VPN_MIN_CLIENT_IP must be an IPv4 address such as 10.7.0.1, or empty: "
                    + minClientIp);
        }
    }
}

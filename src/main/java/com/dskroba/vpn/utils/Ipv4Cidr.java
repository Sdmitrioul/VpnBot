package com.dskroba.vpn.utils;

import java.util.regex.Pattern;

/**
 * An IPv4 address with a prefix length, e.g. {@code 10.7.0.1/24}: the server's {@code Address} or a peer's
 * {@code AllowedIPs} entry. Plain integer arithmetic, no name lookups. Addresses are unsigned 32 bit values held in a
 * {@code long}.
 *
 * @param address the address as written, not necessarily the network address
 * @param prefix  0 to 32
 */
public record Ipv4Cidr(long address, int prefix) {
    private static final long ALL_ONES = 0xFFFFFFFFL;
    private static final Pattern PREFIX = Pattern.compile("[0-9]{1,2}");

    public Ipv4Cidr {
        if (address < 0 || address > ALL_ONES) {
            throw new IllegalArgumentException("Not an IPv4 address: " + address);
        }
        if (prefix < 0 || prefix > 32) {
            throw new IllegalArgumentException("Invalid IPv4 prefix length: " + prefix);
        }
    }

    /**
     * @param cidr {@code a.b.c.d/n}, or {@code a.b.c.d} meaning {@code /32}
     * @throws IllegalArgumentException when it isn't a dotted-quad IPv4 address (no leading zeros) with an optional
     *                                  prefix length of 0 to 32
     */
    public static Ipv4Cidr parse(String cidr) {
        if (cidr == null) {
            throw new IllegalArgumentException("Not an IPv4 address: null");
        }
        int slash = cidr.indexOf('/');
        String ip = slash < 0 ? cidr : cidr.substring(0, slash);
        int prefix = 32;
        if (slash >= 0) {
            String prefixText = cidr.substring(slash + 1);
            if (!PREFIX.matcher(prefixText).matches() || Integer.parseInt(prefixText) > 32) {
                throw new IllegalArgumentException("Invalid IPv4 prefix length in " + cidr);
            }
            prefix = Integer.parseInt(prefixText);
        }
        return new Ipv4Cidr(parseAddress(ip), prefix);
    }

    /**
     * @throws IllegalArgumentException when it isn't a dotted-quad IPv4 address without leading zeros
     */
    public static long parseAddress(String ip) {
        if (!WireGuardCli.isValidIpv4(ip)) {
            throw new IllegalArgumentException("Not an IPv4 address: " + ip);
        }
        long result = 0;
        for (String octet : ip.split("\\.")) {
            result = (result << 8) | Integer.parseInt(octet);
        }
        return result;
    }

    public static String format(long ip) {
        return ((ip >> 24) & 0xFF) + "." + ((ip >> 16) & 0xFF) + "." + ((ip >> 8) & 0xFF) + "." + (ip & 0xFF);
    }

    /**
     * The first address of the range, e.g. {@code 10.7.0.0} for {@code 10.7.0.1/24}.
     */
    public long network() {
        return address & mask();
    }

    /**
     * The last address of the range, e.g. {@code 10.7.0.255} for {@code 10.7.0.1/24}.
     */
    public long broadcast() {
        return network() | (~mask() & ALL_ONES);
    }

    public boolean contains(long ip) {
        return ip >= network() && ip <= broadcast();
    }

    /**
     * @return whether this range is part of {@code outer} and smaller than it: e.g. {@code 10.7.0.4/30} or
     * {@code 10.7.0.5/32} in {@code 10.7.0.0/24}, but not {@code 10.7.0.0/24} itself, nor {@code 0.0.0.0/0}
     */
    public boolean isStrictlyInside(Ipv4Cidr outer) {
        return prefix > outer.prefix && outer.contains(network());
    }

    private long mask() {
        return prefix == 0 ? 0 : (ALL_ONES << (32 - prefix)) & ALL_ONES;
    }

    @Override
    public String toString() {
        return format(address) + "/" + prefix;
    }
}

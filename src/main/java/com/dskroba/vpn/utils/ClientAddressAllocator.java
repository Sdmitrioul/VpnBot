package com.dskroba.vpn.utils;

import com.dskroba.vpn.exception.CustomException;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * Picks the address of a new client inside the server's subnet, read from the server configuration file.
 * <p>
 * The file is read the way {@code wg} and {@code wg-quick} read it: anything after {@code #} is a comment, section
 * names and keys are case-insensitive and may have any spaces around them, and a value is a list separated by commas
 * and/or spaces.
 */
public final class ClientAddressAllocator {
    private static final Logger log = LogManager.getLogger(ClientAddressAllocator.class);

    private static final Pattern LINE_TERMINATOR = Pattern.compile("\\r\\n|\\n|\\r");
    private static final Pattern WHITESPACE = Pattern.compile("\\s+");
    private static final Pattern LIST_SEPARATOR = Pattern.compile("[,\\s]+");
    private static final String INTERFACE_SECTION = "[interface]";
    private static final String PEER_SECTION = "[peer]";

    /**
     * The lowest free address of the server's subnet ({@link #serverAddress(String)}), above {@code minClientIp} when
     * it is inside the subnet. Never the subnet's network or broadcast address, nor any of the server's own addresses
     * (every IPv4 {@code Address} entry of {@code [Interface]} inside the subnet). An address is taken when an
     * {@code AllowedIPs} entry of a {@code [Peer]}:
     * <ul>
     *     <li>is a part of the subnet smaller than it: a single address, or a range such as {@code 10.7.0.4/30}, which
     *     takes all of its addresses;</li>
     *     <li>or is as wide as the subnet or wider but written with an address of the subnet other than its network
     *     address, e.g. {@code 10.7.0.5/24} or {@code 10.7.0.5/16} written by hand: that address is taken, since the
     *     peer probably uses it.</li>
     * </ul>
     * Other entries outside the subnet or covering all of it (e.g. {@code 0.0.0.0/0}, {@code 10.0.0.0/8},
     * {@code 10.7.0.0/24}) and IPv6 entries are not client addresses and are ignored: a client's {@code /32} is more
     * specific than them.
     *
     * @param minClientIp optional lower bound ({@code VPN_MIN_CLIENT_IP}): addresses above it are allocated. Ignored,
     *                    with a warning, when it is outside the subnet; {@code null} or blank for none
     * @return the address, e.g. {@code 10.7.0.2}
     * @throws CustomException when the server address can't be used ({@link #serverAddress(String)}), an
     *                         {@code AllowedIPs} entry or {@code minClientIp} isn't valid, or no address is free
     */
    public static String nextClientIp(String content, String minClientIp) {
        return nextClientIp(content, minClientIp, List.of());
    }

    /**
     * Like {@link #nextClientIp(String, String)}, the {@code liveAllowedIps} (of the running interface, as
     * {@code wg show <interface> allowed-ips} prints them) taking addresses the same way as the file's
     * {@code AllowedIPs} entries: a peer that only the running interface has keeps its address, which {@code wg set}
     * would otherwise move to the new peer, with its traffic.
     *
     * @throws CustomException as {@link #nextClientIp(String, String)} does, or when a live entry isn't valid
     */
    public static String nextClientIp(String content, String minClientIp, Collection<String> liveAllowedIps) {
        List<Ipv4Cidr> serverAddresses = serverAddresses(content);
        Ipv4Cidr server = serverAddress(serverAddresses);
        Ipv4Cidr subnet = new Ipv4Cidr(server.network(), server.prefix());
        long first = subnet.network() + 1;
        long last = subnet.broadcast() - 1;
        if (minClientIp != null && !minClientIp.isBlank()) {
            long min;
            try {
                min = Ipv4Cidr.parseAddress(minClientIp.trim());
            } catch (IllegalArgumentException e) {
                throw new CustomException("VPN_MIN_CLIENT_IP is not an IPv4 address: " + minClientIp, e);
            }
            if (subnet.contains(min)) {
                first = Math.max(first, min + 1);
            } else {
                log.warn("VPN_MIN_CLIENT_IP {} is outside the server subnet {}, it is ignored", minClientIp, subnet);
            }
        }

        List<Range> taken = new ArrayList<>();
        for (Ipv4Cidr serverAddress : serverAddresses) {
            if (subnet.contains(serverAddress.address())) {
                taken.add(new Range(serverAddress.address(), serverAddress.address()));
            }
        }
        List<Ipv4Cidr> peerAddresses = new ArrayList<>(allowedIps(content));
        peerAddresses.addAll(parseIpv4Entries(liveAllowedIps, "on the running interface"));
        for (Ipv4Cidr allowedIp : peerAddresses) {
            if (allowedIp.isStrictlyInside(subnet)) {
                taken.add(new Range(allowedIp.network(), allowedIp.broadcast()));
            } else if (subnet.contains(allowedIp.address()) && allowedIp.address() != subnet.network()) {
                taken.add(new Range(allowedIp.address(), allowedIp.address()));
            }
        }
        taken.sort(Comparator.comparingLong(Range::first));
        long candidate = first;
        for (Range range : taken) {
            if (range.first() > candidate) {
                break;
            }
            candidate = Math.max(candidate, range.last() + 1);
        }
        if (candidate > last) {
            throw new CustomException(("No free client address left in %s (server %s%s): delete unused "
                    + "configurations, or use a larger subnet")
                    .formatted(subnet, Ipv4Cidr.format(server.address()),
                            minClientIp == null || minClientIp.isBlank() ? ""
                                    : ", VPN_MIN_CLIENT_IP " + minClientIp));
        }
        return Ipv4Cidr.format(candidate);
    }

    /**
     * The server's address and subnet: the first IPv4 entry of {@code Address} in {@code [Interface]} (in file order,
     * across {@code Address} lines; IPv6 entries are skipped), e.g. {@code 10.7.0.1} and {@code /24} from
     * {@code Address = 10.7.0.1/24, fd00::1/64}. Further IPv4 entries are addresses of the server too, but don't
     * change the subnet.
     *
     * @throws CustomException when there is no IPv4 {@code Address}, an IPv4 entry isn't valid, or the first one's
     *                         subnet holds no client address ({@code /31}, {@code /32} or no prefix length)
     */
    public static Ipv4Cidr serverAddress(String content) {
        return serverAddress(serverAddresses(content));
    }

    private static Ipv4Cidr serverAddress(List<Ipv4Cidr> serverAddresses) {
        if (serverAddresses.isEmpty()) {
            throw new CustomException("The server configuration has no IPv4 Address in [Interface] "
                    + "(e.g. Address = 10.7.0.1/24): client addresses can't be allocated");
        }
        Ipv4Cidr server = serverAddresses.getFirst();
        if (server.prefix() > 30) {
            throw new CustomException("The server Address " + server + " in [Interface] leaves no address for "
                    + "clients: it needs a subnet of /30 or larger, e.g. 10.7.0.1/24");
        }
        return server;
    }

    /**
     * Every IPv4 entry of {@code Address} in {@code [Interface]}, in file order; IPv6 entries are skipped.
     *
     * @throws CustomException when an IPv4 entry isn't valid
     */
    private static List<Ipv4Cidr> serverAddresses(String content) {
        List<Ipv4Cidr> result = new ArrayList<>();
        for (String entry : values(content, INTERFACE_SECTION, "address")) {
            if (isIpv6(entry)) {
                continue;
            }
            try {
                result.add(Ipv4Cidr.parse(entry));
            } catch (IllegalArgumentException e) {
                throw new CustomException("The server Address " + entry + " in [Interface] is not a valid IPv4 "
                        + "address with a prefix length, e.g. 10.7.0.1/24", e);
            }
        }
        return result;
    }

    /**
     * The IPv4 entries of every {@code AllowedIPs} of every {@code [Peer]}, in file order; IPv6 entries are skipped.
     *
     * @throws CustomException when an entry is neither IPv6 nor a valid IPv4 address with an optional prefix length:
     *                         the addresses in use can't be told for sure then
     */
    public static List<Ipv4Cidr> allowedIps(String content) {
        return parseIpv4Entries(values(content, PEER_SECTION, "allowedips"), "in the server configuration");
    }

    private static List<Ipv4Cidr> parseIpv4Entries(Collection<String> entries, String where) {
        List<Ipv4Cidr> result = new ArrayList<>();
        for (String entry : entries) {
            if (isIpv6(entry)) {
                continue;
            }
            try {
                result.add(Ipv4Cidr.parse(entry));
            } catch (IllegalArgumentException e) {
                throw new CustomException("Invalid AllowedIPs entry " + entry + " " + where + ", fix it by hand", e);
            }
        }
        return result;
    }

    /**
     * The list entries of every {@code key} line in sections named {@code section}, in file order.
     */
    private static List<String> values(String content, String section, String key) {
        List<String> result = new ArrayList<>();
        String currentSection = null;
        for (String line : LINE_TERMINATOR.split(content, -1)) {
            int comment = line.indexOf('#');
            String text = (comment < 0 ? line : line.substring(0, comment)).trim();
            if (text.startsWith("[")) {
                currentSection = WHITESPACE.matcher(text).replaceAll("").toLowerCase(Locale.ROOT);
                continue;
            }
            int equals = text.indexOf('=');
            if (equals < 0 || !section.equals(currentSection)) {
                continue;
            }
            String lineKey = WHITESPACE.matcher(text.substring(0, equals)).replaceAll("").toLowerCase(Locale.ROOT);
            if (!lineKey.equals(key)) {
                continue;
            }
            for (String entry : LIST_SEPARATOR.split(text.substring(equals + 1).trim())) {
                if (!entry.isEmpty()) {
                    result.add(entry);
                }
            }
        }
        return result;
    }

    private static boolean isIpv6(String entry) {
        return entry.indexOf(':') >= 0;
    }

    private record Range(long first, long last) {
    }

    private ClientAddressAllocator() {
    }
}

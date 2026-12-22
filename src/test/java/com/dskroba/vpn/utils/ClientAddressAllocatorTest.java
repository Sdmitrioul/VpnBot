package com.dskroba.vpn.utils;

import com.dskroba.vpn.exception.CustomException;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ClientAddressAllocatorTest {
    private static final String SERVER = """
            [Interface]
            Address = 10.7.0.1/24
            PrivateKey = <server-private-key>
            ListenPort = 51820
            PostUp = iptables -A FORWARD -i wg0 -j ACCEPT
            """;

    private static String server(String address) {
        return "[Interface]\nAddress = " + address + "\nPrivateKey = <server-private-key>\n";
    }

    private static String peers(String... allowedIps) {
        StringBuilder result = new StringBuilder();
        for (int i = 0; i < allowedIps.length; i++) {
            result.append("""

                    # BEGIN_PEER 0_peer%d
                    [Peer]
                    PublicKey = <public-key>
                    PresharedKey = <preshared-key>
                    AllowedIPs = %s
                    # END_PEER 0_peer%d
                    """.formatted(i, allowedIps[i], i));
        }
        return result.toString();
    }

    private static String next(String content) {
        return ClientAddressAllocator.nextClientIp(content, null);
    }

    @Test
    void firstClientGetsTheLowestAddressAfterTheServer() {
        assertEquals("10.7.0.2", next(SERVER));
        assertEquals("10.7.0.2", next(SERVER + peers("10.7.0.21/32")));
    }

    @Test
    void fillsGapsWithTheLowestFreeAddress() {
        assertEquals("10.7.0.3", next(SERVER + peers("10.7.0.21/32", "10.7.0.2/32", "10.7.0.4/32", "10.7.0.5/32")));
        assertEquals("10.7.0.6", next(SERVER + peers("10.7.0.4/32", "10.7.0.2/32", "10.7.0.3/32", "10.7.0.5/32")));
    }

    @Test
    void neverGivesTheNetworkServerOrBroadcastAddress() {
        // the server isn't the first address
        assertEquals("10.7.0.1", next(server("10.7.0.2/24")));
        assertEquals("10.7.0.3", next(server("10.7.0.2/24") + peers("10.7.0.1/32")));
        // the server is the network address
        assertEquals("10.7.0.1", next(server("10.7.0.0/24")));
        // the server is the last address before the broadcast: the subnet is full without it
        assertEquals("10.7.0.253", next(server("10.7.0.254/24") + peers(range(1, 252))));
        assertThrows(CustomException.class, () -> next(server("10.7.0.254/24") + peers(range(1, 253))));
        // a /30 has two hosts: the server and one client
        assertEquals("10.7.0.2", next(server("10.7.0.1/30")));
        assertThrows(CustomException.class, () -> next(server("10.7.0.1/30") + peers("10.7.0.2/32")));
        assertEquals("10.7.0.1", next(server("10.7.0.2/30")));
    }

    @Test
    void fullSubnetFailsWithAClearError() {
        String full = SERVER + peers(range(2, 254));
        CustomException e = assertThrows(CustomException.class, () -> next(full));
        assertTrue(e.getMessage().contains("No free client address left in 10.7.0.0/24"), e.getMessage());
        // a freed address is given again
        String freed = SERVER + peers(range(2, 254)).replace("AllowedIPs = 10.7.0.200/32", "AllowedIPs = 10.7.1.200/32");
        assertEquals("10.7.0.200", next(freed));
    }

    @Test
    void ignoresAllowedIpsOutsideTheSubnet() {
        assertEquals("10.7.0.2", next(SERVER + peers("0.0.0.0/0", "10.7.1.2/32", "192.168.1.0/24", "10.0.0.0/8",
                "10.7.0.0/24", "fd00::2/128", "10.7.255.255/32")));
        // out of range addresses no longer push the allocation out of the subnet
        assertEquals("10.7.0.3", next(SERVER + peers("10.7.0.2/32", "10.7.0.254/32", "10.7.1.1/32")));
        assertEquals("10.7.0.2", next(SERVER + peers("10.6.255.255/32")));
    }

    @Test
    void wideEntryWrittenWithAnAddressOfTheSubnetTakesThatAddress() {
        assertEquals("10.7.0.6", next(SERVER + peers("10.7.0.2/32", "10.7.0.3/32", "10.7.0.4/32", "10.7.0.5/24")));
        assertEquals("10.7.0.3", next(SERVER + peers("10.7.0.2/16")));
        assertEquals("10.7.0.3", next(SERVER + peers("10.7.0.2/0")));
        // only that address, not the whole subnet
        assertEquals("10.7.0.2", next(SERVER + peers("10.7.0.5/24")));
        // written with the network address: a route, ignored
        assertEquals("10.7.0.2", next(SERVER + peers("10.7.0.0/24", "10.7.0.0/16")));
    }

    @Test
    void everyServerAddressInTheSubnetIsTaken() {
        assertEquals("10.7.0.3", next(server("10.7.0.1/24, 10.7.0.2/32")));
        assertEquals("10.7.0.3", next(server("10.7.0.1/24, fd00::1/64, 10.7.0.2/24")));
        assertEquals("10.7.0.4",
                next("[Interface]\nAddress = 10.7.0.1/24\nAddress = 10.7.0.2/32, 10.7.0.3\nListenPort = 1\n"));
        // addresses of other subnets don't change this one
        assertEquals("10.7.0.2", next(server("10.7.0.1/24, 10.8.0.2/24")));
        // a later invalid entry refuses too: the server's addresses can't be told for sure
        assertRefused(server("10.7.0.1/24, 10.7.0.300/32"), "not a valid IPv4 address");
    }

    @Test
    void readsAllowedIpsLists() {
        assertEquals("10.7.0.5", next(SERVER + peers("10.7.0.2/32, fd00::2/128,10.7.0.3/32 ,  10.7.0.4")));
        assertEquals("10.7.0.5", next(SERVER + peers("10.7.0.2/32 10.7.0.3/32,10.7.0.4/32")));
        assertEquals("10.7.0.4", next(SERVER + peers("fd00::2/128, 10.7.0.2/32", "0.0.0.0/0, 10.7.0.3")));
        // several AllowedIPs lines of one peer add up, keys in any case and spacing
        assertEquals("10.7.0.5", next(SERVER + """

                [Peer]
                PublicKey = <public-key>
                AllowedIPs = 10.7.0.2/32
                  allowedips=10.7.0.3/32   # comment
                ALLOWEDIPS	=	10.7.0.4/32
                """));
    }

    @Test
    void rangeInsideTheSubnetTakesAllItsAddresses() {
        assertEquals("10.7.0.2", next(SERVER + peers("10.7.0.4/30")));
        assertEquals("10.7.0.8", next(SERVER + peers("10.7.0.2/32", "10.7.0.3/32", "10.7.0.4/30")));
        // written with host bits: 10.7.0.4 - 10.7.0.7
        assertEquals("10.7.0.8", next(SERVER + peers("10.7.0.2/31", "10.7.0.6/30")));
        assertEquals("10.7.0.2", next(SERVER + peers("10.7.0.128/25")));
        assertThrows(CustomException.class, () -> next(SERVER + peers("10.7.0.0/25", "10.7.0.128/25")));
    }

    @Test
    void ignoresCommentsAndOtherSections() {
        assertEquals("10.7.0.2", next(SERVER + """

                # [Peer]
                # AllowedIPs = 10.7.0.2/32
                [Peer]
                PublicKey = <public-key>
                # AllowedIPs = 10.7.0.2/32
                Address = 10.7.0.2/32
                """));
        // AllowedIPs in [Interface] isn't a peer address (wg would reject it anyway)
        assertEquals("10.7.0.2", next(SERVER + "AllowedIPs = 10.7.0.2/32\n"));
    }

    @Test
    void readsTheServerAddressInAnyFormat() {
        assertEquals(Ipv4Cidr.parse("10.7.0.1/24"), ClientAddressAllocator.serverAddress(SERVER));
        assertEquals(Ipv4Cidr.parse("10.7.0.1/24"), serverAddress("Address=10.7.0.1/24"));
        assertEquals(Ipv4Cidr.parse("10.7.0.1/24"), serverAddress("  address   =   10.7.0.1/24   # the server"));
        assertEquals(Ipv4Cidr.parse("10.7.0.1/24"), serverAddress("ADDRESS\t=\t10.7.0.1/24"));
        assertEquals(Ipv4Cidr.parse("10.7.0.1/24"), serverAddress("Address = 10.7.0.1/24, fd00::1/64"));
        assertEquals(Ipv4Cidr.parse("10.7.0.1/24"), serverAddress("Address = fd00::1/64,10.7.0.1/24"));
        assertEquals(Ipv4Cidr.parse("10.7.0.1/24"), serverAddress("Address = fd00::1/64 10.7.0.1/24"));
        // the first IPv4 entry, across Address lines
        assertEquals(Ipv4Cidr.parse("10.7.0.1/24"), serverAddress("Address = 10.7.0.1/24, 10.8.0.1/24"));
        assertEquals(Ipv4Cidr.parse("10.7.0.1/24"),
                ClientAddressAllocator.serverAddress("[Interface]\nAddress = fd00::1/64\nAddress = 10.7.0.1/24\n"
                        + "Address = 10.8.0.1/16\n"));
        // section name in any case, CRLF line endings
        assertEquals(Ipv4Cidr.parse("10.7.0.1/24"),
                ClientAddressAllocator.serverAddress("[interface]\r\nAddress = 10.7.0.1/24\r\n"));
        assertEquals(Ipv4Cidr.parse("10.7.0.1/30"), serverAddress("Address = 10.7.0.1/30"));
        assertEquals("10.7.0.2", next(server("10.7.0.1/24, fd00::1/64") + peers("fd00::2/128")));
    }

    @Test
    void refusesAServerAddressThatCantBeUsed() {
        assertRefused("[Interface]\nPrivateKey = <server-private-key>\n", "no IPv4 Address");
        assertRefused(server("fd00::1/64"), "no IPv4 Address");
        assertRefused(server(""), "no IPv4 Address");
        assertRefused("# Address = 10.7.0.1/24\n[Interface]\n", "no IPv4 Address");
        // an Address in a peer isn't the server's
        assertRefused("[Interface]\nListenPort = 1\n[Peer]\nAddress = 10.7.0.1/24\n", "no IPv4 Address");
        assertRefused(server("10.7.0.1/31"), "leaves no address for clients");
        assertRefused(server("10.7.0.1/32"), "leaves no address for clients");
        assertRefused(server("10.7.0.1"), "leaves no address for clients");
        assertRefused(server("10.7.0.1/33"), "not a valid IPv4 address");
        assertRefused(server("10.7.0.1/abc"), "not a valid IPv4 address");
        assertRefused(server("10.7.0.300/24"), "not a valid IPv4 address");
        assertRefused(server("10.7.0.1/24/24"), "not a valid IPv4 address");
    }

    @Test
    void refusesInvalidAllowedIps() {
        CustomException e = assertThrows(CustomException.class, () -> next(SERVER + peers("10.7.0.300/32")));
        assertTrue(e.getMessage().contains("Invalid AllowedIPs entry 10.7.0.300/32"), e.getMessage());
        assertThrows(CustomException.class, () -> next(SERVER + peers("10.7.0.2/40")));
        assertThrows(CustomException.class, () -> next(SERVER + peers("example.com")));
    }

    @Test
    void allowedIpsAreReadInFileOrder() {
        assertEquals(List.of(Ipv4Cidr.parse("10.7.0.2/32"), Ipv4Cidr.parse("0.0.0.0/0"), Ipv4Cidr.parse("10.7.0.3")),
                ClientAddressAllocator.allowedIps(SERVER + peers("10.7.0.2/32, fd00::2/128", "0.0.0.0/0, 10.7.0.3")));
    }

    @Test
    void minClientIpIsAnOptionalLowerBoundInsideTheSubnet() {
        // addresses above it
        assertEquals("10.7.0.2", ClientAddressAllocator.nextClientIp(SERVER, "10.7.0.1"));
        assertEquals("10.7.0.11", ClientAddressAllocator.nextClientIp(SERVER, "10.7.0.10"));
        assertEquals("10.7.0.12", ClientAddressAllocator.nextClientIp(SERVER + peers("10.7.0.11/32"), "10.7.0.10"));
        // a gap below it isn't used
        assertEquals("10.7.0.11", ClientAddressAllocator.nextClientIp(SERVER + peers("10.7.0.3/32"), "10.7.0.10"));
        // none, blank, or the network address: no bound
        assertEquals("10.7.0.2", ClientAddressAllocator.nextClientIp(SERVER, null));
        assertEquals("10.7.0.2", ClientAddressAllocator.nextClientIp(SERVER, " "));
        assertEquals("10.7.0.2", ClientAddressAllocator.nextClientIp(SERVER, "10.7.0.0"));
        // outside the subnet: ignored (with a warning)
        assertEquals("10.7.0.2", ClientAddressAllocator.nextClientIp(SERVER, "10.8.0.1"));
        assertEquals("10.7.0.3", ClientAddressAllocator.nextClientIp(SERVER + peers("10.7.0.2/32"), "10.6.0.1"));
        // at the end of the subnet: nothing is free above it
        CustomException e = assertThrows(CustomException.class,
                () -> ClientAddressAllocator.nextClientIp(SERVER, "10.7.0.254"));
        assertTrue(e.getMessage().contains("VPN_MIN_CLIENT_IP 10.7.0.254"), e.getMessage());
        assertThrows(CustomException.class, () -> ClientAddressAllocator.nextClientIp(SERVER, "10.7.0.255"));
        assertEquals("10.7.0.254", ClientAddressAllocator.nextClientIp(SERVER, "10.7.0.253"));
        // invalid
        assertThrows(CustomException.class, () -> ClientAddressAllocator.nextClientIp(SERVER, "10.7.0"));
    }

    private static Ipv4Cidr serverAddress(String addressLine) {
        return ClientAddressAllocator.serverAddress("[Interface]\n" + addressLine + "\nListenPort = 51820\n");
    }

    private static void assertRefused(String content, String reason) {
        CustomException e = assertThrows(CustomException.class, () -> next(content));
        assertTrue(e.getMessage().contains(reason), e.getMessage());
    }

    /**
     * {@code 10.7.0.<from>/32} to {@code 10.7.0.<to>/32}.
     */
    private static String[] range(int from, int to) {
        String[] result = new String[to - from + 1];
        for (int i = from; i <= to; i++) {
            result[i - from] = "10.7.0." + i + "/32";
        }
        return result;
    }

    @Test
    void addressesOfPeersOnlyOnTheRunningInterfaceAreTaken() {
        String content = SERVER + peers("10.7.0.2/32");

        assertEquals("10.7.0.3", ClientAddressAllocator.nextClientIp(content, null, List.of()));
        assertEquals("10.7.0.5", ClientAddressAllocator.nextClientIp(content, null,
                List.of("10.7.0.2/32", "10.7.0.3/32", "10.7.0.4/32")), "the file's and the interface's");
        assertEquals("10.7.0.3", ClientAddressAllocator.nextClientIp(content, null,
                List.of("fd00::3/128", "0.0.0.0/0", "10.7.0.0/24", "192.168.1.3/32")), "IPv6 and routes ignored");
        assertEquals("10.7.0.8", ClientAddressAllocator.nextClientIp(content, null, List.of("10.7.0.0/29")),
                "a range inside the subnet");
        CustomException e = assertThrows(CustomException.class,
                () -> ClientAddressAllocator.nextClientIp(content, null, List.of("10.7.0.999/32")));
        assertTrue(e.getMessage().contains("on the running interface"), e.getMessage());
    }
}

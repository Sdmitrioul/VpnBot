package com.dskroba.vpn.utils;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class Ipv4CidrTest {
    @Test
    void parsesAddressAndPrefix() {
        Ipv4Cidr cidr = Ipv4Cidr.parse("10.7.0.1/24");
        assertEquals(Ipv4Cidr.parseAddress("10.7.0.1"), cidr.address());
        assertEquals(24, cidr.prefix());
        assertEquals("10.7.0.0", Ipv4Cidr.format(cidr.network()));
        assertEquals("10.7.0.255", Ipv4Cidr.format(cidr.broadcast()));
        assertEquals("10.7.0.1/24", cidr.toString());
    }

    @Test
    void addressWithoutPrefixIsASingleAddress() {
        Ipv4Cidr cidr = Ipv4Cidr.parse("10.7.0.5");
        assertEquals(32, cidr.prefix());
        assertEquals(cidr.network(), cidr.broadcast());
    }

    @Test
    void coversTheWholeRangeOfAddresses() {
        assertEquals(0L, Ipv4Cidr.parse("0.0.0.0/0").network());
        assertEquals(0xFFFFFFFFL, Ipv4Cidr.parse("0.0.0.0/0").broadcast());
        assertEquals(0xFFFFFFFFL, Ipv4Cidr.parseAddress("255.255.255.255"));
        assertEquals("255.255.255.255", Ipv4Cidr.format(0xFFFFFFFFL));
        assertEquals("10.7.0.4", Ipv4Cidr.format(Ipv4Cidr.parse("10.7.0.6/30").network()));
        assertEquals("10.7.0.7", Ipv4Cidr.format(Ipv4Cidr.parse("10.7.0.6/30").broadcast()));
        assertEquals("192.168.0.0", Ipv4Cidr.format(Ipv4Cidr.parse("192.168.1.1/16").network()));
    }

    @Test
    void rejectsInvalidValues() {
        for (String invalid : new String[]{"", "10.7.0", "10.7.0.256/24", "10.7.0.01/24", "10.7.0.1/33",
                "10.7.0.1/", "10.7.0.1/-1", "10.7.0.1/024", "10.7.0.1/2 4", " 10.7.0.1/24", "fd00::1/64",
                "host/24", "10.7.0.1/24/24"}) {
            assertThrows(IllegalArgumentException.class, () -> Ipv4Cidr.parse(invalid), invalid);
        }
        assertThrows(IllegalArgumentException.class, () -> Ipv4Cidr.parse(null));
    }

    @Test
    void strictlyInsideIsASmallerPartOfTheRange() {
        Ipv4Cidr subnet = Ipv4Cidr.parse("10.7.0.1/24");
        assertTrue(Ipv4Cidr.parse("10.7.0.5/32").isStrictlyInside(subnet));
        assertTrue(Ipv4Cidr.parse("10.7.0.4/30").isStrictlyInside(subnet));
        assertTrue(Ipv4Cidr.parse("10.7.0.128/25").isStrictlyInside(subnet));
        assertFalse(Ipv4Cidr.parse("10.7.0.0/24").isStrictlyInside(subnet));
        assertFalse(Ipv4Cidr.parse("10.7.0.0/16").isStrictlyInside(subnet));
        assertFalse(Ipv4Cidr.parse("0.0.0.0/0").isStrictlyInside(subnet));
        assertFalse(Ipv4Cidr.parse("10.7.1.5/32").isStrictlyInside(subnet));
        assertTrue(subnet.contains(Ipv4Cidr.parseAddress("10.7.0.0")));
        assertTrue(subnet.contains(Ipv4Cidr.parseAddress("10.7.0.255")));
        assertFalse(subnet.contains(Ipv4Cidr.parseAddress("10.7.1.0")));
    }
}

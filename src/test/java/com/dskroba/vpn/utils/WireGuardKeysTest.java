package com.dskroba.vpn.utils;

import com.dskroba.vpn.type.VpnKeys;
import org.junit.jupiter.api.Test;

import java.math.BigInteger;
import java.util.Arrays;
import java.util.Base64;
import java.util.HexFormat;
import java.util.HashSet;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class WireGuardKeysTest {
    // RFC 7748, section 6.1: public test vectors, not real keys
    private static final byte[] ALICE_PRIVATE =
            hex("77076d0a7318a57d3c16c17251b26645df4c2f87ebc0992ab177fba51db92c2a");
    private static final byte[] ALICE_PUBLIC =
            hex("8520f0098930a754748b7ddcb43ef75a0dbf3a0d26381af4eba4a98eaa9b4e6a");
    private static final byte[] BOB_PRIVATE =
            hex("5dab087e624a8a4b79e17f8b83800ee66f3bb1292618b6fd1c2f8b27ff88e0eb");
    private static final byte[] BOB_PUBLIC =
            hex("de9edb7d7b7dc1b4d35b61c2ece435373f8343c85b78674dadfc7e146f882b4f");

    @Test
    public void derivesRfc7748PublicKeys() {
        assertArrayEquals(ALICE_PUBLIC, WireGuardKeys.publicKey(ALICE_PRIVATE));
        assertArrayEquals(BOB_PUBLIC, WireGuardKeys.publicKey(BOB_PRIVATE));
    }

    @Test
    public void encodesRfc7748PublicKeyFromItsU() {
        assertArrayEquals(ALICE_PUBLIC, WireGuardKeys.encodeU(littleEndian(ALICE_PUBLIC)));
        assertArrayEquals(BOB_PUBLIC, WireGuardKeys.encodeU(littleEndian(BOB_PUBLIC)));
    }

    @Test
    public void encodesUAsLittleEndian32Bytes() {
        byte[] nine = new byte[32];
        nine[0] = 9;
        assertArrayEquals(nine, WireGuardKeys.encodeU(BigInteger.valueOf(9)));
        assertArrayEquals(new byte[32], WireGuardKeys.encodeU(BigInteger.ZERO));

        // toByteArray() of 2^255 is 33 bytes: a zero sign byte, then 0x80
        byte[] highBit = new byte[32];
        highBit[31] = (byte) 0x80;
        assertArrayEquals(highBit, WireGuardKeys.encodeU(BigInteger.ONE.shiftLeft(255)));

        byte[] allOnes = new byte[32];
        Arrays.fill(allOnes, (byte) 0xff);
        assertArrayEquals(allOnes, WireGuardKeys.encodeU(BigInteger.ONE.shiftLeft(256).subtract(BigInteger.ONE)));

        // 0x0100: the low byte comes first
        byte[] twoBytes = new byte[32];
        twoBytes[1] = 1;
        assertArrayEquals(twoBytes, WireGuardKeys.encodeU(BigInteger.valueOf(256)));
    }

    @Test
    public void refusesUOutside256Bits() {
        assertThrows(IllegalArgumentException.class, () -> WireGuardKeys.encodeU(BigInteger.ONE.shiftLeft(256)));
        assertThrows(IllegalArgumentException.class, () -> WireGuardKeys.encodeU(BigInteger.valueOf(-1)));
    }

    @Test
    public void refusesPrivateKeyOfWrongLength() {
        assertThrows(IllegalArgumentException.class, () -> WireGuardKeys.publicKey(new byte[31]));
    }

    @Test
    public void generatesWireGuardKeys() {
        VpnKeys keys = WireGuardKeys.generate();
        for (String key : new String[]{keys.publicKey(), keys.privateKey(), keys.presharedKey()}) {
            assertEquals(44, key.length());
            assertTrue(key.endsWith("="));
            assertEquals(32, Base64.getDecoder().decode(key).length);
        }
        assertNotEquals(keys.privateKey(), keys.publicKey());
        assertNotEquals(keys.presharedKey(), keys.privateKey());
        assertNotEquals(keys.presharedKey(), keys.publicKey());
    }

    @Test
    public void generatedPublicKeyMatchesPrivateKey() {
        for (int i = 0; i < 20; i++) {
            VpnKeys keys = WireGuardKeys.generate();
            byte[] privateKey = Base64.getDecoder().decode(keys.privateKey());
            assertArrayEquals(Base64.getDecoder().decode(keys.publicKey()), WireGuardKeys.publicKey(privateKey));
        }
    }

    @Test
    public void generatedPrivateKeyIsClampedLikeWgGenkey() {
        for (int i = 0; i < 20; i++) {
            byte[] privateKey = Base64.getDecoder().decode(WireGuardKeys.generate().privateKey());
            assertEquals(0, privateKey[0] & 7);
            assertEquals(0x40, privateKey[31] & 0xc0);
        }
    }

    @Test
    public void generatesDifferentKeysEachTime() {
        Set<String> seen = new HashSet<>();
        for (int i = 0; i < 20; i++) {
            VpnKeys keys = WireGuardKeys.generate();
            assertTrue(seen.add(keys.privateKey()));
            assertTrue(seen.add(keys.publicKey()));
            assertTrue(seen.add(keys.presharedKey()));
        }
    }

    @Test
    public void toStringHidesSecrets() {
        VpnKeys keys = WireGuardKeys.generate();
        String text = keys.toString();
        assertTrue(text.contains(keys.publicKey()), text);
        assertFalse(text.contains(keys.privateKey()), text);
        assertFalse(text.contains(keys.presharedKey()), text);
    }

    private static BigInteger littleEndian(byte[] bytes) {
        byte[] bigEndian = new byte[bytes.length];
        for (int i = 0; i < bytes.length; i++) {
            bigEndian[i] = bytes[bytes.length - 1 - i];
        }
        return new BigInteger(1, bigEndian);
    }

    private static byte[] hex(String value) {
        return HexFormat.of().parseHex(value);
    }
}

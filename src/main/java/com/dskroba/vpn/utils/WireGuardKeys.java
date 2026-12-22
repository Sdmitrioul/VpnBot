package com.dskroba.vpn.utils;

import com.dskroba.vpn.exception.CustomException;
import com.dskroba.vpn.type.VpnKeys;

import java.math.BigInteger;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.SecureRandom;
import java.security.interfaces.XECPrivateKey;
import java.security.interfaces.XECPublicKey;
import java.security.spec.NamedParameterSpec;
import java.security.spec.XECPrivateKeySpec;
import java.security.spec.XECPublicKeySpec;
import java.util.Arrays;
import java.util.Base64;
import javax.crypto.KeyAgreement;

/**
 * WireGuard keys generated in the JVM, the same as {@code wg genkey}, {@code wg pubkey} and {@code wg genpsk} print:
 * Curve25519 keys and a random preshared key, each 32 bytes in standard base64 (44 characters).
 * No process is started, so keys never appear in process arguments, pipes or command logs.
 */
public final class WireGuardKeys {
    public static final int KEY_LENGTH = 32;
    private static final String X25519 = "X25519";
    private static final BigInteger BASE_POINT = BigInteger.valueOf(9);
    private static final SecureRandom RANDOM = new SecureRandom();

    /**
     * @return a new client key pair and a preshared key
     */
    public static VpnKeys generate() {
        byte[] privateKey = null;
        byte[] publicKey = null;
        byte[] presharedKey = new byte[KEY_LENGTH];
        try {
            KeyPair keyPair = KeyPairGenerator.getInstance(X25519).generateKeyPair();
            privateKey = ((XECPrivateKey) keyPair.getPrivate()).getScalar()
                    .orElseThrow(() -> new CustomException("X25519 private key has no scalar"));
            if (privateKey.length != KEY_LENGTH) {
                throw new CustomException("X25519 private key is not %d bytes".formatted(KEY_LENGTH));
            }
            clamp(privateKey);
            publicKey = encodeU(((XECPublicKey) keyPair.getPublic()).getU());
            RANDOM.nextBytes(presharedKey);
            return new VpnKeys(encode(publicKey), encode(privateKey), encode(presharedKey));
        } catch (GeneralSecurityException e) {
            throw new CustomException("Unable to generate an X25519 key pair", e);
        } finally {
            wipe(privateKey);
            wipe(publicKey);
            wipe(presharedKey);
        }
    }

    /**
     * Derives the public key of a private key, like {@code wg pubkey}: X25519 of the private key and the base point.
     *
     * @param privateKey 32 bytes; clamped by X25519 itself, so a clamped and an unclamped key give the same result
     * @return the 32 byte little-endian public key
     */
    public static byte[] publicKey(byte[] privateKey) {
        if (privateKey.length != KEY_LENGTH) {
            throw new IllegalArgumentException("A private key is %d bytes".formatted(KEY_LENGTH));
        }
        try {
            KeyFactory keyFactory = KeyFactory.getInstance(X25519);
            PrivateKey key = keyFactory.generatePrivate(new XECPrivateKeySpec(NamedParameterSpec.X25519, privateKey));
            PublicKey basePoint = keyFactory.generatePublic(new XECPublicKeySpec(NamedParameterSpec.X25519, BASE_POINT));
            KeyAgreement agreement = KeyAgreement.getInstance(X25519);
            agreement.init(key);
            agreement.doPhase(basePoint, true);
            return agreement.generateSecret();
        } catch (GeneralSecurityException e) {
            throw new CustomException("Unable to derive an X25519 public key", e);
        }
    }

    /**
     * Encodes an X25519 u-coordinate as RFC 7748 does: 32 bytes, little-endian.
     * {@link BigInteger#toByteArray()} is big-endian, as short as the value allows and may start with a sign byte.
     */
    static byte[] encodeU(BigInteger u) {
        if (u.signum() < 0 || u.bitLength() > KEY_LENGTH * 8) {
            throw new IllegalArgumentException("A u-coordinate is a non-negative %d bit number".formatted(KEY_LENGTH * 8));
        }
        byte[] bigEndian = u.toByteArray();
        byte[] littleEndian = new byte[KEY_LENGTH];
        // bigEndian[0] may be a zero sign byte (bitLength() == 256), which is above the 32 bytes and left out
        for (int i = 0; i < Math.min(bigEndian.length, KEY_LENGTH); i++) {
            littleEndian[i] = bigEndian[bigEndian.length - 1 - i];
        }
        return littleEndian;
    }

    /**
     * Clears and sets the bits X25519 clears and sets anyway, so the key is stored like {@code wg genkey} prints it.
     */
    private static void clamp(byte[] privateKey) {
        privateKey[0] &= (byte) 248;
        privateKey[31] &= 127;
        privateKey[31] |= 64;
    }

    private static String encode(byte[] key) {
        return Base64.getEncoder().encodeToString(key);
    }

    private static void wipe(byte[] bytes) {
        if (bytes != null) {
            Arrays.fill(bytes, (byte) 0);
        }
    }

    private WireGuardKeys() {
    }
}

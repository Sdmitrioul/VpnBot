package com.dskroba.vpn.utils;

import com.dskroba.vpn.exception.CustomException;
import com.dskroba.vpn.type.VpnKeys;
import com.dskroba.vpn.type.VpnServerConfiguration;
import com.google.zxing.BarcodeFormat;
import com.google.zxing.EncodeHintType;
import com.google.zxing.WriterException;
import com.google.zxing.client.j2se.MatrixToImageWriter;
import com.google.zxing.common.BitMatrix;
import com.google.zxing.qrcode.QRCodeWriter;
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

public final class VpnUtils {
    private static final Logger log = LogManager.getLogger(VpnUtils.class);

    private static final Pattern ALLOWED_IPS_PATTERN =
            Pattern.compile("AllowedIPs\\s*=\\s*(\\d+\\.\\d+\\.\\d+\\.\\d+)");
    private static final Pattern PRIVATE_KEY_PATTERN = Pattern.compile("(?mi)^\\s*PrivateKey\\s*=\\s*(\\S+)\\s*$");
    private static final Pattern PUBLIC_KEY_PATTERN = Pattern.compile("(?i)PublicKey\\s*=\\s*(\\S*)");
    private static final Map<EncodeHintType, Object> ENCODER_HINTS = Map.of(
            EncodeHintType.ERROR_CORRECTION, ErrorCorrectionLevel.M,
            EncodeHintType.MARGIN, 2);

    private static long ipToLong(String ip) {
        String[] parts = ip.split("\\.");
        return (Long.parseLong(parts[0]) << 24)
                | (Long.parseLong(parts[1]) << 16)
                | (Long.parseLong(parts[2]) << 8)
                | Long.parseLong(parts[3]);
    }

    private static String longToIp(long ip) {
        return ((ip >> 24) & 0xFF) + "."
                + ((ip >> 16) & 0xFF) + "."
                + ((ip >> 8) & 0xFF) + "."
                + (ip & 0xFF);
    }

    public static Optional<String> getNextPeerIp(String content, String minApi) {
        Matcher matcher = ALLOWED_IPS_PATTERN.matcher(content);

        Set<Long> existedIps = new HashSet<>();
        long minIp = ipToLong(minApi);
        while (matcher.find()) {
            long current = ipToLong(matcher.group(1));
            existedIps.add(current);
            if (current < minIp) {
                minIp = current;
            }
        }

        for (long i = minIp + 1; i < Integer.MAX_VALUE; i++) {
            if (existedIps.contains(i)) {
                continue;
            }
            return Optional.of(longToIp(i));
        }
        return Optional.empty();
    }

    /**
     * Public keys of the peer blocks named {@code name}, between {@code # BEGIN_PEER <name>} and
     * {@code # END_PEER <name>}: normally one, none when there is no such block. The keys are returned as written,
     * not validated.
     *
     * @throws CustomException when a block isn't closed, is nested, or doesn't have exactly one {@code PublicKey}:
     *                         the peer to remove can't be told for sure
     */
    public static List<String> peerPublicKeys(String content, String name) {
        String beginMarker = beginPeerMarker(name);
        String endMarker = endPeerMarker(name);
        List<String> keys = new ArrayList<>();
        boolean inBlock = false;
        String key = null;
        for (String line : content.split("\\R")) {
            String trimmed = line.trim();
            if (trimmed.equals(beginMarker)) {
                if (inBlock) {
                    throw new CustomException("Peer block " + name + " is opened twice without " + endMarker);
                }
                inBlock = true;
                key = null;
            } else if (trimmed.equals(endMarker)) {
                if (!inBlock) {
                    throw new CustomException("Peer block " + name + " is closed without " + beginMarker);
                }
                if (key == null) {
                    throw new CustomException("Peer block " + name + " has no PublicKey");
                }
                keys.add(key);
                inBlock = false;
            } else if (inBlock) {
                Matcher matcher = PUBLIC_KEY_PATTERN.matcher(trimmed);
                if (matcher.matches()) {
                    if (key != null) {
                        throw new CustomException("Peer block " + name + " has more than one PublicKey");
                    }
                    key = matcher.group(1);
                }
            }
        }
        if (inBlock) {
            throw new CustomException("Peer block " + name + " has no " + endMarker);
        }
        return keys;
    }

    /**
     * The public key of a client configuration, derived from its {@code PrivateKey}.
     *
     * @return empty when the configuration has no {@code PrivateKey} or it isn't a base64 32 byte key
     */
    public static Optional<String> clientPublicKey(String clientConfiguration) {
        if (clientConfiguration == null) {
            return Optional.empty();
        }
        Matcher matcher = PRIVATE_KEY_PATTERN.matcher(clientConfiguration);
        if (!matcher.find()) {
            return Optional.empty();
        }
        byte[] privateKey = null;
        byte[] publicKey = null;
        try {
            privateKey = Base64.getDecoder().decode(matcher.group(1));
            if (privateKey.length != WireGuardKeys.KEY_LENGTH) {
                return Optional.empty();
            }
            publicKey = WireGuardKeys.publicKey(privateKey);
            return Optional.of(Base64.getEncoder().encodeToString(publicKey));
        } catch (IllegalArgumentException e) {
            // not base64; the message would not carry the key, but there is nothing useful in it either
            return Optional.empty();
        } finally {
            if (privateKey != null) {
                Arrays.fill(privateKey, (byte) 0);
            }
            if (publicKey != null) {
                Arrays.fill(publicKey, (byte) 0);
            }
        }
    }

    public static String removePeerBlock(String content, String name) {
        List<String> lines = Arrays.stream(content.split(System.lineSeparator())).toList();
        List<String> result = new ArrayList<>();

        boolean skip = false;
        String beginMarker = beginPeerMarker(name);
        String endMarker = endPeerMarker(name);

        for (String line : lines) {
            if (line.trim().equals(beginMarker)) {
                skip = true;
                continue;
            }
            if (line.trim().equals(endMarker)) {
                skip = false;
                continue;
            }
            if (!skip) {
                result.add(line);
            }
        }
        return result.stream().collect(Collectors.joining(System.lineSeparator()));
    }

    /**
     * Device configuration name may contain only letters, digits, '_' or '-'.
     */
    public static boolean isValidConfigurationName(String configurationName) {
        if (configurationName == null || configurationName.isEmpty()) {
            return false;
        }
        for (char character : configurationName.toCharArray()) {
            if (!(Character.isLetter(character) || Character.isDigit(character) || character == '_' || character == '-')) {
                return false;
            }
        }
        return true;
    }

    public static String generatePeerBlock(VpnKeys keys, String clientConfigName, String clientIp) {
        return """
                
                %s
                [Peer]
                PublicKey = %s
                PresharedKey = %s
                AllowedIPs = %s/32
                %s
                """.formatted(
                beginPeerMarker(clientConfigName),
                keys.publicKey(), keys.presharedKey(), clientIp,
                endPeerMarker(clientConfigName));
    }

    public static String generateUserConfig(VpnKeys keys, String clientIp, VpnServerConfiguration vpnServerConfiguration) {
        return """
                [Interface]
                PrivateKey = %s
                Address = %s/24
                DNS = %s
                
                [Peer]
                PublicKey = %s
                PresharedKey = %s
                Endpoint = %s:%d
                AllowedIPs = 0.0.0.0/0
                PersistentKeepalive = 25
                """.formatted(
                keys.privateKey(),
                clientIp,
                vpnServerConfiguration.dnsServers(),
                vpnServerConfiguration.publicKey(),
                keys.presharedKey(),
                vpnServerConfiguration.publicIp(),
                vpnServerConfiguration.port()
        );
    }

    public static byte[] generateQrPng(String wgConfiguration) {
        QRCodeWriter writer = new QRCodeWriter();
        try {
            BitMatrix bitMatrix = writer.encode(wgConfiguration, BarcodeFormat.QR_CODE, 300, 300, ENCODER_HINTS);

            ByteArrayOutputStream out = new ByteArrayOutputStream();
            MatrixToImageWriter.writeToStream(bitMatrix, "PNG", out);
            return out.toByteArray();
        } catch (WriterException e) {
            log.error("Error generating QR code", e);
        } catch (IOException e) {
            log.error("Error writing to image code!");
        }
        throw new CustomException("Can't generate QR code.");
    }

    private static String beginPeerMarker(String clientConfigName) {
        return "# BEGIN_PEER " + clientConfigName;
    }

    private static String endPeerMarker(String clientConfigName) {
        return "# END_PEER " + clientConfigName;
    }

    private VpnUtils() {
    }
}

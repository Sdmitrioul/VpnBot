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

import static com.dskroba.vpn.utils.ExecUtils.execSecret;

public final class VpnUtils {
    private static final Logger log = LogManager.getLogger(VpnUtils.class);

    private static final Pattern ALLOWED_IPS_PATTERN =
            Pattern.compile("AllowedIPs\\s*=\\s*(\\d+\\.\\d+\\.\\d+\\.\\d+)");
    /**
     * A base64-encoded 32 byte WireGuard key.
     */
    private static final Pattern KEY_PATTERN = Pattern.compile("[A-Za-z0-9+/]{43}=");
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

    public static VpnKeys generateKeys() {
        String clientPrivateKey = requireKey(execSecret(null, "wg", "genkey"), "private");
        String clientPublicKey = requireKey(execSecret(clientPrivateKey, "wg", "pubkey"), "public");
        String presharedKey = requireKey(execSecret(null, "wg", "genpsk"), "preshared");
        return new VpnKeys(clientPublicKey, clientPrivateKey, presharedKey);
    }

    /**
     * @return the key without surrounding whitespace, when it is a base64-encoded 32 byte WireGuard key
     */
    private static String requireKey(String output, String kind) {
        String key = output.strip();
        if (!KEY_PATTERN.matcher(key).matches()) {
            throw new CustomException("wg printed something other than a %s key".formatted(kind));
        }
        return key;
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

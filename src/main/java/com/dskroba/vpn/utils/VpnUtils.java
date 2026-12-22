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

public final class VpnUtils {
    private static final Logger log = LogManager.getLogger(VpnUtils.class);

    private static final Pattern PRIVATE_KEY_PATTERN = Pattern.compile("(?mi)^\\s*PrivateKey\\s*=\\s*(\\S+)\\s*$");
    private static final String BEGIN_PEER = "BEGIN_PEER";
    private static final String END_PEER = "END_PEER";
    /**
     * A peer marker line, trimmed: {@code # BEGIN_PEER <name>} or {@code # END_PEER <name>}. Recognized loosely
     * (any spaces, none after {@code #}), so that a marker edited by hand is still seen by the validation.
     */
    private static final Pattern PEER_MARKER = Pattern.compile("#\\s*(BEGIN_PEER|END_PEER)(?:\\s+(.*))?");
    /**
     * A line ending: {@code \n}, {@code \r\n} (one line ending, not two) or a lone {@code \r}.
     */
    private static final Pattern LINE_TERMINATOR = Pattern.compile("\\r\\n|\\n|\\r");
    private static final Pattern PUBLIC_KEY_PATTERN = Pattern.compile("(?i)PublicKey\\s*=\\s*(\\S*)");
    private static final Pattern WHITESPACE = Pattern.compile("\\s+");
    private static final Pattern LIST_SEPARATOR = Pattern.compile("[,\\s]+");
    private static final Map<EncodeHintType, Object> ENCODER_HINTS = Map.of(
            EncodeHintType.ERROR_CORRECTION, ErrorCorrectionLevel.M,
            EncodeHintType.MARGIN, 2);

    /**
     * Public keys of the peer blocks named {@code name}, between {@code # BEGIN_PEER <name>} and
     * {@code # END_PEER <name>}: normally one, none when there is no such block. The keys are returned as written,
     * not validated.
     *
     * @throws CustomException when the peer blocks are broken ({@link #validatePeerBlocks(String)}) or a block named
     *                         {@code name} doesn't have exactly one {@code PublicKey}: the peer to remove can't be
     *                         told for sure
     */
    public static List<String> peerPublicKeys(String content, String name) {
        List<Line> lines = lines(content);
        List<String> keys = new ArrayList<>();
        for (PeerBlock block : peerBlocks(lines)) {
            if (!block.name().equals(name)) {
                continue;
            }
            String key = null;
            for (int i = block.begin() + 1; i < block.end(); i++) {
                Matcher matcher = PUBLIC_KEY_PATTERN.matcher(lines.get(i).text().trim());
                if (matcher.matches()) {
                    if (key != null) {
                        throw new CustomException("Peer block " + name + " has more than one PublicKey");
                    }
                    key = matcher.group(1);
                }
            }
            if (key == null) {
                throw new CustomException("Peer block " + name + " has no PublicKey");
            }
            keys.add(key);
        }
        return keys;
    }

    /**
     * Every {@code [Peer]} section of the server configuration, in file order, whether it is inside a
     * {@code BEGIN_PEER} block or not. Only its public key and allowed IPs are read: never its preshared key.
     * The file is read the way {@code wg} reads it: anything after {@code #} is a comment, section names and keys are
     * case-insensitive, and {@code AllowedIPs} is a list separated by commas and/or spaces, which may be repeated.
     *
     * @throws CustomException when the peer blocks are broken ({@link #validatePeerBlocks(String)})
     */
    public static List<ServerPeer> serverPeers(String content) {
        List<Line> lines = lines(content);
        String[] blockOfLine = new String[lines.size()];
        for (PeerBlock block : peerBlocks(lines)) {
            Arrays.fill(blockOfLine, block.begin(), block.end() + 1, block.name());
        }
        List<ServerPeer> peers = new ArrayList<>();
        String blockName = null;
        String publicKey = null;
        List<String> allowedIps = null;
        for (int i = 0; i < lines.size(); i++) {
            String line = lines.get(i).text();
            int comment = line.indexOf('#');
            String text = (comment < 0 ? line : line.substring(0, comment)).trim();
            if (text.startsWith("[")) {
                if (allowedIps != null) {
                    peers.add(new ServerPeer(blockName, publicKey, List.copyOf(allowedIps)));
                }
                boolean peer = WHITESPACE.matcher(text).replaceAll("").equalsIgnoreCase("[Peer]");
                blockName = peer ? blockOfLine[i] : null;
                publicKey = null;
                allowedIps = peer ? new ArrayList<>() : null;
                continue;
            }
            int equals = text.indexOf('=');
            if (allowedIps == null || equals < 0) {
                continue;
            }
            String key = WHITESPACE.matcher(text.substring(0, equals)).replaceAll("");
            String value = text.substring(equals + 1).trim();
            if (key.equalsIgnoreCase("PublicKey")) {
                // like wg, the last one counts
                publicKey = value;
            } else if (key.equalsIgnoreCase("AllowedIPs")) {
                for (String entry : LIST_SEPARATOR.split(value)) {
                    if (!entry.isEmpty()) {
                        allowedIps.add(entry);
                    }
                }
            }
        }
        if (allowedIps != null) {
            peers.add(new ServerPeer(blockName, publicKey, List.copyOf(allowedIps)));
        }
        return peers;
    }

    /**
     * Checks that every {@code # BEGIN_PEER <name>} is followed by its {@code # END_PEER <name>} before any other
     * marker: no nested, unclosed or unopened blocks, no markers without a name. Blocks may share a name.
     *
     * @throws CustomException naming the first problem and its line
     */
    public static void validatePeerBlocks(String content) {
        peerBlocks(lines(content));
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

    /**
     * Removes every block named {@code name}. A blank line right before a block goes with it when the block is
     * followed by a blank line or the end of the file (once the blocks are removed): the blank line separated the
     * block from what was before it. When another line follows the block directly (blocks without blank lines
     * between them), the blank line stays, separating what was before from that line. The other lines are kept as
     * they are, with their line endings, so the file keeps its trailing newline.
     *
     * @throws CustomException when the peer blocks are broken ({@link #validatePeerBlocks(String)})
     */
    public static String removePeerBlock(String content, String name) {
        List<Line> lines = lines(content);
        boolean[] removed = new boolean[lines.size()];
        List<PeerBlock> blocks = peerBlocks(lines).stream().filter(block -> block.name().equals(name)).toList();
        for (PeerBlock block : blocks) {
            Arrays.fill(removed, block.begin(), block.end() + 1, true);
        }
        for (PeerBlock block : blocks) {
            int after = block.end() + 1;
            while (after < lines.size() && removed[after]) {
                after++;
            }
            boolean blankOrEndAfter = after == lines.size() || lines.get(after).text().isBlank();
            int before = block.begin() - 1;
            if (blankOrEndAfter && before >= 0 && !removed[before] && lines.get(before).text().isBlank()) {
                removed[before] = true;
            }
        }
        StringBuilder result = new StringBuilder(content.length());
        for (int i = 0; i < lines.size(); i++) {
            if (!removed[i]) {
                result.append(lines.get(i).text()).append(lines.get(i).terminator());
            }
        }
        return result.toString();
    }

    /**
     * Appends a block from {@link #generatePeerBlock} after one blank line, in the line ending style of
     * {@code content}. The existing content is not changed: a newline is added when it doesn't end with one, and the
     * blank line only when it doesn't end with one, so the block never ends up on the previous line.
     */
    public static String appendPeerBlock(String content, String block) {
        String separator = lineSeparatorOf(content);
        StringBuilder result = new StringBuilder(content);
        List<Line> lines = lines(content);
        if (!lines.isEmpty()) {
            Line last = lines.getLast();
            if (last.terminator().isEmpty()) {
                result.append(separator);
            }
            if (!last.text().isBlank()) {
                result.append(separator);
            }
        }
        result.append(LINE_TERMINATOR.matcher(block).replaceAll(separator));
        return result.toString();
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

    /**
     * The client configuration. Its {@code Address} is the client's single address, {@code /32}: the server routes
     * only that address to the client ({@code AllowedIPs = <ip>/32} on the server), and the client sends everything
     * through the tunnel with {@code AllowedIPs = 0.0.0.0/0}, so it needs no on-link route for the VPN subnet, which
     * could also clash with a local network that uses the same range.
     */
    public static String generateUserConfig(VpnKeys keys, String clientIp, VpnServerConfiguration vpnServerConfiguration) {
        return """
                [Interface]
                PrivateKey = %s
                Address = %s/32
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
        return "# " + BEGIN_PEER + " " + clientConfigName;
    }

    private static String endPeerMarker(String clientConfigName) {
        return "# " + END_PEER + " " + clientConfigName;
    }

    /**
     * {@code \r\n} when the first line ends with it, otherwise {@code \n}.
     */
    private static String lineSeparatorOf(String content) {
        Matcher matcher = LINE_TERMINATOR.matcher(content);
        return matcher.find() && matcher.group().equals("\r\n") ? "\r\n" : "\n";
    }

    /**
     * The lines of {@code content}, each with its own line ending; the last one has none when the content doesn't
     * end with a newline. Joining them gives back {@code content}.
     */
    private static List<Line> lines(String content) {
        List<Line> lines = new ArrayList<>();
        Matcher matcher = LINE_TERMINATOR.matcher(content);
        int start = 0;
        while (matcher.find()) {
            lines.add(new Line(content.substring(start, matcher.start()), matcher.group()));
            start = matcher.end();
        }
        if (start < content.length()) {
            lines.add(new Line(content.substring(start), ""));
        }
        return lines;
    }

    /**
     * The peer blocks, in file order.
     *
     * @throws CustomException when a marker has no name, a block is opened inside another one, is closed by a marker
     *                         of another name, isn't closed, or a marker closes no block
     */
    private static List<PeerBlock> peerBlocks(List<Line> lines) {
        List<PeerBlock> blocks = new ArrayList<>();
        String openName = null;
        int openLine = -1;
        for (int i = 0; i < lines.size(); i++) {
            Matcher matcher = PEER_MARKER.matcher(lines.get(i).text().trim());
            if (!matcher.matches()) {
                continue;
            }
            String marker = matcher.group(1);
            String name = matcher.group(2) == null ? "" : matcher.group(2).trim();
            if (name.isEmpty()) {
                throw new CustomException("%s without a peer name on line %d".formatted(marker, i + 1));
            }
            if (marker.equals(BEGIN_PEER)) {
                if (openName != null) {
                    throw new CustomException("%s %s on line %d is not closed before %s %s on line %d"
                            .formatted(BEGIN_PEER, openName, openLine + 1, BEGIN_PEER, name, i + 1));
                }
                openName = name;
                openLine = i;
            } else {
                if (openName == null) {
                    throw new CustomException("%s %s on line %d has no %s before it"
                            .formatted(END_PEER, name, i + 1, BEGIN_PEER));
                }
                if (!openName.equals(name)) {
                    throw new CustomException("%s %s on line %d is closed by %s %s on line %d"
                            .formatted(BEGIN_PEER, openName, openLine + 1, END_PEER, name, i + 1));
                }
                blocks.add(new PeerBlock(name, openLine, i));
                openName = null;
            }
        }
        if (openName != null) {
            throw new CustomException("%s %s on line %d has no %s"
                    .formatted(BEGIN_PEER, openName, openLine + 1, END_PEER));
        }
        return blocks;
    }

    /**
     * A {@code [Peer]} section of the server configuration.
     *
     * @param blockName  the name of the {@code BEGIN_PEER} block around its {@code [Peer]} line, {@code null} when it
     *                   is outside any block
     * @param publicKey  as written, not validated; {@code null} when there is none (an empty string when it is empty)
     * @param allowedIps as written, e.g. {@code 10.7.0.2/32}
     */
    public record ServerPeer(String blockName, String publicKey, List<String> allowedIps) {
    }

    private record Line(String text, String terminator) {
    }

    /**
     * @param begin index of the {@code BEGIN_PEER} line
     * @param end   index of the {@code END_PEER} line
     */
    private record PeerBlock(String name, int begin, int end) {
    }

    private VpnUtils() {
    }
}

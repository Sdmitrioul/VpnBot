package com.dskroba.vpn.utils;

import org.junit.jupiter.api.Test;

import com.dskroba.vpn.exception.CustomException;
import com.dskroba.vpn.type.VpnKeys;

import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class VpnUtilsTest {
    @Test
    public void getNextIPBasic() {
        assertEquals("10.7.0.2", VpnUtils.getNextPeerIp("""
                [Interface]
                Address = 10.7.0.1/24
                PrivateKey = <server_pr_key>
                ListenPort = 80
                PostUp = iptables -A FORWARD -i wg0 -j ACCEPT; iptables -t nat -A POSTROUTING -o ppp0 -j MASQUERADE
                PostDown = iptables -D FORWARD -i wg0 -j ACCEPT; iptables -t nat -D POSTROUTING -o ppp0 -j MASQUERADE
                
                
                # BEGIN_PEER ****
                [Peer]
                PublicKey = <maskerd-key>
                PresharedKey = <presh-key>
                AllowedIPs = 10.7.0.21/32
                # END_PEER ****
                """, "10.7.0.1").get());
    }

    @Test
    public void getNextIP() {
        assertEquals("10.7.0.2", VpnUtils.getNextPeerIp("""
                [Interface]
                Address = 10.7.0.1/24
                PrivateKey = <server_pr_key>
                ListenPort = 80
                PostUp = iptables -A FORWARD -i wg0 -j ACCEPT; iptables -t nat -A POSTROUTING -o ppp0 -j MASQUERADE
                PostDown = iptables -D FORWARD -i wg0 -j ACCEPT; iptables -t nat -D POSTROUTING -o ppp0 -j MASQUERADE
                """, "10.7.0.1").get());
    }

    @Test
    public void getNextIPBigFile() {
        assertEquals("10.7.0.3", VpnUtils.getNextPeerIp("""
                [Interface]
                Address = 10.7.0.1/24
                PrivateKey = <server_pr_key>
                ListenPort = 80
                PostUp = iptables -A FORWARD -i wg0 -j ACCEPT; iptables -t nat -A POSTROUTING -o ppp0 -j MASQUERADE
                PostDown = iptables -D FORWARD -i wg0 -j ACCEPT; iptables -t nat -D POSTROUTING -o ppp0 -j MASQUERADE
                
                
                # BEGIN_PEER ****
                [Peer]
                PublicKey = <maskerd-key>
                PresharedKey = <presh-key>
                AllowedIPs = 10.7.0.21/32
                # END_PEER ****
                # BEGIN_PEER ****
                [Peer]
                PublicKey = <maskerd-key>
                PresharedKey = <presh-key>
                AllowedIPs = 10.7.0.2/32
                # END_PEER ****
                # BEGIN_PEER ****
                [Peer]
                PublicKey = <maskerd-key>
                PresharedKey = <presh-key>
                AllowedIPs = 10.7.0.4/32
                # END_PEER ****
                # BEGIN_PEER ****
                [Peer]
                PublicKey = <maskerd-key>
                PresharedKey = <presh-key>
                AllowedIPs = 10.7.0.5/32
                # END_PEER ****
                # BEGIN_PEER ****
                [Peer]
                PublicKey = <maskerd-key>
                PresharedKey = <presh-key>
                AllowedIPs = 10.7.0.6/32
                # END_PEER ****
                # BEGIN_PEER ****
                [Peer]
                PublicKey = <maskerd-key>
                PresharedKey = <presh-key>
                AllowedIPs = 10.7.0.7/32
                # END_PEER ****
                # BEGIN_PEER ****
                [Peer]
                PublicKey = <maskerd-key>
                PresharedKey = <presh-key>
                AllowedIPs = 10.7.0.8/32
                # END_PEER ****
                # BEGIN_PEER ****
                [Peer]
                PublicKey = <maskerd-key>
                PresharedKey = <presh-key>
                AllowedIPs = 10.7.0.9/32
                # END_PEER ****
                # BEGIN_PEER ****
                [Peer]
                PublicKey = <maskerd-key>
                PresharedKey = <presh-key>
                AllowedIPs = 10.7.0.10/32
                # END_PEER ****
                """, "10.7.0.1").get());
    }

    @Test
    public void removePeer() {
        assertEquals("""
                        [Interface]
                        Address = 10.7.0.1/24
                        PrivateKey = <server_pr_key>
                        ListenPort = 80
                        PostUp = iptables -A FORWARD -i wg0 -j ACCEPT; iptables -t nat -A POSTROUTING -o ppp0 -j MASQUERADE
                        PostDown = iptables -D FORWARD -i wg0 -j ACCEPT; iptables -t nat -D POSTROUTING -o ppp0 -j MASQUERADE
                        
                        """,
                VpnUtils.removePeerBlock("""
                        [Interface]
                        Address = 10.7.0.1/24
                        PrivateKey = <server_pr_key>
                        ListenPort = 80
                        PostUp = iptables -A FORWARD -i wg0 -j ACCEPT; iptables -t nat -A POSTROUTING -o ppp0 -j MASQUERADE
                        PostDown = iptables -D FORWARD -i wg0 -j ACCEPT; iptables -t nat -D POSTROUTING -o ppp0 -j MASQUERADE
                        
                        
                        # BEGIN_PEER ****
                        [Peer]
                        PublicKey = <maskerd-key>
                        PresharedKey = <presh-key>
                        AllowedIPs = 10.7.0.21/32
                        # END_PEER ****""", "****"));
    }

    @Test
    public void removePeerTwo() {
        assertEquals("""
                        [Interface]
                        Address = 10.7.0.1/24
                        PrivateKey = <server_pr_key>
                        ListenPort = 80
                        PostUp = iptables -A FORWARD -i wg0 -j ACCEPT; iptables -t nat -A POSTROUTING -o ppp0 -j MASQUERADE
                        PostDown = iptables -D FORWARD -i wg0 -j ACCEPT; iptables -t nat -D POSTROUTING -o ppp0 -j MASQUERADE
                        
                        # BEGIN_PEER bla
                        [Peer]
                        PublicKey = <maskerd-key>
                        PresharedKey = <presh-key>
                        AllowedIPs = 10.7.0.10/32
                        # END_PEER bla
                        """,
                VpnUtils.removePeerBlock("""
                        [Interface]
                        Address = 10.7.0.1/24
                        PrivateKey = <server_pr_key>
                        ListenPort = 80
                        PostUp = iptables -A FORWARD -i wg0 -j ACCEPT; iptables -t nat -A POSTROUTING -o ppp0 -j MASQUERADE
                        PostDown = iptables -D FORWARD -i wg0 -j ACCEPT; iptables -t nat -D POSTROUTING -o ppp0 -j MASQUERADE
                        
                        # BEGIN_PEER bla
                        [Peer]
                        PublicKey = <maskerd-key>
                        PresharedKey = <presh-key>
                        AllowedIPs = 10.7.0.10/32
                        # END_PEER bla
                        
                        # BEGIN_PEER ****
                        [Peer]
                        PublicKey = <maskerd-key>
                        PresharedKey = <presh-key>
                        AllowedIPs = 10.7.0.21/32
                        # END_PEER ****""", "****"));

        assertEquals("""
                        [Interface]
                        Address = 10.7.0.1/24
                        PrivateKey = <server_pr_key>
                        ListenPort = 80
                        PostUp = iptables -A FORWARD -i wg0 -j ACCEPT; iptables -t nat -A POSTROUTING -o ppp0 -j MASQUERADE
                        PostDown = iptables -D FORWARD -i wg0 -j ACCEPT; iptables -t nat -D POSTROUTING -o ppp0 -j MASQUERADE
                        
                        # BEGIN_PEER ****
                        [Peer]
                        PublicKey = <maskerd-key>
                        PresharedKey = <presh-key>
                        AllowedIPs = 10.7.0.21/32
                        # END_PEER ****""",
                VpnUtils.removePeerBlock("""
                        [Interface]
                        Address = 10.7.0.1/24
                        PrivateKey = <server_pr_key>
                        ListenPort = 80
                        PostUp = iptables -A FORWARD -i wg0 -j ACCEPT; iptables -t nat -A POSTROUTING -o ppp0 -j MASQUERADE
                        PostDown = iptables -D FORWARD -i wg0 -j ACCEPT; iptables -t nat -D POSTROUTING -o ppp0 -j MASQUERADE
                        
                        # BEGIN_PEER bla
                        [Peer]
                        PublicKey = <maskerd-key>
                        PresharedKey = <presh-key>
                        AllowedIPs = 10.7.0.10/32
                        # END_PEER bla
                        
                        # BEGIN_PEER ****
                        [Peer]
                        PublicKey = <maskerd-key>
                        PresharedKey = <presh-key>
                        AllowedIPs = 10.7.0.21/32
                        # END_PEER ****""", "bla"));
    }

    @Test
    public void peerPublicKeys() {
        String content = """
                [Interface]
                Address = 10.7.0.1/24
                PrivateKey = <server_pr_key>
                
                # BEGIN_PEER 0_iphone
                [Peer]
                PublicKey = <iphone-key>
                PresharedKey = <presh-key>
                AllowedIPs = 10.7.0.2/32
                # END_PEER 0_iphone
                
                # BEGIN_PEER 0_iphone2
                [Peer]
                publickey=<iphone2-key>
                AllowedIPs = 10.7.0.3/32
                # END_PEER 0_iphone2
                """;
        assertEquals(List.of("<iphone-key>"), VpnUtils.peerPublicKeys(content, "0_iphone"));
        assertEquals(List.of("<iphone2-key>"), VpnUtils.peerPublicKeys(content, "0_iphone2"));
        assertEquals(List.of(), VpnUtils.peerPublicKeys(content, "0_laptop"));
        assertEquals(List.of("<iphone-key>"), VpnUtils.peerPublicKeys(content.replace("\n", "\r\n"), "0_iphone"));
    }

    @Test
    public void peerPublicKeysOfBrokenBlocks() {
        String block = """
                # BEGIN_PEER 0_iphone
                [Peer]
                PublicKey = <iphone-key>
                # END_PEER 0_iphone
                """;
        String withoutEnd = "# BEGIN_PEER 0_iphone\n[Peer]\nPublicKey = <iphone-key>\n";
        assertThrows(CustomException.class, () -> VpnUtils.peerPublicKeys(withoutEnd, "0_iphone"));
        assertThrows(CustomException.class, () -> VpnUtils.peerPublicKeys(withoutEnd + block, "0_iphone"));
        assertThrows(CustomException.class, () -> VpnUtils.peerPublicKeys("# END_PEER 0_iphone\n", "0_iphone"));
        assertThrows(CustomException.class,
                () -> VpnUtils.peerPublicKeys(block.replace("PublicKey = <iphone-key>", "[Peer]"), "0_iphone"));
        assertThrows(CustomException.class, () -> VpnUtils.peerPublicKeys(
                block.replace("[Peer]", "PublicKey = <other-key>"), "0_iphone"));
        assertEquals(List.of("<iphone-key>", "<iphone-key>"), VpnUtils.peerPublicKeys(block + block, "0_iphone"));
    }

    @Test
    public void clientPublicKey() {
        for (int i = 0; i < 20; i++) {
            VpnKeys keys = WireGuardKeys.generate();
            String conf = "[Interface]\nPrivateKey = %s\nAddress = 10.7.0.2/24\n\n[Peer]\nPublicKey = server\n"
                    .formatted(keys.privateKey());
            assertEquals(Optional.of(keys.publicKey()), VpnUtils.clientPublicKey(conf));
            assertEquals(Optional.of(keys.publicKey()), VpnUtils.clientPublicKey(conf.replace("\n", "\r\n")));
        }
        assertEquals(Optional.empty(), VpnUtils.clientPublicKey(null));
        assertEquals(Optional.empty(), VpnUtils.clientPublicKey("[Interface]\nAddress = 10.7.0.2/24\n"));
        assertEquals(Optional.empty(), VpnUtils.clientPublicKey("[Interface]\nPrivateKey = k\n"));
        assertEquals(Optional.empty(), VpnUtils.clientPublicKey("[Interface]\nPrivateKey = not*base64\n"));
        assertEquals(Optional.empty(), VpnUtils.clientPublicKey("[Interface]\nPrivateKey = AAAA\n"));
    }

    private static final String HEADER = """
            [Interface]
            Address = 10.7.0.1/24
            ListenPort = 51820
            """;
    private static final String IPHONE = """
            # BEGIN_PEER 0_iphone
            [Peer]
            PublicKey = <iphone-key>
            AllowedIPs = 10.7.0.2/32
            # END_PEER 0_iphone
            """;
    private static final String LAPTOP = """
            # BEGIN_PEER 0_laptop
            [Peer]
            PublicKey = <laptop-key>
            AllowedIPs = 10.7.0.3/32
            # END_PEER 0_laptop
            """;

    @Test
    public void validatePeerBlocksAcceptsBalancedBlocks() {
        VpnUtils.validatePeerBlocks("");
        VpnUtils.validatePeerBlocks(HEADER);
        VpnUtils.validatePeerBlocks(HEADER + "\n" + IPHONE + LAPTOP + "\n" + IPHONE);
        VpnUtils.validatePeerBlocks((HEADER + "\n" + IPHONE).replace("\n", "\r\n"));
        // the last line without a newline, markers indented or with extra spaces
        VpnUtils.validatePeerBlocks(HEADER + "  #  BEGIN_PEER   0_iphone  \n[Peer]\n\t# END_PEER 0_iphone");
        // not markers
        VpnUtils.validatePeerBlocks(HEADER + "# BEGIN_PEERS are below\n# begin_peer x\nPostUp = echo # END_PEER x\n");
    }

    @Test
    public void validatePeerBlocksRefusesUnbalancedMarkers() {
        String unclosed = HEADER + "# BEGIN_PEER 0_iphone\n[Peer]\n";
        String nested = "# BEGIN_PEER 0_iphone\n" + LAPTOP + "# END_PEER 0_iphone\n";
        String mismatched = IPHONE.replace("# END_PEER 0_iphone", "# END_PEER 0_laptop");
        String orphanEnd = HEADER + "# END_PEER 0_iphone\n";
        String endTwice = IPHONE + "# END_PEER 0_iphone\n";
        String noName = "# BEGIN_PEER\n[Peer]\n# END_PEER\n";
        String unclosedBeforeAnother = unclosed + LAPTOP;
        for (String content : new String[]{unclosed, nested, mismatched, orphanEnd, endTwice, noName,
                unclosedBeforeAnother, unclosed.replace("\n", "\r\n"), "#BEGIN_PEER x\n"}) {
            CustomException e = assertThrows(CustomException.class, () -> VpnUtils.validatePeerBlocks(content),
                    content);
            assertTrue(e.getMessage().contains("line "), e.getMessage());
            assertThrows(CustomException.class, () -> VpnUtils.removePeerBlock(content, "0_laptop"), content);
            assertThrows(CustomException.class, () -> VpnUtils.peerPublicKeys(content, "0_laptop"), content);
        }
    }

    @Test
    public void removePeerBlockTakesTheBlankLineBeforeIt() {
        assertEquals(HEADER + "\n" + LAPTOP, VpnUtils.removePeerBlock(HEADER + "\n" + IPHONE + "\n" + LAPTOP, "0_iphone"));
        assertEquals(HEADER + "\n" + IPHONE, VpnUtils.removePeerBlock(HEADER + "\n" + IPHONE + "\n" + LAPTOP, "0_laptop"));
        assertEquals(HEADER, VpnUtils.removePeerBlock(HEADER + "\n" + IPHONE, "0_iphone"));
        // only one blank line
        assertEquals(HEADER + "\n", VpnUtils.removePeerBlock(HEADER + "\n\n" + IPHONE, "0_iphone"));
        // a line with spaces only is blank
        assertEquals(HEADER, VpnUtils.removePeerBlock(HEADER + "  \t\n" + IPHONE, "0_iphone"));
    }

    @Test
    public void removePeerBlockKeepsOtherContentBeforeIt() {
        // blocks without blank lines between them, as in the server's file
        assertEquals(HEADER + IPHONE, VpnUtils.removePeerBlock(HEADER + IPHONE + LAPTOP, "0_laptop"));
        assertEquals(HEADER + LAPTOP, VpnUtils.removePeerBlock(HEADER + IPHONE + LAPTOP, "0_iphone"));
        assertEquals(LAPTOP, VpnUtils.removePeerBlock(IPHONE + LAPTOP, "0_iphone"));
        assertEquals("", VpnUtils.removePeerBlock(IPHONE, "0_iphone"));
        assertEquals("# comment\n", VpnUtils.removePeerBlock("# comment\n" + IPHONE, "0_iphone"));
    }

    @Test
    public void removePeerBlockKeepsTheBlankLineBeforeBlocksWithoutBlankLinesBetweenThem() {
        // as in the server's file: a blank line after [Interface], then blocks without blank lines between them
        String tablet = IPHONE.replace("0_iphone", "0_tablet");
        String content = HEADER + "\n" + IPHONE + LAPTOP + tablet;
        assertEquals(HEADER + "\n" + LAPTOP + tablet, VpnUtils.removePeerBlock(content, "0_iphone"));
        assertEquals(HEADER + "\n" + IPHONE + tablet, VpnUtils.removePeerBlock(content, "0_laptop"));
        assertEquals(HEADER + "\n" + IPHONE + LAPTOP, VpnUtils.removePeerBlock(content, "0_tablet"));
        // the blank line goes when nothing but blocks of the name follow
        assertEquals(HEADER, VpnUtils.removePeerBlock(HEADER + "\n" + IPHONE + IPHONE, "0_iphone"));
        assertEquals(HEADER + "\n" + LAPTOP,
                VpnUtils.removePeerBlock(HEADER + "\n" + IPHONE + IPHONE + "\n" + LAPTOP, "0_iphone"));
        assertEquals(HEADER + "\n" + LAPTOP,
                VpnUtils.removePeerBlock(HEADER + "\n" + IPHONE + IPHONE + LAPTOP, "0_iphone"));
    }

    @Test
    public void removePeerBlockKeepsTheTrailingNewline() {
        assertEquals(HEADER + "\n" + LAPTOP, VpnUtils.removePeerBlock(HEADER + "\n" + LAPTOP + "\n" + IPHONE, "0_iphone"));
        String withoutNewline = HEADER + "\n" + LAPTOP + "\n" + IPHONE.stripTrailing();
        assertEquals(HEADER + "\n" + LAPTOP, VpnUtils.removePeerBlock(withoutNewline, "0_iphone"));
        String lastLineWithoutNewline = HEADER + "\n" + IPHONE + "\n" + LAPTOP.stripTrailing();
        assertEquals(HEADER + "\n" + LAPTOP.stripTrailing(), VpnUtils.removePeerBlock(lastLineWithoutNewline, "0_iphone"));
        // nothing to remove: unchanged
        assertEquals(lastLineWithoutNewline, VpnUtils.removePeerBlock(lastLineWithoutNewline, "0_tablet"));
    }

    @Test
    public void removePeerBlockKeepsCrLf() {
        String content = (HEADER + "\n" + IPHONE + "\n" + LAPTOP).replace("\n", "\r\n");
        assertEquals((HEADER + "\n" + LAPTOP).replace("\n", "\r\n"), VpnUtils.removePeerBlock(content, "0_iphone"));
        assertEquals((HEADER + "\n" + IPHONE).replace("\n", "\r\n"), VpnUtils.removePeerBlock(content, "0_laptop"));
        // mixed line endings stay as they are
        String mixed = HEADER + "\r\n" + IPHONE.replace("\n", "\r\n") + "\n" + LAPTOP;
        assertEquals(HEADER + "\r\n" + IPHONE.replace("\n", "\r\n"), VpnUtils.removePeerBlock(mixed, "0_laptop"));
    }

    @Test
    public void removePeerBlockRemovesEveryBlockOfTheName() {
        assertEquals(HEADER + "\n" + LAPTOP,
                VpnUtils.removePeerBlock(HEADER + "\n" + IPHONE + "\n" + LAPTOP + "\n" + IPHONE, "0_iphone"));
        assertEquals(HEADER + LAPTOP, VpnUtils.removePeerBlock(HEADER + IPHONE + IPHONE + LAPTOP + IPHONE, "0_iphone"));
        assertEquals(HEADER, VpnUtils.removePeerBlock(HEADER + "\n" + IPHONE + "\n" + IPHONE, "0_iphone"));
    }

    @Test
    public void appendPeerBlockSeparatesItByOneBlankLine() {
        assertEquals(HEADER + "\n" + IPHONE, VpnUtils.appendPeerBlock(HEADER, IPHONE));
        assertEquals(HEADER + "\n" + IPHONE, VpnUtils.appendPeerBlock(HEADER.stripTrailing(), IPHONE));
        assertEquals(HEADER + "\n" + IPHONE, VpnUtils.appendPeerBlock(HEADER + "\n", IPHONE));
        assertEquals(HEADER + "\n\n" + IPHONE, VpnUtils.appendPeerBlock(HEADER + "\n\n", IPHONE));
        assertEquals(IPHONE, VpnUtils.appendPeerBlock("", IPHONE));
        assertEquals(HEADER + IPHONE + "\n" + LAPTOP, VpnUtils.appendPeerBlock(HEADER + IPHONE, LAPTOP));
        // in the file's line endings
        String crLf = HEADER.replace("\n", "\r\n");
        assertEquals((HEADER + "\n" + IPHONE).replace("\n", "\r\n"), VpnUtils.appendPeerBlock(crLf, IPHONE));
        assertEquals((HEADER + "\n" + IPHONE).replace("\n", "\r\n"), VpnUtils.appendPeerBlock(crLf.stripTrailing(), IPHONE));
    }

    @Test
    public void appendedBlockIsRemovedWithoutATrace() {
        VpnKeys keys = WireGuardKeys.generate();
        String block = VpnUtils.generatePeerBlock(keys, "0_tablet", "10.7.0.4");
        for (String content : new String[]{HEADER, HEADER + "\n" + IPHONE, (HEADER + "\n" + IPHONE).replace("\n", "\r\n")}) {
            String appended = VpnUtils.appendPeerBlock(content, block);
            VpnUtils.validatePeerBlocks(appended);
            assertEquals(List.of(keys.publicKey()), VpnUtils.peerPublicKeys(appended, "0_tablet"));
            assertEquals(content, VpnUtils.removePeerBlock(appended, "0_tablet"));
        }
    }
}

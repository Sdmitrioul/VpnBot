package com.dskroba.vpn.utils;

import org.junit.jupiter.api.Test;

import com.dskroba.vpn.exception.CustomException;
import com.dskroba.vpn.type.VpnKeys;

import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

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
}

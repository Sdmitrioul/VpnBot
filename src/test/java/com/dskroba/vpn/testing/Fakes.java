package com.dskroba.vpn.testing;

import com.dskroba.vpn.principal.Principal;
import com.dskroba.vpn.principal.PrincipalService;
import com.dskroba.vpn.service.VpnService;
import com.dskroba.vpn.type.VpnServerConfiguration;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

public final class Fakes {
    public static final byte[] PNG = {(byte) 0x89, 'P', 'N', 'G', 1, 2, 3};

    public static final class InMemoryPrincipalService implements PrincipalService {
        public final Map<Long, Principal> principals = new LinkedHashMap<>();
        public RuntimeException failOnSave;

        @Override
        public Principal savePrincipal(Principal principal) {
            if (failOnSave != null) {
                throw failOnSave;
            }
            principals.put(principal.id(), principal);
            return principal;
        }

        @Override
        public Principal getPrincipal(long id) {
            return principals.get(id);
        }

        @Override
        public List<Principal> getAllPrincipals() {
            return List.copyOf(principals.values());
        }
    }

    /**
     * Records peers instead of running {@code wg} and changing a server configuration file.
     */
    public static final class FakeVpnService extends VpnService {
        public final List<String> peers = new ArrayList<>();
        public final List<String> deleted = new ArrayList<>();
        private int nextIp = 2;

        public FakeVpnService() {
            super("/nonexistent/wg0.conf",
                    new VpnServerConfiguration("1.2.3.4", 51820, "serverKey", "8.8.8.8", "wg0", "10.7.0.1"));
        }

        @Override
        public synchronized UserConfiguration createUserConfiguration(String configurationName) {
            peers.add(configurationName);
            String conf = """
                    [Interface]
                    PrivateKey = private-%s
                    Address = 10.7.0.%d/24
                    DNS = 8.8.8.8
                    """.formatted(configurationName, nextIp++);
            return new UserConfiguration(conf.getBytes(StandardCharsets.UTF_8), PNG);
        }

        @Override
        public synchronized void deleteUserConfig(String userConfiguration) {
            peers.remove(userConfiguration);
            deleted.add(userConfiguration);
        }
    }

    private Fakes() {
    }
}

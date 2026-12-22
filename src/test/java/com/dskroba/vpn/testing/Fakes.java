package com.dskroba.vpn.testing;

import com.dskroba.vpn.principal.Principal;
import com.dskroba.vpn.principal.PrincipalService;
import com.dskroba.vpn.service.VpnService;
import com.dskroba.vpn.type.VpnKeys;
import com.dskroba.vpn.type.VpnServerConfiguration;
import com.dskroba.vpn.utils.CommandRunner;
import com.dskroba.vpn.utils.ExecUtils;
import com.dskroba.vpn.utils.VpnUtils;
import com.dskroba.vpn.utils.WireGuardCli;
import com.dskroba.vpn.utils.WireGuardKeys;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.function.Predicate;

public final class Fakes {
    public static final byte[] PNG = {(byte) 0x89, 'P', 'N', 'G', 1, 2, 3};

    public static final class InMemoryPrincipalService implements PrincipalService {
        public final Map<Long, Principal> principals = new LinkedHashMap<>();
        public RuntimeException failOnSave;
        public RuntimeException failOnGetAll;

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
            if (failOnGetAll != null) {
                throw failOnGetAll;
            }
            return List.copyOf(principals.values());
        }
    }

    /**
     * Records peers instead of running {@code wg} and changing a server configuration file.
     */
    public static final class FakeVpnService extends VpnService {
        public final List<String> peers = new ArrayList<>();
        public final List<String> deleted = new ArrayList<>();
        /**
         * Public keys of the peers created, by peer name.
         */
        public final Map<String, String> publicKeys = new LinkedHashMap<>();
        /**
         * The known public keys passed with each delete, in the order of {@link #deleted}.
         */
        public final List<Set<String>> deletedKeys = new ArrayList<>();
        public RuntimeException failOnDelete;
        /**
         * The server configuration's peers; {@link #serverPeers()} throws {@link #fileFailure} when set.
         */
        public List<VpnUtils.ServerPeer> serverPeers = new ArrayList<>();
        public RuntimeException fileFailure;
        /**
         * The running interface's peers: allowed IPs and activity by public key. Both throw {@link #liveFailure}
         * when set.
         */
        public Map<String, List<String>> liveAllowedIps = new LinkedHashMap<>();
        public Map<String, WireGuardCli.PeerActivity> liveActivity = new LinkedHashMap<>();
        public RuntimeException liveFailure;
        private int nextIp = 2;

        public FakeVpnService() {
            super("/nonexistent/wg0.conf",
                    new VpnServerConfiguration("1.2.3.4", 51820, "serverKey", "8.8.8.8", "wg0", "10.7.0.1"));
        }

        @Override
        public synchronized UserConfiguration createUserConfiguration(String configurationName) {
            peers.add(configurationName);
            VpnKeys keys = WireGuardKeys.generate();
            publicKeys.put(configurationName, keys.publicKey());
            String conf = """
                    [Interface]
                    PrivateKey = %s
                    Address = 10.7.0.%d/32
                    DNS = 8.8.8.8
                    """.formatted(keys.privateKey(), nextIp++);
            return new UserConfiguration(conf.getBytes(StandardCharsets.UTF_8), PNG);
        }

        @Override
        public synchronized void deleteUserConfig(String userConfiguration, Collection<String> knownPublicKeys) {
            deleted.add(userConfiguration);
            deletedKeys.add(Set.copyOf(knownPublicKeys));
            if (failOnDelete != null) {
                throw failOnDelete;
            }
            peers.remove(userConfiguration);
        }

        @Override
        public synchronized List<VpnUtils.ServerPeer> serverPeers() {
            if (fileFailure != null) {
                throw fileFailure;
            }
            return List.copyOf(serverPeers);
        }

        @Override
        public synchronized Map<String, List<String>> liveAllowedIps() {
            if (liveFailure != null) {
                throw liveFailure;
            }
            return new LinkedHashMap<>(liveAllowedIps);
        }

        @Override
        public synchronized Map<String, WireGuardCli.PeerActivity> livePeerActivity() {
            if (liveFailure != null) {
                throw liveFailure;
            }
            return new LinkedHashMap<>(liveActivity);
        }
    }

    /**
     * Records commands instead of running them. For a {@code wg set ... preshared-key <file>} it also records the
     * file as it is while the command runs, since it is deleted afterwards.
     */
    public static final class RecordingCommandRunner implements CommandRunner {
        public final List<List<String>> commands = new ArrayList<>();
        public final List<KeyFile> keyFiles = new ArrayList<>();
        /**
         * Commands to fail, like {@code wg} exiting with a non-zero code.
         */
        public Predicate<List<String>> failWhen = command -> false;
        /**
         * Commands run with {@link #runQuietly}, e.g. {@code wg show wg0 allowed-ips}, apart from {@link #commands}.
         */
        public final List<List<String>> quietCommands = new ArrayList<>();
        /**
         * The output of a command run quietly; none by default (an interface without peers).
         */
        public Function<List<String>, String> quietOutput = command -> "";
        public Predicate<List<String>> failQuietlyWhen = command -> false;

        @Override
        public synchronized String run(List<String> command) {
            commands.add(List.copyOf(command));
            int keyFileIndex = command.indexOf("preshared-key");
            if (keyFileIndex >= 0) {
                Path file = Path.of(command.get(keyFileIndex + 1));
                try {
                    keyFiles.add(new KeyFile(file, Files.readString(file), Files.getPosixFilePermissions(file)));
                } catch (IOException e) {
                    throw new UncheckedIOException(e);
                }
            }
            if (failWhen.test(command)) {
                throw new ExecUtils.CommandException("Command exited with code 1: " + command
                        + ": Unable to modify interface: No such device");
            }
            return "";
        }

        @Override
        public synchronized String runQuietly(List<String> command) {
            quietCommands.add(List.copyOf(command));
            if (failQuietlyWhen.test(command)) {
                throw new ExecUtils.CommandException("Command exited with code 1: " + command);
            }
            return quietOutput.apply(command);
        }

        public List<String> last() {
            return commands.getLast();
        }

        public record KeyFile(Path path, String content, Set<PosixFilePermission> permissions) {
        }
    }

    private Fakes() {
    }
}

package com.dskroba.vpn.web;

import com.dskroba.vpn.principal.Principal;
import com.dskroba.vpn.principal.TelegramId;
import com.dskroba.vpn.service.VpnConfigService;
import com.dskroba.vpn.testing.Fakes;
import com.dskroba.vpn.testing.Fakes.FakeVpnService;
import com.dskroba.vpn.testing.Fakes.InMemoryPrincipalService;
import com.dskroba.vpn.testing.Fakes.RecordingCommandRunner;
import com.dskroba.vpn.testing.LogCapture;
import com.dskroba.vpn.service.VpnService;
import com.dskroba.vpn.type.VpnServerConfiguration;
import com.dskroba.vpn.utils.ExecUtils;
import com.dskroba.vpn.utils.WireGuardCli;
import com.dskroba.vpn.utils.WireGuardKeys;
import com.dskroba.vpn.type.UserVpnConfiguration;
import com.dskroba.vpn.utils.VpnUtils;
import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.util.Base64;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class WebServerTest {
    private static final String USER = "admin";
    private static final String PASSWORD = "correct-horse-battery";

    @TempDir
    Path dir;

    private final HttpClient client = HttpClient.newHttpClient();
    private final Gson gson = new Gson();
    private final InMemoryPrincipalService principals = new InMemoryPrincipalService();
    private final FakeVpnService vpn = new FakeVpnService();
    private final AtomicInteger lockouts = new AtomicInteger();
    private WebServer server;

    @BeforeEach
    void start() {
        server = newServer();
        server.start();
    }

    @AfterEach
    void stop() {
        if (server != null) {
            server.stop();
        }
    }

    private WebServer newServer() {
        return newServer(new VpnConfigService(principals, vpn));
    }

    private WebServer newServer(VpnConfigService configService) {
        AuthService auth = new AuthService(USER, PASSWORD,
                new FailedLoginCounter(dir.resolve("failures"), AuthService.MAX_FAILED_LOGINS),
                Duration.ofHours(1), Duration.ZERO, lockouts::incrementAndGet, Clock.systemUTC());
        return new WebServer("127.0.0.1", 0, auth, configService);
    }

    @Test
    void servesPageWithoutLogin() throws Exception {
        HttpResponse<String> page = send(get("/"));
        assertEquals(200, page.statusCode());
        assertTrue(page.body().contains("<script src=\"/app.js\""));
        assertTrue(page.headers().firstValue("Content-Security-Policy").orElseThrow().contains("script-src 'self'"));
        assertEquals(200, send(get("/app.js")).statusCode());
        assertEquals("text/css; charset=utf-8", send(get("/app.css")).headers().firstValue("Content-Type").orElseThrow());
        assertEquals(404, send(get("/../build.gradle.kts")).statusCode());
        assertEquals(404, send(get("/web/index.html")).statusCode());
    }

    @Test
    void apiNeedsSession() throws Exception {
        assertEquals(401, send(get("/api/configs")).statusCode());
        assertEquals(401, send(get("/api/configs/0/iphone")).statusCode());
        assertEquals(401, send(post("/api/configs", "{\"name\":\"iphone\"}", null)).statusCode());
        assertEquals(401, send(delete("/api/configs/0/iphone", null)).statusCode());
        assertEquals(401, send(get("/api/configs").header("Cookie", "vpn_session=forged")).statusCode());
        assertEquals(401, send(get("/api/reconcile")).statusCode());
        assertEquals(List.of(), vpn.peers);
    }

    @Test
    void loginSetsHttpOnlyStrictCookie() throws Exception {
        HttpResponse<String> response = send(post("/api/auth/login", credentials(PASSWORD), null));

        assertEquals(204, response.statusCode());
        String cookie = response.headers().firstValue("Set-Cookie").orElseThrow();
        assertTrue(cookie.startsWith("vpn_session="));
        assertTrue(cookie.contains("HttpOnly"));
        assertTrue(cookie.contains("SameSite=Strict"));
        assertFalse(cookie.contains("Secure"), "plain HTTP");

        HttpResponse<String> viaHttps = send(post("/api/auth/login", credentials(PASSWORD), null)
                .header("X-Forwarded-Proto", "https"));
        assertTrue(viaHttps.headers().firstValue("Set-Cookie").orElseThrow().contains("; Secure"));
    }

    @Test
    void createListDelete() throws Exception {
        principals.savePrincipal(Principal.builder(new TelegramId(42L, "alice", 42L))
                .addVpnConfiguration(UserVpnConfiguration.legacy("laptop",
                        "[Interface]\nAddress = 10.7.0.9/24\n".getBytes(StandardCharsets.UTF_8)))
                .build());
        String session = login();

        HttpResponse<String> created = send(post("/api/configs", "{\"name\":\" iphone \"}", session));
        assertEquals(201, created.statusCode(), created.body());
        JsonObject config = gson.fromJson(created.body(), JsonObject.class);
        assertEquals("iphone", config.get("name").getAsString());
        assertEquals(0, config.get("ownerId").getAsLong());
        assertEquals("iphone.conf", config.get("confFileName").getAsString());
        assertEquals(vpn.publicKeys.get("0_iphone"), config.get("publicKey").getAsString());
        assertEquals(Optional.of(vpn.publicKeys.get("0_iphone")), VpnUtils.clientPublicKey(config.get("conf").getAsString()));
        assertArrayEquals(Fakes.PNG, Base64.getDecoder().decode(config.get("pngBase64").getAsString()));

        JsonArray list = gson.fromJson(send(get("/api/configs").header("Cookie", session)).body(), JsonArray.class);
        assertEquals(2, list.size());
        assertEquals("alice", list.get(0).getAsJsonObject().get("owner").getAsString());
        assertEquals("10.7.0.9", list.get(0).getAsJsonObject().get("address").getAsString());
        assertEquals("web", list.get(1).getAsJsonObject().get("owner").getAsString());
        assertFalse(list.get(1).getAsJsonObject().has("conf"), "the list has no private keys");
        assertEquals(vpn.publicKeys.get("0_iphone"), list.get(1).getAsJsonObject().get("publicKey").getAsString());
        assertTrue(list.get(0).getAsJsonObject().get("publicKey").isJsonNull(), "no key stored for the laptop");
        assertFalse(list.toString().contains(vpn.privateKeys.get("0_iphone")), list.toString());

        // shown only once: a config can't be fetched again, whether it exists or not
        for (String path : List.of("/api/configs/0/iphone", "/api/configs/42/laptop", "/api/configs/7/nothing")) {
            HttpResponse<String> view = send(get(path).header("Cookie", session));
            assertEquals(410, view.statusCode(), path);
            assertTrue(gson.fromJson(view.body(), JsonObject.class).get("error").getAsString()
                    .contains("shown only once"), view.body());
            assertFalse(view.body().contains("pngBase64"), view.body());
        }

        assertEquals(409, send(post("/api/configs", "{\"name\":\"iphone\"}", session)).statusCode());
        assertEquals(400, send(post("/api/configs", "{\"name\":\"no spaces\"}", session)).statusCode());
        assertEquals(400, send(post("/api/configs", "not json", session)).statusCode());

        assertEquals(204, send(delete("/api/configs/42/laptop", session)).statusCode());
        assertEquals(List.of("42_laptop"), vpn.deleted);
        assertEquals(404, send(delete("/api/configs/42/laptop", session)).statusCode());
        assertEquals(404, send(get("/api/configs/abc/laptop").header("Cookie", session)).statusCode());
        assertEquals(404, send(get("/api/configs/42/a/b").header("Cookie", session)).statusCode());
    }

    @Test
    void namesAreUrlDecoded() throws Exception {
        String session = login();
        send(post("/api/configs", "{\"name\":\"телефон\"}", session));

        assertEquals(204, send(delete("/api/configs/0/%D1%82%D0%B5%D0%BB%D0%B5%D1%84%D0%BE%D0%BD", session))
                .statusCode());
        assertEquals(List.of("0_телефон"), vpn.deleted);
    }

    @Test
    void mutationsNeedCsrfHeader() throws Exception {
        String session = login();

        HttpRequest.Builder noHeader = HttpRequest.newBuilder(uri("/api/configs"))
                .header("Cookie", session)
                .POST(HttpRequest.BodyPublishers.ofString("{\"name\":\"iphone\"}"));
        assertEquals(403, send(noHeader).statusCode());

        HttpRequest.Builder loginNoHeader = HttpRequest.newBuilder(uri("/api/auth/login"))
                .POST(HttpRequest.BodyPublishers.ofString(credentials("wrong")));
        assertEquals(403, send(loginNoHeader).statusCode());

        assertEquals(List.of(), vpn.peers);
        assertEquals(0, lockouts.get(), "rejected logins are not counted");
    }

    @Test
    void logoutEndsSession() throws Exception {
        String session = login();

        assertEquals(204, send(post("/api/auth/logout", "", session)).statusCode());

        assertEquals(401, send(get("/api/configs").header("Cookie", session)).statusCode());
    }

    @Test
    void thirdWrongPasswordLocksEverything() throws Exception {
        String session = login();

        HttpResponse<String> first = send(post("/api/auth/login", credentials("wrong"), null));
        assertEquals(401, first.statusCode());
        assertEquals(2, gson.fromJson(first.body(), JsonObject.class).get("attemptsLeft").getAsInt());
        assertEquals(401, send(post("/api/auth/login", credentials("wrong"), null)).statusCode());
        assertEquals(503, send(post("/api/auth/login", credentials("wrong"), null)).statusCode());

        assertEquals(1, lockouts.get());
        assertEquals(503, send(get("/")).statusCode());
        assertEquals(503, send(get("/api/configs").header("Cookie", session)).statusCode());
        assertEquals(503, send(post("/api/auth/login", credentials(PASSWORD), null)).statusCode());
    }

    @Test
    void listsTheLiveActivityOfEachConfig() throws Exception {
        String session = login();
        send(post("/api/configs", "{\"name\":\"iphone\"}", session));
        send(post("/api/configs", "{\"name\":\"laptop\"}", session));
        send(post("/api/configs", "{\"name\":\"tablet\"}", session));
        vpn.liveActivity.put(vpn.publicKeys.get("0_iphone"), new WireGuardCli.PeerActivity(1766400000L, 1024, 2048));
        vpn.liveActivity.put(vpn.publicKeys.get("0_laptop"), new WireGuardCli.PeerActivity(0, 0, 0));

        HttpResponse<String> response = send(get("/api/configs").header("Cookie", session));

        assertEquals(200, response.statusCode());
        assertEquals("available", response.headers().firstValue("X-Live-Status").orElseThrow());
        assertEquals("no-store", response.headers().firstValue("Cache-Control").orElseThrow());
        JsonArray list = gson.fromJson(response.body(), JsonArray.class);
        assertEquals(gson.fromJson("""
                {"ownerId": 0, "owner": "web", "name": "iphone", "address": "10.7.0.2", "publicKey": "%s", "live": true,
                 "lastHandshake": 1766400000, "rxBytes": 1024, "txBytes": 2048}""".formatted(vpn.publicKeys.get("0_iphone")),
                JsonObject.class), list.get(0));
        assertEquals(gson.fromJson("""
                {"ownerId": 0, "owner": "web", "name": "laptop", "address": "10.7.0.3", "publicKey": "%s", "live": true,
                 "lastHandshake": 0, "rxBytes": 0, "txBytes": 0}""".formatted(vpn.publicKeys.get("0_laptop")),
                JsonObject.class), list.get(1), "never");
        assertEquals(gson.fromJson("""
                {"ownerId": 0, "owner": "web", "name": "tablet", "address": "10.7.0.4", "publicKey": "%s", "live": false,
                 "lastHandshake": null, "rxBytes": null, "txBytes": null}""".formatted(vpn.publicKeys.get("0_tablet")),
                JsonObject.class), list.get(2));
    }

    @Test
    void listsConfigsWhenTheLiveStatusIsUnavailable() throws Exception {
        String session = login();
        send(post("/api/configs", "{\"name\":\"iphone\"}", session));
        vpn.liveFailure = new ExecUtils.CommandException("Command exited with code 1: [wg, show, wg0, transfer]");

        HttpResponse<String> response = send(get("/api/configs").header("Cookie", session));

        assertEquals(200, response.statusCode());
        assertEquals("unavailable", response.headers().firstValue("X-Live-Status").orElseThrow());
        JsonObject entry = gson.fromJson(response.body(), JsonArray.class).get(0).getAsJsonObject();
        assertEquals("iphone", entry.get("name").getAsString());
        for (String field : List.of("live", "lastHandshake", "rxBytes", "txBytes")) {
            assertTrue(entry.get(field).isJsonNull(), field);
        }
    }

    @Test
    void reportsTheDifferences() throws Exception {
        String session = login();
        send(post("/api/configs", "{\"name\":\"iphone\"}", session));
        String orphan = WireGuardKeys.generate().publicKey();
        vpn.serverPeers.add(new VpnUtils.ServerPeer("phone", orphan, List.of("10.7.0.9/32")));
        vpn.liveFailure = new ExecUtils.CommandException("Command exited with code 1: [wg, show, wg0, allowed-ips]");

        HttpResponse<String> response = send(get("/api/reconcile").header("Cookie", session));

        assertEquals(200, response.statusCode(), response.body());
        assertEquals("no-store", response.headers().firstValue("Cache-Control").orElseThrow());
        assertEquals(gson.fromJson("""
                {"vpnInterface": "wg0", "fileName": "wg0.conf", "consistent": false, "fileAvailable": true,
                 "liveAvailable": false, "dbPeers": 1, "filePeers": 1, "livePeers": null, "differences": [
                   {"kind": "MISSING_PEER", "ownerId": 0, "owner": "web", "name": "iphone", "publicKey": "%s",
                    "message": "In the DB but not in wg0.conf"},
                   {"kind": "ORPHAN_PEER", "ownerId": null, "owner": null, "name": "phone", "publicKey": "%s",
                    "message": "Block phone of wg0.conf (AllowedIPs [10.7.0.9/32]) is not in the DB"}]}"""
                .formatted(vpn.publicKeys.get("0_iphone"), orphan), JsonObject.class),
                gson.fromJson(response.body(), JsonObject.class));
        assertEquals(405, send(post("/api/reconcile", "{}", session)).statusCode(), "read-only");
    }

    /**
     * End to end, with the real {@link VpnService}: the server's private key and the preshared keys in wg0.conf, and
     * the client's private key, are in no response but the one that creates it, in no log line and not in the DB; and no {@code wg} command that prints
     * secrets is run.
     */
    @Test
    void liveStatusAndReconciliationCarryNoSecrets() throws Exception {
        server.stop();
        Path configurationFile = dir.resolve("wg0.conf");
        String serverPrivateKey = WireGuardKeys.generate().privateKey();
        String manualKey = WireGuardKeys.generate().publicKey();
        String manualPsk = WireGuardKeys.generate().presharedKey();
        Files.writeString(configurationFile, """
                [Interface]
                Address = 10.7.0.1/24
                PrivateKey = %s
                ListenPort = 51820

                [Peer]
                PublicKey = %s
                PresharedKey = %s
                AllowedIPs = 10.7.0.50/32
                """.formatted(serverPrivateKey, manualKey, manualPsk));
        RecordingCommandRunner wg = new RecordingCommandRunner();
        VpnService realVpn = new VpnService(configurationFile.toString(),
                new VpnServerConfiguration("1.2.3.4", 51820, "serverKey", "8.8.8.8", "wg0", null), wg);
        server = newServer(new VpnConfigService(principals, realVpn));
        server.start();

        try (LogCapture logs = new LogCapture()) {
            String session = login();
            HttpResponse<String> created = send(post("/api/configs", "{\"name\":\"iphone\"}", session));
            assertEquals(201, created.statusCode(), created.body());
            String content = Files.readString(configurationFile);
            String iphone = VpnUtils.peerPublicKeys(content, "0_iphone").getFirst();
            Matcher psk = Pattern.compile("PresharedKey = (\\S+)").matcher(content);
            List<String> secrets = new ArrayList<>(List.of(serverPrivateKey));
            while (psk.find()) {
                secrets.add(psk.group(1));
            }
            Matcher clientKey = Pattern.compile("PrivateKey = (\\S+)")
                    .matcher(gson.fromJson(created.body(), JsonObject.class).get("conf").getAsString());
            assertTrue(clientKey.find());
            secrets.add(clientKey.group(1));
            assertEquals(4, secrets.size(), "the server key, two preshared keys and the client key");
            wg.quietOutput = command -> switch (command.getLast()) {
                case "allowed-ips" -> iphone + "\t10.7.0.2/32\n" + manualKey + "\t10.7.0.50/32\n";
                case "latest-handshakes" -> iphone + "\t1766400000\n" + manualKey + "\t0\n";
                case "transfer" -> iphone + "\t1\t2\n" + manualKey + "\t0\t0\n";
                default -> throw new AssertionError("unexpected command " + command);
            };

            HttpResponse<String> list = send(get("/api/configs").header("Cookie", session));
            HttpResponse<String> report = send(get("/api/reconcile").header("Cookie", session));
            new VpnConfigService(principals, realVpn).logReconciliation();

            assertEquals(1766400000L, gson.fromJson(list.body(), JsonArray.class).get(0).getAsJsonObject()
                    .get("lastHandshake").getAsLong());
            JsonObject reportJson = gson.fromJson(report.body(), JsonObject.class);
            assertEquals(1, reportJson.getAsJsonArray("differences").size(), report.body());
            assertEquals(manualKey, reportJson.getAsJsonArray("differences").get(0).getAsJsonObject()
                    .get("publicKey").getAsString());
            String logged = logs.text();
            assertTrue(logged.contains("ORPHAN_PEER"), logged);
            String stored = Fakes.storedText(principals.getPrincipal(0));
            assertTrue(stored.contains(iphone), "the public key is stored");
            for (String secret : secrets) {
                assertFalse(stored.contains(secret), "stored");
                assertFalse(list.body().contains(secret), "list");
                assertFalse(report.body().contains(secret), "reconcile");
                assertFalse(logged.contains(secret), "logs");
            }
            for (List<String> command : wg.quietCommands) {
                assertEquals(List.of("wg", "show", "wg0"), command.subList(0, 3));
                assertTrue(Set.of("allowed-ips", "latest-handshakes", "transfer").contains(command.get(3)),
                        command.toString());
            }
        }
    }

    @Test
    void refusesToStartWhenLocked() throws Exception {
        for (int i = 0; i < AuthService.MAX_FAILED_LOGINS; i++) {
            send(post("/api/auth/login", credentials("wrong"), null));
        }
        server.stop();

        server = newServer();
        assertThrows(LockedOutException.class, server::start);
    }

    private String login() throws IOException, InterruptedException {
        HttpResponse<String> response = send(post("/api/auth/login", credentials(PASSWORD), null));
        assertEquals(204, response.statusCode(), response.body());
        return response.headers().firstValue("Set-Cookie").orElseThrow().split(";")[0];
    }

    private static String credentials(String password) {
        return "{\"username\":\"%s\",\"password\":\"%s\"}".formatted(USER, password);
    }

    private URI uri(String path) {
        return URI.create("http://127.0.0.1:" + server.port() + path);
    }

    private HttpRequest.Builder get(String path) {
        return HttpRequest.newBuilder(uri(path)).GET();
    }

    private HttpRequest.Builder post(String path, String body, String session) {
        HttpRequest.Builder builder = HttpRequest.newBuilder(uri(path))
                .header(WebServer.CSRF_HEADER, "fetch")
                .POST(HttpRequest.BodyPublishers.ofString(body));
        return session == null ? builder : builder.header("Cookie", session);
    }

    private HttpRequest.Builder delete(String path, String session) {
        HttpRequest.Builder builder = HttpRequest.newBuilder(uri(path))
                .header(WebServer.CSRF_HEADER, "fetch")
                .DELETE();
        return session == null ? builder : builder.header("Cookie", session);
    }

    private HttpResponse<String> send(HttpRequest.Builder request) throws IOException, InterruptedException {
        return client.send(request.timeout(Duration.ofSeconds(10)).build(), HttpResponse.BodyHandlers.ofString());
    }
}

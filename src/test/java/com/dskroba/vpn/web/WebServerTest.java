package com.dskroba.vpn.web;

import com.dskroba.vpn.principal.Principal;
import com.dskroba.vpn.principal.TelegramId;
import com.dskroba.vpn.service.VpnConfigService;
import com.dskroba.vpn.testing.Fakes;
import com.dskroba.vpn.testing.Fakes.FakeVpnService;
import com.dskroba.vpn.testing.Fakes.InMemoryPrincipalService;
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
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.util.Base64;
import java.util.List;
import java.util.Optional;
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
        AuthService auth = new AuthService(USER, PASSWORD,
                new FailedLoginCounter(dir.resolve("failures"), AuthService.MAX_FAILED_LOGINS),
                Duration.ofHours(1), Duration.ZERO, lockouts::incrementAndGet, Clock.systemUTC());
        return new WebServer("127.0.0.1", 0, auth, new VpnConfigService(principals, vpn));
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
    void createListViewDelete() throws Exception {
        principals.savePrincipal(Principal.builder(new TelegramId(42L, "alice", 42L))
                .addVpnConfiguration(new UserVpnConfiguration("laptop",
                        "[Interface]\nAddress = 10.7.0.9/24\n".getBytes(StandardCharsets.UTF_8)))
                .build());
        String session = login();

        HttpResponse<String> created = send(post("/api/configs", "{\"name\":\" iphone \"}", session));
        assertEquals(201, created.statusCode(), created.body());
        JsonObject config = gson.fromJson(created.body(), JsonObject.class);
        assertEquals("iphone", config.get("name").getAsString());
        assertEquals(0, config.get("ownerId").getAsLong());
        assertEquals("iphone.conf", config.get("confFileName").getAsString());
        assertEquals(Optional.of(vpn.publicKeys.get("0_iphone")), VpnUtils.clientPublicKey(config.get("conf").getAsString()));
        assertArrayEquals(Fakes.PNG, Base64.getDecoder().decode(config.get("pngBase64").getAsString()));

        JsonArray list = gson.fromJson(send(get("/api/configs").header("Cookie", session)).body(), JsonArray.class);
        assertEquals(2, list.size());
        assertEquals("alice", list.get(0).getAsJsonObject().get("owner").getAsString());
        assertEquals("10.7.0.9", list.get(0).getAsJsonObject().get("address").getAsString());
        assertEquals("web", list.get(1).getAsJsonObject().get("owner").getAsString());
        assertFalse(list.get(1).getAsJsonObject().has("conf"), "the list has no private keys");

        HttpResponse<String> view = send(get("/api/configs/42/laptop").header("Cookie", session));
        assertEquals(200, view.statusCode());
        assertNotNull(gson.fromJson(view.body(), JsonObject.class).get("pngBase64"));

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

        assertEquals(200, send(get("/api/configs/0/%D1%82%D0%B5%D0%BB%D0%B5%D1%84%D0%BE%D0%BD")
                .header("Cookie", session)).statusCode());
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

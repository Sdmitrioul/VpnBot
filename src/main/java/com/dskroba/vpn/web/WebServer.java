package com.dskroba.vpn.web;

import com.dskroba.vpn.base.bean.AbstractBean;
import com.dskroba.vpn.service.Reconciliation;
import com.dskroba.vpn.service.VpnConfigService;
import com.dskroba.vpn.service.VpnConfigService.Activity;
import com.dskroba.vpn.service.VpnConfigService.ConfigList;
import com.dskroba.vpn.service.VpnConfigService.ListedConfig;
import com.dskroba.vpn.service.VpnConfigService.ConfigDetails;
import com.dskroba.vpn.service.VpnConfigService.ConfigException;
import com.dskroba.vpn.service.VpnConfigService.ConfigSummary;
import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonParseException;
import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import static com.dskroba.vpn.base.Utils.shutdownExecutorService;

/**
 * Web UI and JSON API for VPN configurations.
 * <pre>
 * POST   /api/auth/login                 {"username": "...", "password": "..."} -> session cookie
 * POST   /api/auth/logout
 * GET    /api/configs                    list, with the peers' latest handshake and transfer
 * POST   /api/configs                    {"name": "..."} -> created config with its QR code, the only time it is shown
 * GET    /api/configs/{ownerId}/{name}   410 Gone: private keys are not stored, a config can't be shown again
 * DELETE /api/configs/{ownerId}/{name}
 * GET    /api/reconcile                  differences between the DB, the server configuration and the interface
 * GET    /, /app.js, /app.css            the page
 * </pre>
 * The session is an HttpOnly, SameSite=Strict cookie. POST and DELETE also need the {@code X-Requested-With} header,
 * which a cross-site page can't send without a CORS preflight that is never allowed: another site can't log in
 * with wrong credentials on a visitor's behalf to exhaust the failed login limit.
 */
public final class WebServer extends AbstractBean {
    static final String SESSION_COOKIE = "vpn_session";
    static final String CSRF_HEADER = "X-Requested-With";
    private static final String CONFIGS_PATH = "/api/configs";
    /**
     * Response header of {@code GET /api/configs}: {@code available}, or {@code unavailable} when the running
     * interface can't be read and the configs come without their live status.
     */
    static final String LIVE_STATUS_HEADER = "X-Live-Status";
    private static final int MAX_BODY_BYTES = 4096;
    private static final String CSP = "default-src 'self'; img-src 'self' data:; style-src 'self'; script-src 'self'; "
            + "connect-src 'self'; frame-ancestors 'none'; base-uri 'none'; form-action 'self'";
    private static final Map<String, StaticFile> STATIC_FILES = Map.of(
            "/", new StaticFile("web/index.html", "text/html; charset=utf-8"),
            "/index.html", new StaticFile("web/index.html", "text/html; charset=utf-8"),
            "/app.js", new StaticFile("web/app.js", "text/javascript; charset=utf-8"),
            "/app.css", new StaticFile("web/app.css", "text/css; charset=utf-8"));

    private final String host;
    private final int port;
    private final AuthService authService;
    private final VpnConfigService configService;
    /**
     * Nulls are written, so that a missing value (e.g. an unknown latest handshake) is {@code null} in the JSON.
     */
    private final Gson gson = new GsonBuilder().serializeNulls().create();

    private volatile HttpServer server;
    private volatile ExecutorService executor;

    public WebServer(String host, int port, AuthService authService, VpnConfigService configService) {
        this.host = host;
        this.port = port;
        this.authService = authService;
        this.configService = configService;
    }

    @Override
    public void startImpl() {
        if (authService.isLocked()) {
            throw new LockedOutException(("Locked after %d failed logins. Delete %s to unlock.")
                    .formatted(AuthService.MAX_FAILED_LOGINS, authService.lockoutFile()));
        }
        STATIC_FILES.values().forEach(StaticFile::load);
        try {
            HttpServer httpServer = HttpServer.create(new InetSocketAddress(host, port), 0);
            executor = Executors.newVirtualThreadPerTaskExecutor();
            httpServer.setExecutor(executor);
            httpServer.createContext("/", this::handle);
            httpServer.start();
            server = httpServer;
            log.info("Web UI listening on http://{}:{}", host, port());
        } catch (IOException e) {
            if (executor != null) {
                executor.shutdownNow();
            }
            throw new UncheckedIOException("Unable to start web server on %s:%d".formatted(host, port), e);
        }
    }

    @Override
    public void stopImpl() {
        if (server != null) {
            server.stop(1);
            server = null;
        }
        if (executor != null) {
            shutdownExecutorService(executor);
            executor = null;
        }
    }

    /**
     * @return the bound port, {@code -1} when the server is not running
     */
    int port() {
        HttpServer current = server;
        return current == null ? -1 : current.getAddress().getPort();
    }

    private void handle(HttpExchange exchange) {
        try (exchange) {
            addSecurityHeaders(exchange.getResponseHeaders());
            if (authService.isLocked()) {
                sendError(exchange, 503, "Locked after too many failed logins");
                return;
            }
            try {
                route(exchange);
            } catch (ApiException e) {
                sendError(exchange, e.status, e.getMessage());
            } catch (ConfigException e) {
                sendError(exchange, switch (e.reason()) {
                    case INVALID -> 400;
                    case NOT_FOUND -> 404;
                    case DUPLICATE -> 409;
                }, e.getMessage());
            } catch (RuntimeException e) {
                log.error("{} {} failed", exchange.getRequestMethod(), exchange.getRequestURI().getRawPath(), e);
                sendError(exchange, 500, "Internal error, see the server logs");
            }
        } catch (IOException e) {
            log.warn("Unable to send response to {}: {}", client(exchange), e.getMessage());
        }
    }

    private void route(HttpExchange exchange) throws IOException {
        String path = exchange.getRequestURI().getRawPath();
        String method = exchange.getRequestMethod();
        if (!path.startsWith("/api/")) {
            serveStatic(exchange, path, method);
            return;
        }
        if (!"GET".equals(method) && exchange.getRequestHeaders().getFirst(CSRF_HEADER) == null) {
            throw new ApiException(403, CSRF_HEADER + " header is required");
        }
        switch (path) {
            case "/api/auth/login" -> {
                requireMethod(method, "POST");
                login(exchange);
            }
            case "/api/auth/logout" -> {
                requireMethod(method, "POST");
                authService.logout(sessionToken(exchange));
                exchange.getResponseHeaders().add("Set-Cookie", sessionCookie(exchange, "", 0));
                exchange.sendResponseHeaders(204, -1);
            }
            case CONFIGS_PATH -> {
                requireSession(exchange);
                switch (method) {
                    case "GET" -> listConfigs(exchange);
                    case "POST" -> createConfig(exchange);
                    default -> throw new ApiException(405, "Method is not allowed");
                }
            }
            case "/api/reconcile" -> {
                requireSession(exchange);
                requireMethod(method, "GET");
                sendJson(exchange, 200, reconciliation(configService.reconcile()));
            }
            default -> {
                if (!path.startsWith(CONFIGS_PATH + "/")) {
                    throw new ApiException(404, "Not found");
                }
                requireSession(exchange);
                ConfigId id = ConfigId.parse(path.substring(CONFIGS_PATH.length() + 1));
                switch (method) {
                    case "GET" -> throw new ApiException(410, "Configs are shown only once, when they are created: "
                            + "their private keys are not stored. If a device lost its config, delete it and create "
                            + "a new one.");
                    case "DELETE" -> {
                        configService.delete(id.ownerId(), id.name());
                        log.info("Config '{}' of owner {} deleted from {}", id.name(), id.ownerId(), client(exchange));
                        exchange.sendResponseHeaders(204, -1);
                    }
                    default -> throw new ApiException(405, "Method is not allowed");
                }
            }
        }
    }

    private void login(HttpExchange exchange) throws IOException {
        LoginRequest request = readJson(exchange, LoginRequest.class);
        switch (authService.login(request.username(), request.password(), client(exchange))) {
            case AuthService.LoginResult.Success success -> {
                exchange.getResponseHeaders().add("Set-Cookie",
                        sessionCookie(exchange, success.token(), authService.sessionTtl().toSeconds()));
                exchange.sendResponseHeaders(204, -1);
            }
            case AuthService.LoginResult.Failure failure ->
                    sendJson(exchange, 401, new LoginFailure("Wrong username or password", failure.attemptsLeft()));
            case AuthService.LoginResult.LockedOut _ ->
                    sendError(exchange, 503, "Too many failed logins: the server is shutting down");
        }
    }

    private void listConfigs(HttpExchange exchange) throws IOException {
        ConfigList list = configService.list();
        exchange.getResponseHeaders().set(LIVE_STATUS_HEADER, list.liveAvailable() ? "available" : "unavailable");
        sendJson(exchange, 200, list.configs().stream().map(WebServer::listEntry).toList());
    }

    private static ConfigListEntry listEntry(ListedConfig config) {
        ConfigSummary summary = config.summary();
        Activity activity = config.activity();
        return new ConfigListEntry(summary.ownerId(), summary.owner(), summary.name(), summary.address(),
                summary.publicKey(),
                activity == null ? null : activity.live(),
                activity == null ? null : activity.lastHandshake(),
                activity == null ? null : activity.rxBytes(),
                activity == null ? null : activity.txBytes());
    }

    private static ReconciliationResponse reconciliation(Reconciliation.Report report) {
        return new ReconciliationResponse(report.vpnInterface(), report.fileName(), report.consistent(),
                report.fileAvailable(), report.liveAvailable(), report.dbPeers(), report.filePeers(),
                report.livePeers(), report.differences());
    }

    private void createConfig(HttpExchange exchange) throws IOException {
        CreateRequest request = readJson(exchange, CreateRequest.class);
        String name = request.name() == null ? null : request.name().strip();
        ConfigDetails created = configService.create(name);
        log.info("Config '{}' created from {}", name, client(exchange));
        sendJson(exchange, 201, details(created));
    }

    private void requireSession(HttpExchange exchange) {
        if (!authService.isValidSession(sessionToken(exchange))) {
            throw new ApiException(401, "Log in first");
        }
    }

    private static void requireMethod(String method, String expected) {
        if (!expected.equals(method)) {
            throw new ApiException(405, "Only " + expected + " is allowed");
        }
    }

    private void serveStatic(HttpExchange exchange, String path, String method) throws IOException {
        StaticFile file = STATIC_FILES.get(path);
        if (file == null) {
            throw new ApiException(404, "Not found");
        }
        if (!"GET".equals(method) && !"HEAD".equals(method)) {
            throw new ApiException(405, "Method is not allowed");
        }
        exchange.getResponseHeaders().set("Content-Type", file.contentType());
        if ("HEAD".equals(method)) {
            exchange.sendResponseHeaders(200, -1);
            return;
        }
        exchange.sendResponseHeaders(200, file.content().length);
        try (OutputStream output = exchange.getResponseBody()) {
            output.write(file.content());
        }
    }

    private <T> T readJson(HttpExchange exchange, Class<T> type) throws IOException {
        byte[] body;
        try (InputStream input = exchange.getRequestBody()) {
            body = input.readNBytes(MAX_BODY_BYTES + 1);
        }
        if (body.length > MAX_BODY_BYTES) {
            throw new ApiException(413, "Request is too large");
        }
        try {
            T request = gson.fromJson(new String(body, StandardCharsets.UTF_8), type);
            if (request == null) {
                throw new ApiException(400, "Request body is required");
            }
            return request;
        } catch (JsonParseException e) {
            throw new ApiException(400, "Request body must be JSON");
        }
    }

    private static ConfigResponse details(ConfigDetails details) {
        ConfigSummary summary = details.summary();
        return new ConfigResponse(summary.ownerId(), summary.owner(), summary.name(), summary.address(),
                summary.publicKey(), summary.name() + ".conf",
                new String(details.conf(), StandardCharsets.UTF_8),
                Base64.getEncoder().encodeToString(details.png()));
    }

    static String sessionToken(HttpExchange exchange) {
        List<String> headers = exchange.getRequestHeaders().get("Cookie");
        if (headers == null) {
            return null;
        }
        for (String header : headers) {
            for (String cookie : header.split(";")) {
                String[] pair = cookie.strip().split("=", 2);
                if (pair.length == 2 && SESSION_COOKIE.equals(pair[0]) && !pair[1].isEmpty()) {
                    return pair[1];
                }
            }
        }
        return null;
    }

    /**
     * Secure when the browser uses HTTPS, e.g. through Cloudflare or a reverse proxy, so the page still works
     * over plain HTTP on localhost or through an SSH tunnel.
     */
    private static String sessionCookie(HttpExchange exchange, String value, long maxAgeSeconds) {
        boolean https = "https".equalsIgnoreCase(exchange.getRequestHeaders().getFirst("X-Forwarded-Proto"));
        return "%s=%s; Path=/; Max-Age=%d; HttpOnly; SameSite=Strict%s"
                .formatted(SESSION_COOKIE, value, maxAgeSeconds, https ? "; Secure" : "");
    }

    /**
     * For logs only: the forwarded headers can be forged when the server is reachable directly.
     */
    private static String client(HttpExchange exchange) {
        String remote = exchange.getRemoteAddress().getAddress().getHostAddress();
        String forwarded = exchange.getRequestHeaders().getFirst("CF-Connecting-IP");
        if (forwarded == null) {
            forwarded = exchange.getRequestHeaders().getFirst("X-Forwarded-For");
        }
        return forwarded == null ? remote : forwarded + " (via " + remote + ")";
    }

    private static void addSecurityHeaders(Headers headers) {
        headers.set("Cache-Control", "no-store");
        headers.set("Content-Security-Policy", CSP);
        headers.set("X-Content-Type-Options", "nosniff");
        headers.set("X-Frame-Options", "DENY");
        headers.set("Referrer-Policy", "no-referrer");
        headers.set("X-Robots-Tag", "noindex, nofollow");
    }

    private void sendError(HttpExchange exchange, int status, String message) throws IOException {
        sendJson(exchange, status, new ErrorResponse(message));
    }

    private void sendJson(HttpExchange exchange, int status, Object body) throws IOException {
        byte[] bytes = gson.toJson(body).getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream output = exchange.getResponseBody()) {
            output.write(bytes);
        }
    }

    private record ConfigId(long ownerId, String name) {
        static ConfigId parse(String rawPath) {
            String[] segments = rawPath.split("/", -1);
            if (segments.length != 2 || segments[1].isEmpty()) {
                throw new ApiException(404, "Not found");
            }
            try {
                return new ConfigId(Long.parseLong(segments[0]), URLDecoder.decode(segments[1], StandardCharsets.UTF_8));
            } catch (IllegalArgumentException e) {
                throw new ApiException(404, "Not found");
            }
        }
    }

    private static final class StaticFile {
        private final String resource;
        private final String contentType;
        private volatile byte[] content;

        StaticFile(String resource, String contentType) {
            this.resource = resource;
            this.contentType = contentType;
        }

        void load() {
            try (InputStream input = WebServer.class.getClassLoader().getResourceAsStream(resource)) {
                content = Objects.requireNonNull(input, () -> "Missing resource " + resource).readAllBytes();
            } catch (IOException e) {
                throw new UncheckedIOException("Unable to read resource " + resource, e);
            }
        }

        String contentType() {
            return contentType;
        }

        byte[] content() {
            return content;
        }
    }

    private static final class ApiException extends RuntimeException {
        private final int status;

        ApiException(int status, String message) {
            super(message);
            this.status = status;
        }
    }

    private record LoginRequest(String username, String password) {
    }

    private record CreateRequest(String name) {
    }

    private record LoginFailure(String error, int attemptsLeft) {
    }

    /**
     * A config just created, with its private key: sent once.
     */
    private record ConfigResponse(long ownerId, String owner, String name, String address, String publicKey,
                                  String confFileName, String conf, String pngBase64) {
    }

    /**
     * @param live          whether the running interface has the peer; {@code null} when unknown
     * @param lastHandshake seconds since the epoch, {@code 0} for never; {@code null} when unknown or not live
     */
    private record ConfigListEntry(long ownerId, String owner, String name, String address, String publicKey,
                                   Boolean live,
                                   Long lastHandshake, Long rxBytes, Long txBytes) {
    }

    private record ReconciliationResponse(String vpnInterface, String fileName, boolean consistent,
                                          boolean fileAvailable, boolean liveAvailable, int dbPeers,
                                          Integer filePeers, Integer livePeers,
                                          List<Reconciliation.Difference> differences) {
    }

    private record ErrorResponse(String error) {
    }
}

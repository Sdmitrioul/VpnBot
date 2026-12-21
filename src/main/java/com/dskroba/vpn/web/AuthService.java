package com.dskroba.vpn.web;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Single account login with a global failed login limit.
 * <ul>
 *     <li>every wrong username or password increments the counter, whoever sends it;</li>
 *     <li>a successful login decrements it (never below zero);</li>
 *     <li>when it reaches {@link #MAX_FAILED_LOGINS}, the service locks: every request is refused and
 *     {@code onLockout} terminates the process. It stays locked after a restart until the counter file is deleted.</li>
 * </ul>
 * Logins are serialized, so concurrent attempts can't be checked before the counter is updated.
 */
public final class AuthService {
    public static final int MAX_FAILED_LOGINS = 3;

    private static final Logger log = LogManager.getLogger(AuthService.class);
    private static final int TOKEN_BYTES = 32;

    private final byte[] usernameDigest;
    private final byte[] passwordDigest;
    private final FailedLoginCounter counter;
    private final Duration sessionTtl;
    private final Duration failedLoginDelay;
    private final Runnable onLockout;
    private final Clock clock;
    private final SecureRandom random = new SecureRandom();
    private final Map<String, Instant> sessions = new ConcurrentHashMap<>();
    private final Object loginLock = new Object();
    private volatile boolean locked;

    public AuthService(String username, String password, FailedLoginCounter counter, Duration sessionTtl,
                       Duration failedLoginDelay, Runnable onLockout, Clock clock) {
        this.usernameDigest = sha256(username);
        this.passwordDigest = sha256(password);
        this.counter = counter;
        this.sessionTtl = sessionTtl;
        this.failedLoginDelay = failedLoginDelay;
        this.onLockout = onLockout;
        this.clock = clock;
        this.locked = counter.get() >= MAX_FAILED_LOGINS;
    }

    public LoginResult login(String username, String password, String client) {
        synchronized (loginLock) {
            if (locked) {
                return new LoginResult.LockedOut();
            }
            // Both are always compared, with digests of equal length: the time doesn't tell which one is wrong
            boolean usernameMatches = MessageDigest.isEqual(usernameDigest, sha256(username));
            boolean passwordMatches = MessageDigest.isEqual(passwordDigest, sha256(password));
            if (usernameMatches & passwordMatches) {
                int failures = counter.decrement();
                String token = newToken();
                sessions.put(token, clock.instant().plus(sessionTtl));
                log.info("Login succeeded from {}, failed login counter {}/{}", client, failures, MAX_FAILED_LOGINS);
                return new LoginResult.Success(token);
            }
            int failures = counter.increment();
            log.warn("Login failed from {}, failed login counter {}/{}", client, failures, MAX_FAILED_LOGINS);
            if (failures >= MAX_FAILED_LOGINS) {
                lockOut();
                return new LoginResult.LockedOut();
            }
            pause(failedLoginDelay);
            return new LoginResult.Failure(MAX_FAILED_LOGINS - failures);
        }
    }

    public boolean isValidSession(String token) {
        if (token == null || locked) {
            return false;
        }
        Instant expiresAt = sessions.get(token);
        if (expiresAt == null) {
            return false;
        }
        if (!clock.instant().isBefore(expiresAt)) {
            sessions.remove(token);
            return false;
        }
        return true;
    }

    public void logout(String token) {
        if (token != null) {
            sessions.remove(token);
        }
    }

    public boolean isLocked() {
        return locked;
    }

    public Path lockoutFile() {
        return counter.file();
    }

    public Duration sessionTtl() {
        return sessionTtl;
    }

    private void lockOut() {
        locked = true;
        sessions.clear();
        log.error("{} failed logins: refusing all requests and terminating. Delete {} to unlock.",
                MAX_FAILED_LOGINS, counter.file());
        onLockout.run();
    }

    private String newToken() {
        byte[] bytes = new byte[TOKEN_BYTES];
        random.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    private static byte[] sha256(String value) {
        try {
            return MessageDigest.getInstance("SHA-256")
                    .digest((value == null ? "" : value).getBytes(StandardCharsets.UTF_8));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static void pause(Duration duration) {
        try {
            Thread.sleep(duration);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    public sealed interface LoginResult {
        record Success(String token) implements LoginResult {
        }

        record Failure(int attemptsLeft) implements LoginResult {
        }

        record LockedOut() implements LoginResult {
        }
    }
}

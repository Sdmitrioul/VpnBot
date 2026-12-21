package com.dskroba.vpn.web;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AuthServiceTest {
    private static final String USER = "admin";
    private static final String PASSWORD = "correct-horse-battery";

    @TempDir
    Path dir;

    private final AtomicInteger lockouts = new AtomicInteger();
    private final MutableClock clock = new MutableClock();

    private Path counterFile() {
        return dir.resolve("failures");
    }

    private AuthService newService() {
        return new AuthService(USER, PASSWORD, new FailedLoginCounter(counterFile(), AuthService.MAX_FAILED_LOGINS),
                Duration.ofHours(1), Duration.ZERO, lockouts::incrementAndGet, clock);
    }

    @Test
    void successfulLoginCreatesSession() {
        AuthService auth = newService();

        String token = assertInstanceOf(AuthService.LoginResult.Success.class, auth.login(USER, PASSWORD, "test")).token();

        assertTrue(auth.isValidSession(token));
        assertFalse(auth.isValidSession(token + "x"));
        assertFalse(auth.isValidSession(null));
        auth.logout(token);
        assertFalse(auth.isValidSession(token));
    }

    @Test
    void sessionExpires() {
        AuthService auth = newService();
        String token = ((AuthService.LoginResult.Success) auth.login(USER, PASSWORD, "test")).token();

        clock.advance(Duration.ofMinutes(59));
        assertTrue(auth.isValidSession(token));
        clock.advance(Duration.ofMinutes(1));
        assertFalse(auth.isValidSession(token));
    }

    @Test
    void wrongUsernameOrPasswordCountsAndThirdFailureLocks() {
        AuthService auth = newService();
        String token = ((AuthService.LoginResult.Success) auth.login(USER, PASSWORD, "test")).token();

        assertEquals(new AuthService.LoginResult.Failure(2), auth.login(USER, "wrong", "test"));
        assertEquals(new AuthService.LoginResult.Failure(1), auth.login("someone", PASSWORD, "test"));
        assertEquals(0, lockouts.get());
        assertInstanceOf(AuthService.LoginResult.LockedOut.class, auth.login(null, null, "test"));

        assertEquals(1, lockouts.get());
        assertTrue(auth.isLocked());
        assertFalse(auth.isValidSession(token), "sessions are dropped on lockout");
        assertInstanceOf(AuthService.LoginResult.LockedOut.class, auth.login(USER, PASSWORD, "test"),
                "correct credentials don't unlock");
        assertEquals(1, lockouts.get());
    }

    @Test
    void successDecrementsCounterByOne() {
        AuthService auth = newService();
        auth.login(USER, "wrong", "test");
        auth.login(USER, "wrong", "test");

        auth.login(USER, PASSWORD, "test");

        // 2 - 1 = 1 failure left on the counter: two more failures lock
        assertEquals(new AuthService.LoginResult.Failure(1), auth.login(USER, "wrong", "test"));
        assertInstanceOf(AuthService.LoginResult.LockedOut.class, auth.login(USER, "wrong", "test"));
    }

    @Test
    void counterNeverGoesBelowZero() {
        AuthService auth = newService();
        auth.login(USER, PASSWORD, "test");
        auth.login(USER, PASSWORD, "test");

        assertEquals(new AuthService.LoginResult.Failure(2), auth.login(USER, "wrong", "test"));
    }

    @Test
    void counterSurvivesRestart() throws Exception {
        newService().login(USER, "wrong", "test");
        newService().login(USER, "wrong", "test");
        assertEquals("2", Files.readString(counterFile()));

        AuthService restarted = newService();
        assertFalse(restarted.isLocked());
        assertInstanceOf(AuthService.LoginResult.LockedOut.class, restarted.login(USER, "wrong", "test"));

        assertTrue(newService().isLocked(), "stays locked after restart");
        Files.delete(counterFile());
        assertFalse(newService().isLocked(), "deleting the file unlocks");
    }

    @Test
    void unreadableCounterFailsClosed() throws Exception {
        Files.writeString(counterFile(), "garbage");

        assertTrue(newService().isLocked());
    }

    @Test
    void concurrentWrongLoginsCantExceedLimit() throws Exception {
        AuthService auth = newService();
        int attempts = 20;
        CountDownLatch start = new CountDownLatch(1);
        List<Future<AuthService.LoginResult>> results = new ArrayList<>();
        try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
            for (int i = 0; i < attempts; i++) {
                results.add(executor.submit(() -> {
                    start.await();
                    return auth.login(USER, "wrong", "test");
                }));
            }
            start.countDown();
        }
        long failures = 0;
        for (Future<AuthService.LoginResult> result : results) {
            if (result.get() instanceof AuthService.LoginResult.Failure) {
                failures++;
            }
        }
        assertEquals(AuthService.MAX_FAILED_LOGINS - 1, failures);
        assertEquals(1, lockouts.get());
        assertEquals(String.valueOf(AuthService.MAX_FAILED_LOGINS), Files.readString(counterFile()));
    }

    private static final class MutableClock extends Clock {
        private Instant now = Instant.parse("2026-01-01T00:00:00Z");

        void advance(Duration duration) {
            now = now.plus(duration);
        }

        @Override
        public ZoneOffset getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(java.time.ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now;
        }
    }
}

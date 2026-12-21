package com.dskroba.vpn;

import com.dskroba.vpn.utils.Configuration;
import com.dskroba.vpn.web.LockedOutException;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

@SpringBootApplication(
        scanBasePackages = "com.dskroba.vpn"
)
public class WireGuardVpnApp {
    /**
     * Exit code after too many failed logins; the systemd unit doesn't restart the service on it.
     */
    public static final int LOCKOUT_EXIT_CODE = 77;

    public static void main(String[] args) {
        Configuration.loadGlobalProperties();
        try {
            SpringApplication.run(WireGuardVpnApp.class, args);
        } catch (RuntimeException e) {
            for (Throwable cause = e; cause != null; cause = cause.getCause()) {
                if (cause instanceof LockedOutException) {
                    System.err.println(cause.getMessage());
                    System.exit(LOCKOUT_EXIT_CODE);
                }
            }
            throw e;
        }
    }

    /**
     * Exits from a separate thread: shutdown hooks stop the web server and close the DB, and they wait
     * for the request thread that triggered the lockout.
     */
    public static void terminateOnLockout() {
        Thread.ofPlatform().name("lockout-exit").start(() -> System.exit(LOCKOUT_EXIT_CODE));
    }
}

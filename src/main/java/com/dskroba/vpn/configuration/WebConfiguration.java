package com.dskroba.vpn.configuration;

import com.dskroba.vpn.WireGuardVpnApp;
import com.dskroba.vpn.principal.Principal;
import com.dskroba.vpn.property.WebProperties;
import com.dskroba.vpn.service.StoredConfigMigration;
import com.dskroba.vpn.service.VpnConfigService;
import com.dskroba.vpn.storage.KeyValueStorage;
import com.dskroba.vpn.web.AuthService;
import com.dskroba.vpn.web.FailedLoginCounter;
import com.dskroba.vpn.web.WebServer;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;

@Configuration
@EnableConfigurationProperties({WebProperties.class})
public class WebConfiguration {
    private static final Logger log = LogManager.getLogger(WebConfiguration.class);

    @Bean
    public AuthService authService(WebProperties properties) {
        FailedLoginCounter counter = new FailedLoginCounter(Path.of(properties.lockoutFile()), AuthService.MAX_FAILED_LOGINS);
        return new AuthService(properties.username(), properties.password(), counter, properties.sessionTtl(),
                Duration.ofSeconds(1), WireGuardVpnApp::terminateOnLockout, Clock.systemUTC());
    }

    /**
     * Compares the DB, the server configuration file and the running interface once the app has started, and logs
     * the differences. Read-only, and never keeps the app from starting. Here rather than in {@link VpnConfiguration},
     * which the console client uses too.
     */
    @Bean
    public ApplicationRunner startupConsistencyCheck(VpnConfigService configService) {
        return arguments -> configService.logReconciliation();
    }

    /**
     * Removes the private keys still stored in the DB ({@link StoredConfigMigration}), then compacts the DB so that
     * its files no longer hold the old values. Runs before the web server starts, which depends on it. Never keeps
     * the app from starting: failures are logged, and it is done again on every start. Here rather than in
     * {@link VpnConfiguration}, which the console client uses too: the client runs with logging off, so the result
     * would go unseen; the next start of the app converts what the client left.
     */
    @Bean
    public StoredConfigMigration.Result storedPrivateKeysRemoved(VpnConfigService configService,
                                                                 KeyValueStorage<Long, Principal> principalStorage) {
        StoredConfigMigration.Result result = configService.stripStoredPrivateKeys();
        try {
            // every start, not only when something was converted: a crash or a failure after the conversion and
            // before the compaction would otherwise leave the old values in the files for good
            principalStorage.compact();
        } catch (RuntimeException e) {
            log.warn("Unable to compact the principal DB, its files may still hold removed private keys until "
                    + "RocksDB compacts them: {}", e.toString());
        }
        return result;
    }

    /**
     * @param storedPrivateKeysRemoved unused: makes the conversion run before the web server starts
     */
    @Bean
    public WebServer webServer(WebProperties properties, AuthService authService, VpnConfigService configService,
                               StoredConfigMigration.Result storedPrivateKeysRemoved) {
        return new WebServer(properties.host(), properties.port(), authService, configService);
    }
}

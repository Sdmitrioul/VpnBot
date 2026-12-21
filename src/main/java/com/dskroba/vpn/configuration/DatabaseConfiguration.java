package com.dskroba.vpn.configuration;

import com.dskroba.vpn.principal.Principal;
import com.dskroba.vpn.principal.PrincipalConverter;
import com.dskroba.vpn.property.DatabaseProperties;
import com.dskroba.vpn.storage.KeyValueStorage;
import com.dskroba.vpn.storage.LongConverter;
import com.dskroba.vpn.storage.PermanentStorage;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.io.File;

@Configuration
@EnableConfigurationProperties({DatabaseProperties.class})
public class DatabaseConfiguration {
    /**
     * The same principal DB the Telegram bot used, so configurations created from the bot are kept.
     * Closed by Spring on shutdown (inferred {@code close()}), which keeps RocksDB consistent.
     */
    @Bean
    public KeyValueStorage<Long, Principal> principalStorage(DatabaseProperties properties) {
        return new PermanentStorage<>(new File(properties.path(), properties.principals()), LongConverter.INSTANCE, new PrincipalConverter());
    }
}

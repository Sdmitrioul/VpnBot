package com.dskroba.vpn.configuration;

import com.dskroba.vpn.WireGuardVpnApp;
import com.dskroba.vpn.property.WebProperties;
import com.dskroba.vpn.service.VpnConfigService;
import com.dskroba.vpn.web.AuthService;
import com.dskroba.vpn.web.FailedLoginCounter;
import com.dskroba.vpn.web.WebServer;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;

@Configuration
@EnableConfigurationProperties({WebProperties.class})
public class WebConfiguration {
    @Bean
    public AuthService authService(WebProperties properties) {
        FailedLoginCounter counter = new FailedLoginCounter(Path.of(properties.lockoutFile()), AuthService.MAX_FAILED_LOGINS);
        return new AuthService(properties.username(), properties.password(), counter, properties.sessionTtl(),
                Duration.ofSeconds(1), WireGuardVpnApp::terminateOnLockout, Clock.systemUTC());
    }

    @Bean
    public WebServer webServer(WebProperties properties, AuthService authService, VpnConfigService configService) {
        return new WebServer(properties.host(), properties.port(), authService, configService);
    }
}

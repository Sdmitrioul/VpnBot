package com.dskroba.vpn.property;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

import java.time.Duration;

@ConfigurationProperties(prefix = "application.web")
@Validated
public record WebProperties(
        @NotBlank
        String username,
        @NotBlank @Size(min = 12, message = "must be at least 12 characters")
        String password,
        @NotBlank
        String host,
        @Min(1) @Max(65535)
        int port,
        /* Failed login counter file; delete it to unlock after a lockout */
        @NotBlank
        String lockoutFile,
        @NotNull
        Duration sessionTtl
) {
    @Override
    public String toString() {
        return "WebProperties[username=%s, host=%s, port=%d, lockoutFile=%s, sessionTtl=%s]"
                .formatted(username, host, port, lockoutFile, sessionTtl);
    }
}

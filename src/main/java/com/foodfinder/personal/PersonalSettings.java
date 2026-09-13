package com.foodfinder.personal;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;
import java.net.URI;
import java.time.Duration;
import java.util.List;

@ConfigurationProperties("foodfinder.personal")
public record PersonalSettings(@DefaultValue("180d") Duration sessionTtl,
                               @DefaultValue("true") boolean secureCookie,
                               @DefaultValue List<String> allowedOrigins) {
    public PersonalSettings {
        if (sessionTtl == null || sessionTtl.compareTo(Duration.ofMinutes(1)) < 0
                || sessionTtl.compareTo(Duration.ofDays(365)) > 0)
            throw new IllegalArgumentException("personal.session-ttl must be between 1 minute and 365 days");
        allowedOrigins = allowedOrigins == null ? List.of() : allowedOrigins.stream().map(String::trim)
                .filter(s -> !s.isEmpty()).distinct().toList();
        for (String origin : allowedOrigins) {
            URI uri = URI.create(origin);
            if (uri.getHost() == null || uri.getUserInfo() != null || uri.getQuery() != null
                    || uri.getFragment() != null || !uri.getPath().isEmpty() || origin.contains("*")
                    || !("https".equals(uri.getScheme()) || (!secureCookie && "http".equals(uri.getScheme())
                    && List.of("localhost", "127.0.0.1").contains(uri.getHost()))))
                throw new IllegalArgumentException("Use exact HTTPS personal origins; HTTP loopback requires secure-cookie=false");
        }
    }
}

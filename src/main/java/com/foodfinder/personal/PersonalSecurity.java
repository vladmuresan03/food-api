package com.foodfinder.personal;

import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.*;
import org.springframework.core.annotation.Order;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.web.cors.*;
import org.springframework.web.filter.CorsFilter;
import tools.jackson.databind.ObjectMapper;
import java.time.Clock;
import java.util.List;

@Configuration
@EnableConfigurationProperties(PersonalSettings.class)
public class PersonalSecurity {
    @Bean public Clock personalClock() { return Clock.systemUTC(); }
    @Bean @Order(1)
    public SecurityFilterChain personalChain(HttpSecurity http,PersonalSettings settings,
                                            AnonymousSessions sessions,ObjectMapper mapper) throws Exception {
        CorsConfiguration cors=new CorsConfiguration();
        cors.setAllowedOrigins(settings.allowedOrigins());cors.setAllowCredentials(true);
        cors.setAllowedMethods(List.of("GET","POST","PUT","PATCH","DELETE","OPTIONS"));
        cors.setAllowedHeaders(List.of("Content-Type","X-FF-Client","X-FF-CSRF","Idempotency-Key"));
        UrlBasedCorsConfigurationSource source=new UrlBasedCorsConfigurationSource();
        source.registerCorsConfiguration("/v1/**",cors);
        return http.securityMatcher("/v1/**")
            .cors(c->c.configurationSource(source))
            // Replaced only on this chain by PersonalAccessFilter's origin + synchronizer-token checks.
            .csrf(c->c.disable())
            .sessionManagement(s->s.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
            .requestCache(c->c.disable())
            .authorizeHttpRequests(a->a.anyRequest().permitAll())
            .addFilterAfter(new PersonalAccessFilter(sessions,settings,mapper),CorsFilter.class).build();
    }
}

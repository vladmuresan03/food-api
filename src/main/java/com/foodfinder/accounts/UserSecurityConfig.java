package com.foodfinder.accounts;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter;
import org.springframework.web.cors.CorsConfiguration;
import org.springframework.web.cors.CorsConfigurationSource;
import org.springframework.web.cors.UrlBasedCorsConfigurationSource;
import tools.jackson.databind.ObjectMapper;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;

@Configuration
public class UserSecurityConfig {

    @Value("${foodfinder.allowed-origins:}")
    private String allowedOrigins;

    @Bean
    @Order(2)
    public SecurityFilterChain userAccountChain(
            HttpSecurity http,
            UserAccountService accountService,
            ObjectMapper mapper) throws Exception {
        return http
                .securityMatcher("/api/auth/**", "/api/me", "/api/me/**")
                .csrf(csrf -> csrf.disable())
                .cors(cors -> cors.configurationSource(userCorsSource()))
                .sessionManagement(s -> s.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .requestCache(c -> c.disable())
                .authorizeHttpRequests(auth -> auth
                        .requestMatchers(HttpMethod.OPTIONS, "/**").permitAll()
                        .requestMatchers(HttpMethod.POST, "/api/auth/register", "/api/auth/login").permitAll()
                        .anyRequest().hasRole("USER"))
                .exceptionHandling(ex -> ex.authenticationEntryPoint((req, res, e) -> {
                    res.setStatus(401);
                    res.setContentType(MediaType.APPLICATION_JSON_VALUE);
                    res.setCharacterEncoding(StandardCharsets.UTF_8.name());
                    res.setHeader("Cache-Control", "no-store");
                    res.getWriter().write(mapper.writeValueAsString(
                            new AccountModels.ErrorResponse("UNAUTHORIZED", "Autentifică-te pentru a continua.")));
                }))
                .addFilterBefore(new BearerUserAuthFilter(accountService), UsernamePasswordAuthenticationFilter.class)
                .build();
    }

    private CorsConfigurationSource userCorsSource() {
        CorsConfiguration cfg = new CorsConfiguration();
        if (allowedOrigins != null && !allowedOrigins.isBlank()) {
            List<String> origins = Arrays.stream(allowedOrigins.split(","))
                    .map(String::trim)
                    .filter(s -> !s.isEmpty() && !"*".equals(s))
                    .toList();
            if (!origins.isEmpty()) {
                cfg.setAllowedOrigins(origins);
                cfg.setAllowedMethods(List.of("GET", "POST", "PUT", "PATCH", "DELETE", "OPTIONS"));
                cfg.setAllowedHeaders(List.of("Authorization", "Content-Type", "X-FF-Client"));
            }
        }
        UrlBasedCorsConfigurationSource source = new UrlBasedCorsConfigurationSource();
        source.registerCorsConfiguration("/**", cfg);
        return source;
    }
}

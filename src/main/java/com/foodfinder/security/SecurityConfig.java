package com.foodfinder.security;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.core.userdetails.User;
import org.springframework.security.core.userdetails.UserDetails;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.provisioning.InMemoryUserDetailsManager;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.HttpStatusEntryPoint;
import org.springframework.security.web.servlet.util.matcher.PathPatternRequestMatcher;
import org.springframework.security.web.util.matcher.RequestMatcher;
import org.springframework.web.cors.CorsConfiguration;
import org.springframework.web.cors.CorsConfigurationSource;
import org.springframework.web.cors.UrlBasedCorsConfigurationSource;

import java.util.Arrays;
import java.util.List;

import static org.springframework.http.HttpStatus.UNAUTHORIZED;

@Configuration
public class SecurityConfig {

    @Value("${foodfinder.admin.username}")
    private String adminUsername;

    @Value("${foodfinder.admin.password}")
    private String adminPassword;

    @Value("${foodfinder.allowed-origins:}")
    private String allowedOrigins;

    @Bean
    public SecurityFilterChain securityFilterChain(HttpSecurity http) throws Exception {
        // /admin/api/** is consumed by stateless clients (Basic Auth),
        // form CSRF tokens would be a usability nightmare there. /api/**
        // is public; tokens would be friction.
        PathPatternRequestMatcher adminApiAny = PathPatternRequestMatcher.withDefaults()
                .matcher("/admin/api/**");
        PathPatternRequestMatcher publicApiAny = PathPatternRequestMatcher.withDefaults()
                .matcher("/api/**");

        // The journal review UI uses the authenticated browser session. Unlike
        // the older admin API, its mutations require the rendered CSRF token.
        PathPatternRequestMatcher journalAdmin = PathPatternRequestMatcher.withDefaults()
                .matcher("/admin/api/journal/**");
        RequestMatcher legacyAdminApi = request -> adminApiAny.matches(request) && !journalAdmin.matches(request);

        http
                .csrf(csrf -> csrf.ignoringRequestMatchers(legacyAdminApi, publicApiAny))
                .cors(cors -> cors.configurationSource(corsConfigurationSource()))
                .authorizeHttpRequests(auth -> auth
                        .requestMatchers(HttpMethod.OPTIONS, "/**").permitAll()
                        .requestMatchers(HttpMethod.GET, "/", "/error", "/favicon.ico", "/favicon.svg", "/ui/*").permitAll()
                        .requestMatchers(HttpMethod.GET, "/p/*", "/r", "/r/*", "/pranz", "/.well-known/assetlinks.json", "/cont", "/cont/stare", "/cont/stergere", "/confidentialitate").permitAll()
                        .requestMatchers(HttpMethod.GET, "/grup/*", "/grup/*/stare", "/grup/ui/*").permitAll()
                        .requestMatchers(HttpMethod.HEAD, "/", "/grup/*", "/grup/ui/*", "/favicon.ico", "/favicon.svg", "/ui/*").permitAll()
                        .requestMatchers(HttpMethod.POST, "/grup", "/grup/*/vot", "/grup/*/alegere").permitAll()
                        .requestMatchers(HttpMethod.POST, "/cont/login", "/cont/register", "/cont/logout", "/cont/logout-others", "/cont/sesiuni/*/revoca", "/cont/stergere").permitAll()
                        .requestMatchers(HttpMethod.GET, "/actuator/health", "/actuator/health/**", "/actuator/info").permitAll()
                        .requestMatchers(HttpMethod.HEAD, "/actuator/health", "/api/**", "/p/*", "/r", "/r/*", "/pranz", "/.well-known/assetlinks.json", "/cont", "/cont/stergere", "/confidentialitate").permitAll()
                        .requestMatchers(HttpMethod.GET, "/api/**").permitAll()
                        .requestMatchers(HttpMethod.POST, "/api/journal/contributions").permitAll()
                        .requestMatchers(HttpMethod.DELETE, "/api/journal/contributions/*").permitAll()
                        .requestMatchers("/admin/**", "/admin/api/**").hasRole("ADMIN")
                        .anyRequest().denyAll())
                .formLogin(form -> form
                        .loginPage("/admin/login")
                        .defaultSuccessUrl("/admin", true)
                        .permitAll())
                .httpBasic(basic -> basic.authenticationEntryPoint(new HttpStatusEntryPoint(UNAUTHORIZED)))
                .logout(logout -> logout
                        .logoutRequestMatcher(PathPatternRequestMatcher.withDefaults()
                                .matcher(HttpMethod.POST, "/admin/logout"))
                        .logoutSuccessUrl("/admin/login?logout")
                        .invalidateHttpSession(true)
                        .deleteCookies("JSESSIONID"))
                .sessionManagement(s -> s.sessionCreationPolicy(
                        org.springframework.security.config.http.SessionCreationPolicy.IF_REQUIRED));

        return http.build();
    }

    @Bean
    public InMemoryUserDetailsManager userDetailsService(PasswordEncoder encoder) {
        UserDetails admin = User.withUsername(adminUsername)
                .password(encoder.encode(adminPassword))
                .roles("ADMIN")
                .build();
        return new InMemoryUserDetailsManager(admin);
    }

    @Bean
    public PasswordEncoder passwordEncoder() {
        return new BCryptPasswordEncoder();
    }

    private CorsConfigurationSource corsConfigurationSource() {
        CorsConfiguration cfg = new CorsConfiguration();
        if (allowedOrigins != null && !allowedOrigins.isBlank()) {
            List<String> origins = Arrays.stream(allowedOrigins.split(","))
                    .map(String::trim)
                    .filter(s -> !s.isEmpty())
                    .toList();
            if (origins.contains("*")) {
                throw new IllegalStateException("Wildcard CORS origins are not allowed");
            }
            if (!origins.isEmpty()) {
                cfg.setAllowedOrigins(origins);
                cfg.setAllowedMethods(List.of("GET", "POST", "PUT", "PATCH", "DELETE", "OPTIONS"));
                cfg.setAllowedHeaders(List.of("*"));
            }
        }
        UrlBasedCorsConfigurationSource source = new UrlBasedCorsConfigurationSource();
        source.registerCorsConfiguration("/**", cfg);
        return source;
    }
}

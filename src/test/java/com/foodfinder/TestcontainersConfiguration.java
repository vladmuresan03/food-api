package com.foodfinder;

import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Bean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.core.env.Environment;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

/**
 * Spins up a real PostgreSQL 16 container for the test suite and binds it as
 * the application's primary DataSource via Spring Boot's
 * {@code @ServiceConnection} support. Replaces the local-PostgreSQL
 * dependency that the project carried before; the existing CI service
 * container is no longer needed and tests can be run on any machine with
 * Docker.
 *
 * <p>For an isolated local test cluster use -Dfoodfinder.tests.database=local
 * plus explicit spring.datasource settings. A guard rejects non-loopback URLs,
 * the default server port and database names without the _test suffix.</p>
 */
@TestConfiguration(proxyBeanMethods = false)
public class TestcontainersConfiguration {

    @Bean
    @ServiceConnection
    @ConditionalOnProperty(name="foodfinder.tests.database", havingValue="container", matchIfMissing=true)
    PostgreSQLContainer<?> postgresContainer() {
        return new PostgreSQLContainer<>(DockerImageName.parse("postgres:16-alpine"))
                .withDatabaseName("foodfinder_test")
                .withUsername("foodfinder")
                .withPassword("foodfinder")
                .withReuse(true);
    }
    @Bean
    static org.springframework.beans.factory.config.BeanFactoryPostProcessor isolatedLocalDatabaseGuard(Environment environment) {
        return factory -> {
            String mode = environment.getProperty("foodfinder.tests.database", "container");
            if (mode.equals("container")) return;
            if (!mode.equals("local")) {
                throw new IllegalArgumentException("Test database mode must be container or local");
            }
            String url = environment.getRequiredProperty("spring.datasource.url");
            if (!url.matches("jdbc:postgresql://127\\.0\\.0\\.1:(?!5432/)[0-9]{4,5}/[a-z0-9_]+_test")) {
                throw new IllegalArgumentException("Local tests require an explicit isolated loopback port and _test database");
            }
        };
    }
}

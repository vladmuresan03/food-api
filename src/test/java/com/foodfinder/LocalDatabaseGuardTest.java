package com.foodfinder;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import org.springframework.mock.env.MockEnvironment;
import static org.junit.jupiter.api.Assertions.*;

class LocalDatabaseGuardTest {
    @Test void rejectsUnsafeUrlsBeforeBeanInitialization() {
        for(String url:new String[]{"jdbc:postgresql://live.example:55439/ff_test",
            "jdbc:postgresql://127.0.0.1:5432/ff_test","jdbc:postgresql://127.0.0.1:55439/production"}) {
            var guard=TestcontainersConfiguration.isolatedLocalDatabaseGuard(new MockEnvironment().withProperty("foodfinder.tests.database","local").withProperty("spring.datasource.url",url));
            assertThrows(IllegalArgumentException.class,()->guard.postProcessBeanFactory(new DefaultListableBeanFactory()));
        }
    }
    @Test void acceptsExplicitIsolatedTestUrl() {
        var guard=TestcontainersConfiguration.isolatedLocalDatabaseGuard(new MockEnvironment().withProperty("foodfinder.tests.database","local")
            .withProperty("spring.datasource.url","jdbc:postgresql://127.0.0.1:55439/ff_slice2_test"));
        assertDoesNotThrow(()->guard.postProcessBeanFactory(new DefaultListableBeanFactory()));
    }
    @Test void misspelledModeCannotFallBackToDefaultDatasource() {
        var guard=TestcontainersConfiguration.isolatedLocalDatabaseGuard(new MockEnvironment()
            .withProperty("foodfinder.tests.database","skip"));
        assertThrows(IllegalArgumentException.class,()->guard.postProcessBeanFactory(new DefaultListableBeanFactory()));
    }
}

package com.foodfinder.personal;

import org.junit.jupiter.api.Test;
import java.time.Duration;
import java.util.List;
import static org.junit.jupiter.api.Assertions.*;

class PersonalSettingsTest {
    @Test void refusesWildcardMalformedAndInsecureProductionOrigins() {
        for(String origin:List.of("*","https://*.treloc.com","null","http://food.treloc.com","https://food.treloc.com/path","https://food.treloc.com/"))
            assertThrows(IllegalArgumentException.class,()->new PersonalSettings(Duration.ofDays(180),true,List.of(origin)));
    }
    @Test void trimsExactOriginsAndPermitsExplicitLocalDevelopment() {
        assertEquals(List.of("https://food.treloc.com"),new PersonalSettings(Duration.ofDays(180),true,List.of(" https://food.treloc.com ")).allowedOrigins());
        assertDoesNotThrow(()->new PersonalSettings(Duration.ofDays(1),false,List.of("http://localhost:3000")));
        assertThrows(IllegalArgumentException.class,()->new PersonalSettings(Duration.ofDays(1),true,List.of("http://localhost:3000")));
    }
    @Test void lifetimeMustBeFiniteAndPositive() {
        assertThrows(IllegalArgumentException.class,()->new PersonalSettings(Duration.ZERO,true,List.of()));
        assertThrows(IllegalArgumentException.class,()->new PersonalSettings(Duration.ofDays(366),true,List.of()));
    }
}

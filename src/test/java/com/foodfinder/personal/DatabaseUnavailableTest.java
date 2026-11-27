package com.foodfinder.personal;

import org.junit.jupiter.api.Test;
import org.springframework.mock.web.*;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.CannotCreateTransactionException;
import tools.jackson.databind.json.JsonMapper;
import java.time.Duration;
import java.util.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;
import static org.junit.jupiter.api.Assertions.*;

class DatabaseUnavailableTest {
    @Test void transactionConnectionFailureReturns503()throws Exception{
        var sessions=mock(AnonymousSessions.class);
        when(sessions.bootstrap(any(),any())).thenThrow(new CannotCreateTransactionException("internal connection details"));
        MockMvcBuilders.standaloneSetup(new PersonalController(sessions,mock(PreferencesStore.class)))
            .setControllerAdvice(new PersonalExceptionHandler()).build().perform(post("/v1/session"))
            .andExpect(status().isServiceUnavailable()).andExpect(jsonPath("$.error.code").value("service_unavailable"));
    }
    @Test void failureBeforeControllerAlsoReturns503()throws Exception{
        var sessions=mock(AnonymousSessions.class);when(sessions.find(any())).thenThrow(new org.springframework.jdbc.CannotGetJdbcConnectionException("unavailable"));
        var filter=new PersonalAccessFilter(sessions,new PersonalSettings(Duration.ofDays(180),true,List.of()),JsonMapper.builder().build());
        var request=new MockHttpServletRequest("GET","/v1/me/preferences");var response=new MockHttpServletResponse();
        filter.doFilter(request,response,(req,res)->fail("Controller must not run"));assertEquals(503,response.getStatus());assertTrue(response.getContentAsString().contains("service_unavailable"));
    }
    @Test void actualRefusedPostgresConnectionReturns503WithoutErrorDetails()throws Exception{
        int port;try(var socket=new java.net.ServerSocket(0)){port=socket.getLocalPort();}
        var data=new org.springframework.jdbc.datasource.DriverManagerDataSource("jdbc:postgresql://127.0.0.1:"+port+"/isolated_unavailable_test?connectTimeout=1","test","");
        var sessions=new AnonymousSessions(new org.springframework.jdbc.core.JdbcTemplate(data),new PersonalSettings(Duration.ofDays(180),true,List.of()),java.time.Clock.systemUTC());
        var filter=new PersonalAccessFilter(sessions,new PersonalSettings(Duration.ofDays(180),true,List.of()),JsonMapper.builder().build());
        var request=new MockHttpServletRequest("GET","/v1/me/preferences");request.setCookies(new jakarta.servlet.http.Cookie("ff_session","a".repeat(43)));
        var response=new MockHttpServletResponse();filter.doFilter(request,response,(req,res)->fail("Controller must not run"));
        assertEquals(503,response.getStatus());assertFalse(response.getContentAsString().contains("jdbc"));
    }
}

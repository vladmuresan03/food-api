package com.foodfinder.personal;

import jakarta.servlet.*;
import jakarta.servlet.http.*;
import org.springframework.web.filter.OncePerRequestFilter;
import tools.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Set;

/** Exact Origin + bootstrap header or session-bound synchronizer token on writes.
 * Runs only in the stateless /v1 chain, never authenticates an admin principal. */
final class PersonalAccessFilter extends OncePerRequestFilter {
    private final AnonymousSessions sessions;
    private final PersonalSettings settings;
    private final ObjectMapper mapper;
    PersonalAccessFilter(AnonymousSessions sessions,PersonalSettings settings,ObjectMapper mapper) {
        this.sessions=sessions;this.settings=settings;this.mapper=mapper;
    }
    @Override protected void doFilterInternal(HttpServletRequest request,HttpServletResponse response,FilterChain chain)
            throws ServletException,IOException {
        String path=request.getRequestURI().substring(request.getContextPath().length());
        boolean bootstrap=path.equals("/v1/session") && request.getMethod().equals("POST");
        boolean privatePath=path.startsWith("/v1/me/") || path.startsWith("/v1/calibration/");
        boolean unsafe=!Set.of("GET","HEAD","OPTIONS").contains(request.getMethod());
        try {
            if(bootstrap || privatePath) response.setHeader("Cache-Control","no-store");
            if(unsafe && !settings.allowedOrigins().contains(request.getHeader("Origin"))) throw PersonalError.csrf();
            if(bootstrap) {
                if(!"1".equals(request.getHeader("X-FF-Client"))) throw PersonalError.csrf();
            } else if(privatePath || unsafe) {
                String token=sessions.cookie(request);
                AnonymousSessions.Session session=sessions.find(token).orElseThrow(PersonalError::noSession);
                if(unsafe) {
                    String csrf=request.getHeader("X-FF-CSRF");
                    if(csrf==null || !MessageDigest.isEqual(session.csrfToken().getBytes(StandardCharsets.UTF_8),csrf.getBytes(StandardCharsets.UTF_8)))
                        throw PersonalError.csrf();
                }
                request.setAttribute(AnonymousSessions.ATTRIBUTE,sessions.renew(session,token,response));
            }
            chain.doFilter(request,response);
        } catch(PersonalError error) {
            response.setStatus(error.status);response.setContentType("application/json");
            response.getWriter().write(mapper.writeValueAsString(error.body()));
        }
    }
}

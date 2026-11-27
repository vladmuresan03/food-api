package com.foodfinder.journal;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ReadListener;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletInputStream;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletRequestWrapper;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.ByteArrayInputStream;
import java.io.IOException;

/** Enforces the JSON cap before Jackson buffers/parses an untrusted image. */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 20)
public class JournalUploadLimitFilter extends OncePerRequestFilter {
    static final int MAX_BODY = 7 * 1024 * 1024;
    private final boolean enabled;
    public JournalUploadLimitFilter(@Value("${foodfinder.journal.contributions-enabled:false}") boolean enabled) {
        this.enabled = enabled;
    }
    @Override protected boolean shouldNotFilter(HttpServletRequest request) {
        return !request.getMethod().equals("POST") || !request.getRequestURI().equals(request.getContextPath() + "/api/journal/contributions");
    }
    @Override protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response,
                                              FilterChain chain) throws ServletException, IOException {
        if (!enabled) { reject(response, 503, "Photo contributions are not enabled yet"); return; }
        try { JournalService.tokenHash(request.getHeader("Authorization")); }
        catch (JournalException e) { reject(response, e.status(), e.getMessage()); return; }
        if (request.getContentLengthLong() > MAX_BODY) { reject(response, 413, "Contribution exceeds size limit"); return; }
        byte[] body = request.getInputStream().readNBytes(MAX_BODY + 1);
        if (body.length > MAX_BODY) { reject(response, 413, "Contribution exceeds size limit"); return; }
        chain.doFilter(new HttpServletRequestWrapper(request) {
            @Override public ServletInputStream getInputStream() {
                var stream = new ByteArrayInputStream(body);
                return new ServletInputStream() {
                    @Override public int read() { return stream.read(); }
                    @Override public int read(byte[] b, int off, int len) { return stream.read(b, off, len); }
                    @Override public boolean isFinished() { return stream.available() == 0; }
                    @Override public boolean isReady() { return true; }
                    @Override public void setReadListener(ReadListener listener) { throw new UnsupportedOperationException(); }
                };
            }
        }, response);
    }
    private static void reject(HttpServletResponse response, int status, String detail) throws IOException {
        response.setStatus(status);
        response.setContentType("application/problem+json");
        response.setHeader("Cache-Control", "no-store");
        response.getWriter().write("{\"status\":" + status + ",\"detail\":\"" + detail + "\"}");
    }
}

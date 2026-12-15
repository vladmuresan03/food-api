package com.foodfinder.common;

import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestMethod;

/**
 * Sends visitors on the public web host (food.treloc.com) straight to the primary
 * daily lunch experience (/pranz) via a relative Location header so HTTPS is always
 * preserved behind reverse proxies, while preserving the admin login redirect on
 * the API/admin host.
 */
@Controller
public class RootRedirectController {

    @RequestMapping(value = "/", method = {RequestMethod.GET, RequestMethod.HEAD})
    public ResponseEntity<Void> root(HttpServletRequest request) {
        String forwardedHost = request.getHeader("X-Forwarded-Host");
        String host = (forwardedHost != null && !forwardedHost.isBlank())
                ? forwardedHost.split(",")[0].trim()
                : request.getHeader("Host");
        String target = "/admin/login";
        if (host != null) {
            String bareHost = host.split(":")[0].trim().toLowerCase();
            if ("food.treloc.com".equals(bareHost) || "www.food.treloc.com".equals(bareHost)) {
                target = "/pranz";
            }
        }
        return ResponseEntity.status(HttpStatus.FOUND)
                .header(HttpHeaders.LOCATION, target)
                .build();
    }
}

package com.foodfinder.common;

import jakarta.servlet.http.HttpServletRequest;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.GetMapping;

/**
 * Serves the public Cluj catalog at "/" on the public web host (food.treloc.com)
 * while preserving the admin login redirect on the API/admin host.
 */
@Controller
public class RootRedirectController {

    @GetMapping("/")
    public String root(HttpServletRequest request) {
        String forwardedHost = request.getHeader("X-Forwarded-Host");
        String host = (forwardedHost != null && !forwardedHost.isBlank())
                ? forwardedHost.split(",")[0].trim()
                : request.getHeader("Host");
        if (host != null) {
            String bareHost = host.split(":")[0].trim().toLowerCase();
            if ("food.treloc.com".equals(bareHost) || "www.food.treloc.com".equals(bareHost)) {
                return "redirect:/r";
            }
        }
        return "redirect:/admin/login";
    }
}

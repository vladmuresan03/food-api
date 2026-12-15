package com.foodfinder.common;

import jakarta.servlet.http.HttpServletRequest;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.GetMapping;

/**
 * Sends visitors on the public web host (food.treloc.com) straight to the primary
 * daily lunch experience (/pranz), while preserving the admin login redirect on
 * the API/admin host.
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
                return "redirect:/pranz";
            }
        }
        return "redirect:/admin/login";
    }
}

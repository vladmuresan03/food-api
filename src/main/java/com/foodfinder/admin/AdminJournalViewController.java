package com.foodfinder.admin;

import jakarta.servlet.http.HttpServletResponse;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.GetMapping;

/** The existing admin session protects the voluntary journal contribution queue. */
@Controller
public class AdminJournalViewController {

    @GetMapping("/admin/journal")
    public String journal(HttpServletResponse response) {
        response.setHeader("Cache-Control", "no-store");
        return "admin/journal";
    }
}

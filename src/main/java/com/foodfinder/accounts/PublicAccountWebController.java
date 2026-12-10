package com.foodfinder.accounts;

import jakarta.servlet.http.HttpServletRequest;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;

import java.time.Duration;

/**
 * Public web pages required for Google Play User Data & Account Deletion policy:
 *  - /cont/stergere (self-service web account deletion)
 *  - /confidentialitate (transparent privacy policy)
 */
@Controller
public class PublicAccountWebController {

    private final UserAccountService accountService;
    private final AuthRateLimiter rateLimiter;

    public PublicAccountWebController(UserAccountService accountService, AuthRateLimiter rateLimiter) {
        this.accountService = accountService;
        this.rateLimiter = rateLimiter;
    }

    @GetMapping("/cont/stergere")
    public String deleteAccountPage(Model model) {
        model.addAttribute("deleted", false);
        model.addAttribute("errorMessage", null);
        return "public/account-delete";
    }

    @PostMapping("/cont/stergere")
    public String deleteAccountSubmit(
            @RequestParam(defaultValue = "") String email,
            @RequestParam(defaultValue = "") String password,
            HttpServletRequest request,
            Model model) {
        String ip = request.getHeader("CF-Connecting-IP");
        if (ip == null || ip.isBlank()) ip = request.getRemoteAddr();
        if (!rateLimiter.tryConsume("webdel:ip:" + ip, 10, Duration.ofMinutes(15))) {
            model.addAttribute("deleted", false);
            model.addAttribute("errorMessage", "Prea multe încercări. Așteaptă câteva minute și încearcă din nou.");
            model.addAttribute("email", email);
            return "public/account-delete";
        }
        try {
            accountService.deleteAccountByCredentials(email, password);
            model.addAttribute("deleted", true);
            model.addAttribute("errorMessage", null);
        } catch (UserAccountService.AccountException ex) {
            model.addAttribute("deleted", false);
            model.addAttribute("errorMessage", ex.getMessage());
            model.addAttribute("email", email);
        }
        return "public/account-delete";
    }

    @GetMapping("/confidentialitate")
    public String privacyPolicyPage() {
        return "public/privacy";
    }
}

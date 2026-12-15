package com.foodfinder.accounts;

import com.foodfinder.group.MealPollController;
import com.foodfinder.group.MealPollService;
import com.foodfinder.publicapi.PublicShareController;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.HttpHeaders;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.ControllerAdvice;
import org.springframework.web.bind.annotation.ModelAttribute;

/**
 * Populates the shared public header state (optional signed-in user and active group poll badge)
 * across every public HTML page so navigation stays consistent from /pranz to /r, /grup, and /cont.
 */
@ControllerAdvice(assignableTypes = {
        PublicShareController.class,
        MealPollController.class,
        PublicAccountWebController.class
})
public class PublicChromeAdvice {

    private final ObjectProvider<WebUserSessionHelper> webSessionsProvider;
    private final ObjectProvider<MealPollService> mealPollsProvider;

    public PublicChromeAdvice(
            ObjectProvider<WebUserSessionHelper> webSessionsProvider,
            ObjectProvider<MealPollService> mealPollsProvider) {
        this.webSessionsProvider = webSessionsProvider;
        this.mealPollsProvider = mealPollsProvider;
    }

    @ModelAttribute
    public void populatePublicChrome(
            HttpServletRequest request,
            HttpServletResponse response,
            Model model) {
        String method = request.getMethod();
        if (!"GET".equalsIgnoreCase(method) && !"HEAD".equalsIgnoreCase(method)) {
            return;
        }
        String uri = request.getRequestURI();
        if (uri != null && (uri.endsWith("/stare") || uri.startsWith("/api/"))) {
            return;
        }

        WebUserSessionHelper webSessions = webSessionsProvider.getIfAvailable();
        AccountModels.AuthenticatedUser accountUser = webSessions == null
                ? null
                : webSessions.currentUser(request).orElse(null);

        long activePollCount = 0L;
        if (accountUser != null) {
            response.setHeader(HttpHeaders.CACHE_CONTROL, "private, no-store");
            MealPollService pollSvc = mealPollsProvider.getIfAvailable();
            if (pollSvc != null) {
                activePollCount = pollSvc.listUserPolls(accountUser.userId()).stream()
                        .filter(p -> !p.departed() && p.winnerKey() == null)
                        .count();
            }
        }

        model.addAttribute("accountUser", accountUser);
        model.addAttribute("activePollCount", activePollCount);
    }
}

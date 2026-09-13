package com.foodfinder.personal;

import jakarta.servlet.http.*;
import org.springframework.web.bind.annotation.*;
import java.util.*;

@RestController
@RequestMapping("/v1")
public class PersonalController {
    private final AnonymousSessions sessions; private final PreferencesStore preferences;
    public PersonalController(AnonymousSessions sessions,PreferencesStore preferences) { this.sessions=sessions;this.preferences=preferences; }
    @PostMapping("/session")
    public Object session(HttpServletRequest request,HttpServletResponse response) {
        var session=sessions.bootstrap(request,response);
        return Map.of("session_id",session.id(),"csrf_token",session.csrfToken(),"created_at",session.createdAt(),
            "expires_at",session.expiresAt(),"has_preferences",preferences.read(session).updatedAt()!=null,"has_completed_calibration",preferences.hasCompletedCalibration(session));
    }
    @GetMapping("/me/preferences")
    public Object get(HttpServletRequest request) { return preferences.response(preferences.read(AnonymousSessions.require(request))); }
    @PutMapping("/me/preferences")
    public Object put(HttpServletRequest request,@RequestBody Map<String,Object> body) {
        return preferences.response(preferences.replace(AnonymousSessions.require(request),Preferences.parse(body)));
    }
}

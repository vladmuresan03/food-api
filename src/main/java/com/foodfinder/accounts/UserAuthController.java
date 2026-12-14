package com.foodfinder.accounts;

import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

@RestController
public class UserAuthController {

    private static final int MAX_REGISTERS_PER_HOUR_PER_IP = 8;
    private static final int MAX_LOGINS_PER_15M_PER_IP = 20;
    private static final int MAX_LOGINS_PER_15M_PER_EMAIL = 10;

    private final UserAccountService accountService;
    private final AuthRateLimiter rateLimiter;

    public UserAuthController(UserAccountService accountService, AuthRateLimiter rateLimiter) {
        this.accountService = accountService;
        this.rateLimiter = rateLimiter;
    }

    @PostMapping("/api/auth/register")
    public ResponseEntity<AccountModels.AuthResponse> register(
            @RequestBody(required = false) AccountModels.RegisterRequest request,
            HttpServletRequest httpRequest) {
        String ip = clientIp(httpRequest);
        if (!rateLimiter.tryConsume("reg:ip:" + ip, MAX_REGISTERS_PER_HOUR_PER_IP, Duration.ofHours(1))) {
            throw new UserAccountService.AccountException(
                    HttpStatus.TOO_MANY_REQUESTS, "RATE_LIMITED",
                    "Prea multe încercări de creare cont. Încearcă din nou mai târziu.");
        }
        return ResponseEntity.status(HttpStatus.CREATED).body(accountService.register(request));
    }

    @PostMapping("/api/auth/login")
    public ResponseEntity<AccountModels.AuthResponse> login(
            @RequestBody(required = false) AccountModels.LoginRequest request,
            HttpServletRequest httpRequest) {
        String ip = clientIp(httpRequest);
        String emailKey = request == null || request.email() == null
                ? ""
                : request.email().trim().toLowerCase(Locale.ROOT);
        if (!rateLimiter.tryConsume("login:ip:" + ip, MAX_LOGINS_PER_15M_PER_IP, Duration.ofMinutes(15))
                || (!emailKey.isEmpty() && !rateLimiter.tryConsume(
                "login:email:" + emailKey, MAX_LOGINS_PER_15M_PER_EMAIL, Duration.ofMinutes(15)))) {
            throw new UserAccountService.AccountException(
                    HttpStatus.TOO_MANY_REQUESTS, "RATE_LIMITED",
                    "Prea multe încercări de autentificare. Așteaptă câteva minute și încearcă din nou.");
        }
        return ResponseEntity.ok(accountService.login(request));
    }

    @PostMapping("/api/auth/logout")
    public ResponseEntity<Void> logout(@AuthenticationPrincipal AccountModels.AuthenticatedUser user) {
        accountService.logout(user.sessionId());
        return ResponseEntity.noContent().build();
    }

    @PostMapping("/api/auth/logout-all")
    public ResponseEntity<Void> logoutAll(
            @AuthenticationPrincipal AccountModels.AuthenticatedUser user,
            @RequestParam(defaultValue = "false") boolean keepCurrent) {
        accountService.logoutAll(user.userId(), keepCurrent ? user.sessionId() : null);
        return ResponseEntity.noContent().build();
    }

    @GetMapping("/api/me/sessions")
    public List<AccountModels.SessionInfoDto> listSessions(
            @AuthenticationPrincipal AccountModels.AuthenticatedUser user) {
        return accountService.listActiveSessions(user.userId(), user.sessionId());
    }

    @DeleteMapping("/api/me/sessions/{sessionId}")
    public ResponseEntity<Void> revokeSession(
            @AuthenticationPrincipal AccountModels.AuthenticatedUser user,
            @PathVariable UUID sessionId) {
        accountService.revokeSession(user.userId(), sessionId);
        return ResponseEntity.noContent().build();
    }

    @GetMapping("/api/me")
    public AccountModels.UserProfileDto me(@AuthenticationPrincipal AccountModels.AuthenticatedUser user) {
        return accountService.loadProfile(user.userId());
    }

    @PatchMapping("/api/me")
    public AccountModels.UserProfileDto updateProfile(
            @AuthenticationPrincipal AccountModels.AuthenticatedUser user,
            @RequestBody(required = false) AccountModels.UpdateProfileRequest request) {
        return accountService.updateProfile(user, request);
    }

    @DeleteMapping("/api/me")
    public ResponseEntity<Void> deleteAccount(
            @AuthenticationPrincipal AccountModels.AuthenticatedUser user,
            @RequestBody(required = false) AccountModels.DeleteAccountRequest request) {
        accountService.deleteAccount(user.userId(), request == null ? null : request.password());
        return ResponseEntity.noContent().build();
    }

    @GetMapping("/api/me/sync")
    public AccountModels.SyncSnapshotDto getSync(@AuthenticationPrincipal AccountModels.AuthenticatedUser user) {
        return accountService.getSyncSnapshot(user.userId());
    }

    @PutMapping("/api/me/sync")
    public AccountModels.SyncSnapshotDto putSync(
            @AuthenticationPrincipal AccountModels.AuthenticatedUser user,
            @RequestBody(required = false) AccountModels.SyncPutRequest request) {
        return accountService.putSyncSnapshot(user.userId(), request);
    }

    @ExceptionHandler(UserAccountService.AccountException.class)
    public ResponseEntity<AccountModels.ErrorResponse> handleAccountError(UserAccountService.AccountException ex) {
        return ResponseEntity.status(ex.status())
                .body(new AccountModels.ErrorResponse(ex.code(), ex.getMessage()));
    }

    @ExceptionHandler(UserAccountService.SyncConflictException.class)
    public ResponseEntity<AccountModels.SyncConflictResponse> handleSyncConflict(UserAccountService.SyncConflictException ex) {
        return ResponseEntity.status(HttpStatus.CONFLICT)
                .body(new AccountModels.SyncConflictResponse(
                        "SYNC_CONFLICT", ex.getMessage(), ex.serverSnapshot()));
    }

    private static String clientIp(HttpServletRequest req) {
        String cfIp = req.getHeader("CF-Connecting-IP");
        if (cfIp != null && !cfIp.isBlank()) return cfIp.trim();
        String xff = req.getHeader("X-Forwarded-For");
        if (xff != null && !xff.isBlank()) {
            int comma = xff.indexOf(',');
            return (comma > 0 ? xff.substring(0, comma) : xff).trim();
        }
        return req.getRemoteAddr() == null ? "unknown" : req.getRemoteAddr();
    }
}

package com.foodfinder.admin;

import jakarta.validation.Valid;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * Stateless admin API for periodic daily-menu sync scripts.
 * Authenticated via Basic Auth (ADMIN role); idempotent by {@code menuKey}.
 */
@RestController
@RequestMapping("/admin/api/daily-menus")
public class AdminDailyMenuController {

    private final DailyMenuAdminService service;
    private final DailySyncStatusService syncStatus;

    public AdminDailyMenuController(DailyMenuAdminService service, DailySyncStatusService syncStatus) {
        this.service = service;
        this.syncStatus = syncStatus;
    }

    @GetMapping(produces = MediaType.APPLICATION_JSON_VALUE)
    public List<DailyMenuAdminService.DailyMenuAdminRow> list() {
        return service.listLunchMenus();
    }

    @GetMapping(value = "/sync-status", produces = MediaType.APPLICATION_JSON_VALUE)
    public DailySyncStatusService.SyncStatusSnapshot syncStatus() {
        return syncStatus.readStatus();
    }

    @PostMapping(consumes = MediaType.APPLICATION_JSON_VALUE, produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<DailyMenuAdminService.DailyMenuUpsertResult> upsert(
            @RequestBody @Valid DailyMenuAdminService.DailyMenuUpsertRequest request,
            Authentication auth) {
        String actor = (auth == null) ? "admin" : auth.getName();
        return ResponseEntity.ok(service.upsert(request, actor));
    }
}

package com.foodfinder.publicapi;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.CacheControl;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

/**
 * Serves Android Digital Asset Links so https://food.treloc.com/pranz, /r/*, and /p/*
 * open directly inside the installed FoodFinder Android app without a browser disambiguation prompt.
 */
@RestController
public class AppLinksController {

    private static final String DEFAULT_UPLOAD_SHA256 =
            "61:F1:2C:6B:63:12:48:42:2B:53:DF:C1:32:95:F3:6A:A7:AE:D4:A2:AE:43:D7:D9:4F:94:35:CA:17:A5:76:1D";

    private final String packageName;
    private final List<String> sha256Fingerprints;

    public AppLinksController(
            @Value("${foodfinder.android.package-name:com.treloc.food}") String packageName,
            @Value("${foodfinder.android.sha256-fingerprints:" + DEFAULT_UPLOAD_SHA256 + "}") String rawFingerprints) {
        this.packageName = packageName.trim();
        this.sha256Fingerprints = Arrays.stream(rawFingerprints.split(","))
                .map(String::trim)
                .filter(s -> !s.isEmpty())
                .distinct()
                .toList();
    }

    @GetMapping(value = "/.well-known/assetlinks.json", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<List<Map<String, Object>>> assetLinks() {
        List<Map<String, Object>> payload = List.of(Map.of(
                "relation", List.of("delegate_permission/common.handle_all_urls"),
                "target", Map.of(
                        "namespace", "android_app",
                        "package_name", packageName,
                        "sha256_cert_fingerprints", sha256Fingerprints
                )
        ));
        return ResponseEntity.ok()
                .cacheControl(CacheControl.maxAge(Duration.ofHours(1)).cachePublic())
                .contentType(MediaType.APPLICATION_JSON)
                .body(payload);
    }
}

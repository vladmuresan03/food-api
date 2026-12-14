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

    // Play App Signing cert (primary for Play Store installs) + Quantum-ready classical cert + local upload cert.
    private static final String DEFAULT_SHA256_FINGERPRINTS =
            "91:02:54:1B:87:56:F6:C1:C7:5C:44:97:06:31:0A:51:27:7F:95:EE:85:6E:5B:AB:67:33:07:BB:58:F6:46:16,"
                    + "0F:BE:87:8A:35:7B:D7:61:06:00:35:A7:70:C5:72:CF:3D:51:CA:13:1A:0D:8B:5C:A3:B8:CB:7D:5E:C3:E3:8C,"
                    + "61:F1:2C:6B:63:12:48:42:2B:53:DF:C1:32:95:F3:6A:A7:AE:D4:A2:AE:43:D7:D9:4F:94:35:CA:17:A5:76:1D";

    private final String packageName;
    private final List<String> sha256Fingerprints;

    public AppLinksController(
            @Value("${foodfinder.android.package-name:com.treloc.food}") String packageName,
            @Value("${foodfinder.android.sha256-fingerprints:" + DEFAULT_SHA256_FINGERPRINTS + "}") String rawFingerprints) {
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

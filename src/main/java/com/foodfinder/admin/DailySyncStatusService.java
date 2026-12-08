package com.foodfinder.admin;

import com.foodfinder.publicapi.PublicApiService;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.OffsetDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Reads the persisted state written atomically by {@code bin/sync_daily_menus.py}
 * ({@code <storage-dir>/daily-sync-state.json}) so the admin UI and API can display
 * live worker status, conditional 304 behavior, and learned publish-time windows.
 */
@Service
public class DailySyncStatusService {

    private static final DateTimeFormatter SHORT_RO_TS = DateTimeFormatter.ofPattern("dd.MM HH:mm");

    private final Path statePath;
    private final ObjectMapper mapper;

    public DailySyncStatusService(
            @Value("${foodfinder.storage-dir:./data/storage}") String storageDir,
            ObjectMapper mapper) {
        this.statePath = Path.of(storageDir, "daily-sync-state.json");
        this.mapper = mapper;
    }

    public SyncStatusSnapshot readStatus() {
        if (!Files.isRegularFile(statePath)) {
            return new SyncStatusSnapshot(
                    false, 10, "08:30", "12:30", "17:00 (L–J)",
                    null, null, null, null, 0, 0, List.of());
        }
        try {
            JsonNode root = mapper.readTree(statePath.toFile());
            JsonNode daemon = root.path("daemon");
            List<SourceSyncRow> rows = new ArrayList<>();
            JsonNode sources = root.path("sources");
            if (sources.isObject()) {
                for (Map.Entry<String, JsonNode> entry : sources.properties()) {
                    String key = entry.getKey();
                    JsonNode s = entry.getValue();
                    int obsCount = s.path("observedPublishTimes").isArray()
                            ? s.path("observedPublishTimes").size()
                            : 0;
                    String lastObsTime = null;
                    if (obsCount > 0) {
                        JsonNode last = s.path("observedPublishTimes").get(obsCount - 1);
                        lastObsTime = textOrNull(last, "timeOfDay");
                    }
                    rows.add(new SourceSyncRow(
                            key,
                            nonBlankOr(textOrNull(s, "label"), key),
                            textOrNull(s, "cadence"),
                            textOrNull(s, "lastOutcome"),
                            s.path("lastHttpStatus").isInt() ? s.path("lastHttpStatus").asInt() : null,
                            textOrNull(s, "confirmedForDate"),
                            formatShortTimestamp(textOrNull(s, "lastCheckedAt")),
                            textOrNull(s, "predictedWindow"),
                            obsCount,
                            lastObsTime,
                            textOrNull(s, "lastSkipReason"),
                            textOrNull(s, "lastNote")));
                }
            }
            return new SyncStatusSnapshot(
                    true,
                    daemon.path("intervalMinutes").asInt(10),
                    nonBlankOr(textOrNull(daemon, "windowStart"), "08:30"),
                    nonBlankOr(textOrNull(daemon, "windowEnd"), "12:30"),
                    nonBlankOr(textOrNull(daemon, "afternoonPreview"), "17:00 (L–J)"),
                    formatShortTimestamp(textOrNull(daemon, "lastTickAt")),
                    textOrNull(daemon, "lastTickReason"),
                    formatShortTimestamp(textOrNull(daemon, "nextTickAt")),
                    textOrNull(daemon, "lastTargetDate"),
                    daemon.path("lastPublishedCount").asInt(0),
                    daemon.path("lastFailedCount").asInt(0),
                    rows);
        } catch (Exception ignored) {
            return new SyncStatusSnapshot(
                    false, 10, "08:30", "12:30", "17:00 (L–J)",
                    null, null, null, null, 0, 0, List.of());
        }
    }

    private static String textOrNull(JsonNode node, String field) {
        JsonNode v = node.path(field);
        if (v.isMissingNode() || v.isNull()) return null;
        String txt = v.asString("");
        return txt.isBlank() ? null : txt.trim();
    }

    private static String nonBlankOr(String value, String fallback) {
        return (value == null || value.isBlank()) ? fallback : value;
    }

    private static String formatShortTimestamp(String iso) {
        if (iso == null || iso.isBlank()) return null;
        try {
            return OffsetDateTime.parse(iso)
                    .atZoneSameInstant(PublicApiService.BUCHAREST_ZONE)
                    .format(SHORT_RO_TS);
        } catch (Exception ignored) {
            return iso;
        }
    }

    public record SyncStatusSnapshot(
            boolean available,
            int intervalMinutes,
            String windowStart,
            String windowEnd,
            String afternoonPreview,
            String lastTickAt,
            String lastTickReason,
            String nextTickAt,
            String lastTargetDate,
            int lastPublishedCount,
            int lastFailedCount,
            List<SourceSyncRow> sources) {
    }

    public record SourceSyncRow(
            String key,
            String label,
            String cadence,
            String lastOutcome,
            Integer lastHttpStatus,
            String confirmedForDate,
            String lastCheckedAt,
            String predictedWindow,
            int observationsCount,
            String lastObservedTime,
            String lastSkipReason,
            String lastNote) {
    }
}

package com.foodfinder.journal;

import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.Pattern;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.UUID;

import static com.foodfinder.journal.JournalDtos.*;

@RestController
public class JournalController {
    private final JournalService service;
    public JournalController(JournalService service) { this.service = service; }

    @GetMapping("/api/journal/capabilities")
    public Capabilities capabilities() { return new Capabilities(1, service.contributionsEnabled()); }

    @GetMapping("/api/journal/catalog/locations")
    public List<Location> locations() { return service.locations(); }

    @GetMapping("/api/journal/catalog/locations/{id}/dishes")
    public List<Dish> dishes(@PathVariable @Pattern(regexp=KEY) String id) { return service.dishes(id); }

    @GetMapping("/api/journal/catalog/locations/{id}/photos")
    public List<Contribution> photos(@PathVariable @Pattern(regexp=KEY) String id,
            @RequestParam(required=false) @Pattern(regexp=KEY) String dishId,
            @RequestParam(defaultValue="100") @Min(1) @Max(100) int limit,
            @RequestParam(defaultValue="0") @Min(0) int offset) {
        return service.approved(id, dishId, limit, offset);
    }

    @PostMapping(value="/api/journal/contributions", consumes=MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<Contribution> submit(@RequestBody @Valid Submit request,
            @RequestHeader(value=HttpHeaders.AUTHORIZATION, required=false) String authorization) {
        Submitted result = service.submit(request, authorization);
        return ResponseEntity.status(result.created() ? 201 : 200).cacheControl(org.springframework.http.CacheControl.noStore())
                .body(result.contribution());
    }

    @GetMapping("/api/journal/contributions/{id}")
    public ResponseEntity<Contribution> get(@PathVariable UUID id,
            @RequestHeader(value=HttpHeaders.AUTHORIZATION, required=false) String authorization) {
        return ResponseEntity.ok().cacheControl(org.springframework.http.CacheControl.noStore()).body(service.get(id, authorization));
    }

    @DeleteMapping("/api/journal/contributions/{id}")
    public ResponseEntity<Contribution> withdraw(@PathVariable UUID id,
            @RequestHeader(value=HttpHeaders.AUTHORIZATION, required=false) String authorization) {
        return ResponseEntity.ok().cacheControl(org.springframework.http.CacheControl.noStore()).body(service.withdraw(id, authorization));
    }

    @GetMapping("/api/journal/photos/{id}.jpg")
    public ResponseEntity<byte[]> photo(@PathVariable UUID id) { return imageResponse(service.image(id, false)); }

    @GetMapping("/admin/api/journal/contributions")
    public ResponseEntity<List<AdminContribution>> queue(
            @RequestParam(defaultValue="pending") @Pattern(regexp="pending|approved|rejected|withdrawn") String status,
            @RequestParam(defaultValue="100") @Min(1) @Max(100) int limit,
            @RequestParam(defaultValue="0") @Min(0) int offset) {
        return ResponseEntity.ok().cacheControl(org.springframework.http.CacheControl.noStore())
                .body(service.queue(status, limit, offset));
    }

    @GetMapping("/admin/api/journal/contributions/{id}/image.jpg")
    public ResponseEntity<byte[]> reviewImage(@PathVariable UUID id) { return imageResponse(service.image(id, true)); }

    @PostMapping("/admin/api/journal/contributions/{id}/review")
    public ResponseEntity<AdminContribution> review(@PathVariable UUID id, @RequestBody @Valid Review request,
                                                  Authentication auth) {
        return ResponseEntity.ok().cacheControl(org.springframework.http.CacheControl.noStore())
                .body(service.review(id, request, auth.getName()));
    }

    public static ResponseEntity<byte[]> imageResponse(byte[] bytes) {
        return ResponseEntity.ok().contentType(MediaType.IMAGE_JPEG).contentLength(bytes.length)
                .header(HttpHeaders.CACHE_CONTROL, "private, no-store")
                .header("X-Content-Type-Options", "nosniff").body(bytes);
    }

    @ExceptionHandler(JournalException.class)
    public ResponseEntity<ProblemDetail> journalError(JournalException e) {
        return ResponseEntity.status(e.status()).cacheControl(org.springframework.http.CacheControl.noStore())
                .body(ProblemDetail.forStatusAndDetail(org.springframework.http.HttpStatusCode.valueOf(e.status()), e.getMessage()));
    }
}

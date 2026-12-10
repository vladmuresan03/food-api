package com.foodfinder.accounts;

import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Lightweight bounded in-memory sliding-window rate limiter protecting
 * authentication endpoints against credential stuffing and registration spam.
 */
@Component
public class AuthRateLimiter {

    private static final int MAX_TRACKED_KEYS = 10_000;

    private final Clock clock;
    private final ConcurrentHashMap<String, Deque<Long>> buckets = new ConcurrentHashMap<>();

    public AuthRateLimiter(Clock clock) {
        this.clock = clock;
    }

    public boolean tryConsume(String key, int maxRequests, Duration window) {
        if (buckets.size() > MAX_TRACKED_KEYS) {
            buckets.clear();
        }
        long now = clock.millis();
        long cutoff = now - window.toMillis();
        Deque<Long> timestamps = buckets.computeIfAbsent(key, ignored -> new ArrayDeque<>());
        synchronized (timestamps) {
            while (!timestamps.isEmpty() && timestamps.peekFirst() < cutoff) {
                timestamps.pollFirst();
            }
            if (timestamps.size() >= maxRequests) {
                return false;
            }
            timestamps.addLast(now);
            return true;
        }
    }

    /** Visible for tests to isolate rate limit buckets between test methods. */
    public void clear() {
        buckets.clear();
    }
}

package com.volunteerflow.infrastructure.ratelimit;

import java.time.Clock;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Bounded, process-local token-bucket fallback used only when Redis is unavailable during login.
 *
 * <p>All mutations share one monitor so a burst cannot consume past capacity. Entries retain
 * insertion order to make capacity eviction deterministic.
 */
public final class LocalLoginRateLimiter {

  private final Clock clock;
  private final int maxEntries;
  private final long cleanupIntervalMillis;
  private final Map<String, TokenBucket> buckets = new LinkedHashMap<>();
  private long nextCleanupMillis;

  public LocalLoginRateLimiter(Clock clock, RateLimitProperties.LocalLogin settings) {
    this.clock = clock;
    this.maxEntries = settings.maxEntries();
    this.cleanupIntervalMillis = settings.cleanupInterval().toMillis();
    this.nextCleanupMillis = safeAdd(clock.millis(), cleanupIntervalMillis);
  }

  public synchronized RateLimitDecision evaluate(
      String action, String subjectHash, RateLimitProperties.Policy policy) {
    requireText(action, "action");
    requireText(subjectHash, "subjectHash");
    long now = clock.millis();
    cleanupIfDue(now);

    int capacity = policy.effectiveCapacity();
    double refillRatePerMillis = policy.refillRatePerMillis();
    long expiresAt = safeAdd(now, policy.idleTtlMillis());
    String key = action + '\0' + subjectHash;
    TokenBucket existing = buckets.get(key);

    double tokens;
    if (existing == null || existing.expiresAtMillis() <= now) {
      if (existing != null) {
        buckets.remove(key);
      }
      makeRoom(now);
      tokens = capacity;
    } else {
      long elapsedMillis = Math.max(0L, now - existing.lastRefillMillis());
      tokens = Math.min(capacity, existing.tokens() + elapsedMillis * refillRatePerMillis);
    }

    if (tokens >= 1.0d) {
      buckets.put(key, new TokenBucket(tokens - 1.0d, now, expiresAt));
      return new RateLimitDecision(true, 0L);
    }

    double deficit = 1.0d - tokens;
    long retryAfterMillis = Math.max(1L, (long) Math.ceil(deficit / refillRatePerMillis));
    long retryAfterSeconds = Math.max(1L, (retryAfterMillis + 999L) / 1_000L);
    // Do not extend expiry on rejected requests so floods cannot pin exhausted buckets in memory.
    long updatedExpiresAt =
        existing != null && existing.expiresAtMillis() > now ? existing.expiresAtMillis() : expiresAt;
    buckets.put(key, new TokenBucket(tokens, now, updatedExpiresAt));
    return new RateLimitDecision(false, retryAfterSeconds);
  }

  synchronized int trackedSubjectCount() {
    return buckets.size();
  }

  private void cleanupIfDue(long now) {
    if (now < nextCleanupMillis) {
      return;
    }
    removeExpired(now);
    nextCleanupMillis = safeAdd(now, cleanupIntervalMillis);
  }

  private void makeRoom(long now) {
    if (buckets.size() < maxEntries) {
      return;
    }
    removeExpired(now);
    if (buckets.size() >= maxEntries) {
      Iterator<String> oldest = buckets.keySet().iterator();
      if (oldest.hasNext()) {
        oldest.next();
        oldest.remove();
      }
    }
  }

  private void removeExpired(long now) {
    buckets.values().removeIf(bucket -> bucket.expiresAtMillis() <= now);
  }

  private static long safeAdd(long left, long right) {
    try {
      return Math.addExact(left, right);
    } catch (ArithmeticException ignored) {
      return Long.MAX_VALUE;
    }
  }

  private static void requireText(String value, String name) {
    if (value == null || value.isBlank()) {
      throw new IllegalArgumentException(name + " must not be blank");
    }
  }

  private record TokenBucket(double tokens, long lastRefillMillis, long expiresAtMillis) {}
}

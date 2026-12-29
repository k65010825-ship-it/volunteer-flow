package com.volunteerflow.infrastructure.metrics;

import static org.assertj.core.api.Assertions.assertThat;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

class PerformanceMetricsTest {

  @Test
  void recordsLowCardinalityRateLimitCacheRegistrationAndOutboxMetrics() {
    SimpleMeterRegistry registry = new SimpleMeterRegistry();
    PerformanceMetrics metrics = new PerformanceMetrics(registry);

    metrics.recordRateLimit("registration", "subject", "allowed");
    metrics.recordRateLimit("registration-activity", "activity", "rejected");
    metrics.recordCache("activity_detail", "singleflight_wait");
    metrics.recordCache("registration_form", "hit");
    metrics.recordRegistration("CONFIRMED", TimeUnit.MILLISECONDS.toNanos(12));
    metrics.recordOutboxBatch(20, 18, TimeUnit.MILLISECONDS.toNanos(25));

    assertThat(
            registry
                .get("volunteerflow.ratelimit.requests")
                .tags("action", "registration", "tier", "subject", "result", "allowed")
                .counter()
                .count())
        .isEqualTo(1.0d);
    assertThat(
            registry
                .get("volunteerflow.ratelimit.requests")
                .tags("action", "registration-activity", "tier", "activity", "result", "rejected")
                .counter()
                .count())
        .isEqualTo(1.0d);
    assertThat(
            registry
                .get("volunteerflow.cache.requests")
                .tags("cache", "activity_detail", "result", "singleflight_wait")
                .counter()
                .count())
        .isEqualTo(1.0d);
    assertThat(
            registry
                .get("volunteerflow.registration.duration")
                .tag("outcome", "CONFIRMED")
                .timer()
                .count())
        .isEqualTo(1L);
    assertThat(registry.get("volunteerflow.outbox.relay.batch.size").summary().totalAmount())
        .isEqualTo(20.0d);
    assertThat(registry.get("volunteerflow.outbox.relay.batch.published").counter().count())
        .isEqualTo(18.0d);
  }
}

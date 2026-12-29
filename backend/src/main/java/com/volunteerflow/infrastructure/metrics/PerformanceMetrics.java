package com.volunteerflow.infrastructure.metrics;

import io.micrometer.core.instrument.DistributionSummary;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.util.concurrent.TimeUnit;
import org.springframework.stereotype.Component;

/** Low-cardinality performance and protection metrics exported to Micrometer/Prometheus. */
@Component
public class PerformanceMetrics {

  private final MeterRegistry registry;
  private final Timer outboxBatchDuration;
  private final DistributionSummary outboxBatchSize;

  public PerformanceMetrics(MeterRegistry registry) {
    this.registry = registry;
    this.outboxBatchDuration =
        Timer.builder("volunteerflow.outbox.relay.batch.duration")
            .description("Time taken to pipeline-publish and batch-update an outbox batch")
            .register(registry);
    this.outboxBatchSize =
        DistributionSummary.builder("volunteerflow.outbox.relay.batch.size")
            .description("Number of claimed outbox events processed per relay batch")
            .register(registry);
  }

  public static PerformanceMetrics noop() {
    return new PerformanceMetrics(new SimpleMeterRegistry());
  }

  public void recordRateLimit(String action, String tier, String result) {
    registry
        .counter(
            "volunteerflow.ratelimit.requests",
            "action",
            safeTag(action),
            "tier",
            safeTag(tier),
            "result",
            safeTag(result))
        .increment();
  }

  public void recordCache(String cache, String result) {
    registry
        .counter(
            "volunteerflow.cache.requests",
            "cache",
            safeTag(cache),
            "result",
            safeTag(result))
        .increment();
  }

  public void recordRegistration(String outcome, long durationNanos) {
    Timer.builder("volunteerflow.registration.duration")
        .description("End-to-end registration submission latency")
        .publishPercentileHistogram(true)
        .tag("outcome", safeTag(outcome))
        .register(registry)
        .record(Math.max(0L, durationNanos), TimeUnit.NANOSECONDS);
  }

  public void recordOutboxBatch(int claimedCount, int publishedCount, long durationNanos) {
    outboxBatchSize.record(Math.max(0, claimedCount));
    outboxBatchDuration.record(Math.max(0L, durationNanos), TimeUnit.NANOSECONDS);
    if (publishedCount > 0) {
      registry.counter("volunteerflow.outbox.relay.batch.published").increment(publishedCount);
    }
  }

  private static String safeTag(String value) {
    return value == null || value.isBlank() ? "unknown" : value;
  }
}

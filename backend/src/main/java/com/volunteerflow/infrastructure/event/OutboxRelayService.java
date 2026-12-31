package com.volunteerflow.infrastructure.event;

import com.volunteerflow.infrastructure.metrics.PerformanceMetrics;
import java.time.Clock;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

@Service
@Profile("!test")
public class OutboxRelayService {
  private static final Logger log = LoggerFactory.getLogger(OutboxRelayService.class);
  private static final long ORDER_STEP_NANOS = 1_000L; // 1 microsecond, matching DATETIME(6).

  private final OutboxClaimService claims;
  private final OutboxStateService states;
  private final KafkaEventGateway gateway;
  private final DomainEventCodec codec;
  private final EventTopicRouter topics;
  private final KafkaEventProperties properties;
  private final Clock clock;
  private final EventPipelineMetrics metrics;
  private final PerformanceMetrics performanceMetrics;

  public OutboxRelayService(
      OutboxClaimService claims,
      OutboxStateService states,
      KafkaEventGateway gateway,
      DomainEventCodec codec,
      EventTopicRouter topics,
      KafkaEventProperties properties,
      Clock clock,
      EventPipelineMetrics metrics) {
    this(
        claims,
        states,
        gateway,
        codec,
        topics,
        properties,
        clock,
        metrics,
        PerformanceMetrics.noop());
  }

  @Autowired
  public OutboxRelayService(
      OutboxClaimService claims,
      OutboxStateService states,
      KafkaEventGateway gateway,
      DomainEventCodec codec,
      EventTopicRouter topics,
      KafkaEventProperties properties,
      Clock clock,
      EventPipelineMetrics metrics,
      ObjectProvider<PerformanceMetrics> performanceMetricsProvider) {
    this(
        claims,
        states,
        gateway,
        codec,
        topics,
        properties,
        clock,
        metrics,
        performanceMetricsProvider.getIfAvailable(PerformanceMetrics::noop));
  }

  OutboxRelayService(
      OutboxClaimService claims,
      OutboxStateService states,
      KafkaEventGateway gateway,
      DomainEventCodec codec,
      EventTopicRouter topics,
      KafkaEventProperties properties,
      Clock clock,
      EventPipelineMetrics metrics,
      PerformanceMetrics performanceMetrics) {
    this.claims = claims;
    this.states = states;
    this.gateway = gateway;
    this.codec = codec;
    this.topics = topics;
    this.properties = properties;
    this.clock = clock;
    this.metrics = metrics;
    this.performanceMetrics =
        performanceMetrics == null ? PerformanceMetrics.noop() : performanceMetrics;
  }

  @Transactional(propagation = Propagation.NEVER)
  public int publishBatch(String workerId) {
    return publishBatchDetailed(workerId).published();
  }

  @Transactional(propagation = Propagation.NEVER)
  public BatchResult publishBatchDetailed(String workerId) {
    long startNanos = System.nanoTime();
    List<OutboxEvent> claimed = claims.claimBatch(workerId);
    if (claimed.isEmpty()) {
      return new BatchResult(0, 0);
    }

    // Group valid rows by messageKey so distinct keys pipeline concurrently while same-key events
    // strictly preserve causal order across waves.
    Map<String, Deque<OutboxEvent>> queuesByKey = new LinkedHashMap<>();
    for (OutboxEvent row : claimed) {
      // A batch can outlive its lease; leave expired rows reclaimable.
      if (!row.getLockedUntil().isAfter(LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC))) {
        continue;
      }
      try {
        validateStoredEvent(row);
      } catch (IllegalArgumentException invalid) {
        states.markDead(row, workerId);
        continue;
      }
      queuesByKey.computeIfAbsent(row.getMessageKey(), k -> new ArrayDeque<>()).addLast(row);
    }

    List<OutboxEventMapper.PublishedReceipt> succeeded = new ArrayList<>(claimed.size());
    Map<String, LocalDateTime> blockedKeyNextRetryAt = new HashMap<>();
    long deadlineNanos = System.nanoTime() + properties.getSendTimeout().toNanos();
    boolean interruptedWhileWaiting = false;

    while (!queuesByKey.isEmpty() && !interruptedWhileWaiting) {
      List<InFlight> wave = new ArrayList<>(queuesByKey.size());
      var iterator = queuesByKey.entrySet().iterator();
      while (iterator.hasNext()) {
        var entry = iterator.next();
        String key = entry.getKey();
        Deque<OutboxEvent> queue = entry.getValue();
        LocalDateTime nextDeferredRetryAt = blockedKeyNextRetryAt.get(key);
        if (nextDeferredRetryAt != null) {
          // Keep monotonic next_retry_at ordering so independent jitter can never reorder E2 before E1.
          while (!queue.isEmpty()) {
            OutboxEvent deferred = queue.pollFirst();
            safeMarkDeferredRetryAt(deferred, workerId, nextDeferredRetryAt);
            nextDeferredRetryAt = nextDeferredRetryAt.plusNanos(ORDER_STEP_NANOS);
          }
          blockedKeyNextRetryAt.put(key, nextDeferredRetryAt);
          iterator.remove();
          continue;
        }
        OutboxEvent row = queue.pollFirst();
        if (queue.isEmpty()) {
          iterator.remove();
        }
        if (row == null) {
          continue;
        }
        try {
          CompletableFuture<KafkaPublishReceipt> future =
              gateway.publish(row.getTopic(), row.getMessageKey(), row.getPayloadJson());
          wave.add(new InFlight(row, future));
        } catch (Exception dispatchFailure) {
          metrics.publishFailed();
          LocalDateTime retryAt = states.computeNextRetryAt(row);
          safeMarkRetryAt(row, workerId, retryAt);
          blockedKeyNextRetryAt.put(key, retryAt.plusNanos(ORDER_STEP_NANOS));
          log.warn(
              "Outbox publish failed; eventId={} topic={} category=BROKER_PUBLISH_FAILED",
              row.getEventId(),
              row.getTopic());
        }
      }

      for (InFlight item : wave) {
        long remainingNanos = Math.max(0L, deadlineNanos - System.nanoTime());
        try {
          KafkaPublishReceipt receipt = item.future().get(remainingNanos, TimeUnit.NANOSECONDS);
          succeeded.add(
              new OutboxEventMapper.PublishedReceipt(
                  item.row().getId(), receipt.partition(), receipt.offset()));
        } catch (InterruptedException interrupted) {
          Thread.currentThread().interrupt();
          // Unknown send outcome for uncollected futures: lease expiry recovers remaining rows.
          interruptedWhileWaiting = true;
          break;
        } catch (Exception brokerFailure) {
          metrics.publishFailed();
          LocalDateTime retryAt = states.computeNextRetryAt(item.row());
          safeMarkRetryAt(item.row(), workerId, retryAt);
          blockedKeyNextRetryAt.put(
              item.row().getMessageKey(), retryAt.plusNanos(ORDER_STEP_NANOS));
          log.warn(
              "Outbox publish failed; eventId={} topic={} category=BROKER_PUBLISH_FAILED",
              item.row().getEventId(),
              item.row().getTopic());
        }
      }
    }

    // Batch-persist acknowledged sends outside broker-failure catch so DB failures never mark RETRY.
    int published = 0;
    if (!succeeded.isEmpty()) {
      try {
        published = states.markPublishedBatch(succeeded, workerId);
        for (int i = 0; i < published; i++) {
          metrics.publishSucceeded();
        }
      } catch (RuntimeException stateFailure) {
        log.warn(
            "Outbox batch state update failed; count={} category=STATE_UPDATE_FAILED",
            succeeded.size());
      }
    }
    performanceMetrics.recordOutboxBatch(claimed.size(), published, System.nanoTime() - startNanos);
    return new BatchResult(claimed.size(), published);
  }

  private void safeMarkRetryAt(OutboxEvent row, String workerId, LocalDateTime nextRetryAt) {
    try {
      states.markRetryAt(row, workerId, nextRetryAt);
    } catch (RuntimeException stateFailure) {
      log.warn("Outbox state update failed; rowId={} category=STATE_UPDATE_FAILED", row.getId());
    }
  }

  private void safeMarkDeferredRetryAt(
      OutboxEvent row, String workerId, LocalDateTime nextRetryAt) {
    try {
      states.markDeferredRetryAt(row, workerId, nextRetryAt);
    } catch (RuntimeException stateFailure) {
      log.warn("Outbox state update failed; rowId={} category=STATE_UPDATE_FAILED", row.getId());
    }
  }

  public record BatchResult(int claimed, int published) {}

  private record InFlight(OutboxEvent row, CompletableFuture<KafkaPublishReceipt> future) {}

  private void validateStoredEvent(OutboxEvent row) {
    DomainEventEnvelope event = codec.decode(row.getPayloadJson());
    if (!Objects.equals(row.getEventId(), event.eventId().toString())
        || !Objects.equals(row.getEventType(), event.eventType())
        || !Objects.equals(row.getOrganizationId(), event.organizationId())
        || !Objects.equals(row.getAggregateType(), event.aggregateType())
        || !Objects.equals(row.getAggregateId(), event.aggregateId())
        || !Objects.equals(row.getTopic(), topics.topicFor(event.eventType()))
        || !Objects.equals(
            row.getMessageKey(), topics.messageKey(event.organizationId(), event.activityId()))) {
      throw new IllegalArgumentException("Stored event metadata/routing mismatch");
    }
  }
}

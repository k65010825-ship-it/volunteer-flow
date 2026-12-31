package com.volunteerflow.infrastructure.event;

import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Profile;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
@Profile("!test")
@ConditionalOnProperty(
    name = "volunteerflow.maintenance.enabled",
    havingValue = "true",
    matchIfMissing = true)
public class OutboxRelayJob {
  private static final Logger log = LoggerFactory.getLogger(OutboxRelayJob.class);
  private static final int MAX_DRAIN_BATCHES = 10;

  private final OutboxRelayService relay;
  private final int batchSize;

  public OutboxRelayJob(OutboxRelayService relay) {
    this(relay, 100);
  }

  @Autowired
  public OutboxRelayJob(OutboxRelayService relay, KafkaEventProperties properties) {
    this(relay, properties.getBatchSize());
  }

  OutboxRelayJob(OutboxRelayService relay, int batchSize) {
    this.relay = relay;
    this.batchSize = Math.max(1, batchSize);
  }

  @Scheduled(
      fixedDelayString = "${volunteerflow.events.poll-interval:1s}",
      scheduler = "outboxRelayScheduler")
  public int publishBatch() {
    int total = 0;
    try {
      for (int batch = 0; batch < MAX_DRAIN_BATCHES; batch++) {
        // Fresh owner on every claim prevents same-process ABA after lease recovery.
        OutboxRelayService.BatchResult result =
            relay.publishBatchDetailed(UUID.randomUUID().toString());
        total += result.published();
        if (result.claimed() < batchSize || result.published() == 0) {
          break;
        }
      }
      return total;
    } catch (RuntimeException failure) {
      log.warn("Outbox scan failed category=CLAIM_FAILED");
      return total;
    }
  }
}

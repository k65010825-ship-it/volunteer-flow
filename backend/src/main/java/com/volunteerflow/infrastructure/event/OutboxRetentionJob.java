package com.volunteerflow.infrastructure.event;

import java.time.Clock;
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
public class OutboxRetentionJob {
  private static final Logger log = LoggerFactory.getLogger(OutboxRetentionJob.class);
  private static final int MAX_PURGE_BATCHES = 50;

  private final OutboxRetentionService retention;
  private final int retentionBatchSize;

  @Autowired
  public OutboxRetentionJob(OutboxRetentionService retention, KafkaEventProperties properties) {
    this.retention = retention;
    this.retentionBatchSize = Math.max(1, properties.getRetentionBatchSize());
  }

  public OutboxRetentionJob(OutboxRetentionService retention) {
    this(retention, 100);
  }

  public OutboxRetentionJob(
      OutboxEventMapper outbox, KafkaEventProperties properties, Clock clock) {
    this(new OutboxRetentionService(outbox, properties, clock), properties);
  }

  OutboxRetentionJob(OutboxRetentionService retention, int retentionBatchSize) {
    this.retention = retention;
    this.retentionBatchSize = Math.max(1, retentionBatchSize);
  }

  @Scheduled(
      fixedDelayString = "${volunteerflow.events.retention-interval:1h}",
      scheduler = "taskScheduler")
  public int purgeBatch() {
    int total = 0;
    try {
      for (int batch = 0; batch < MAX_PURGE_BATCHES; batch++) {
        int deleted = retention.purgeBatch();
        total += deleted;
        if (deleted < retentionBatchSize) {
          break;
        }
      }
      return total;
    } catch (RuntimeException failure) {
      // Do not let Spring's default scheduler error handler log raw DB messages or stack traces.
      log.warn("Outbox retention failed category=RETENTION_FAILED");
      return total;
    }
  }
}

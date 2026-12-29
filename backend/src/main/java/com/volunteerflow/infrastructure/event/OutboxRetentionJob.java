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
  private final OutboxRetentionService retention;

  @Autowired
  public OutboxRetentionJob(OutboxRetentionService retention) {
    this.retention = retention;
  }

  public OutboxRetentionJob(
      OutboxEventMapper outbox, KafkaEventProperties properties, Clock clock) {
    this(new OutboxRetentionService(outbox, properties, clock));
  }

  @Scheduled(
      fixedDelayString = "${volunteerflow.events.retention-interval:1h}",
      scheduler = "taskScheduler")
  public int purgeBatch() {
    try {
      return retention.purgeBatch();
    } catch (RuntimeException failure) {
      // Do not let Spring's default scheduler error handler log raw DB messages or stack traces.
      log.warn("Outbox retention failed category=RETENTION_FAILED");
      return 0;
    }
  }
}

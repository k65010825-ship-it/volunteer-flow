package com.volunteerflow.infrastructure.event;

import java.time.Clock;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

/** Short transaction wrapping SKIP LOCKED selection and deletion for multi-instance safety. */
@Service
@Profile("!test")
public class OutboxRetentionService {
  private final OutboxEventMapper outbox;
  private final KafkaEventProperties properties;
  private final Clock clock;

  public OutboxRetentionService(
      OutboxEventMapper outbox, KafkaEventProperties properties, Clock clock) {
    this.outbox = outbox;
    this.properties = properties;
    this.clock = clock;
  }

  @Transactional(isolation = Isolation.READ_COMMITTED)
  public int purgeBatch() {
    LocalDateTime cutoff =
        LocalDateTime.ofInstant(clock.instant().minus(properties.getRetention()), ZoneOffset.UTC);
    List<Long> ids =
        outbox.selectPublishedIdsBefore(cutoff, null, null, properties.getRetentionBatchSize());
    return ids.isEmpty() ? 0 : outbox.deletePublishedByIds(ids);
  }
}

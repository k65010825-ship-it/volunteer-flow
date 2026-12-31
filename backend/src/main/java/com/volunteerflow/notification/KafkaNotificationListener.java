package com.volunteerflow.notification;

import com.volunteerflow.infrastructure.event.DomainEventCodec;
import com.volunteerflow.infrastructure.event.DomainEventEnvelope;
import com.volunteerflow.infrastructure.event.EventPipelineMetrics;
import java.sql.SQLException;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Profile;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Component;

@Component
@Profile("!test")
public class KafkaNotificationListener {
  private static final Logger log = LoggerFactory.getLogger(KafkaNotificationListener.class);

  private final DomainEventCodec codec;
  private final NotificationEventHandler handler;
  private final EventPipelineMetrics metrics;

  public KafkaNotificationListener(
      DomainEventCodec codec, NotificationEventHandler handler, EventPipelineMetrics metrics) {
    this.codec = codec;
    this.handler = handler;
    this.metrics = metrics;
  }

  @KafkaListener(
      id = "notification-events",
      containerFactory = "notificationKafkaListenerContainerFactory",
      groupId = "${volunteerflow.events.consumer-group:volunteerflow-notification-v1}",
      autoStartup = "${volunteerflow.events.consumer-auto-startup:true}",
      topics = {
        "${volunteerflow.events.topics.activity:volunteerflow.activity-events.v1}",
        "${volunteerflow.events.topics.registration:volunteerflow.registration-events.v1}"
      })
  public void onMessage(ConsumerRecord<String, String> record) {
    DomainEventEnvelope event;
    try {
      event = codec.decode(record.value());
    } catch (RuntimeException failure) {
      log.warn(
          "Notification event decode failed; topic={} partition={} offset={} exceptionType={} category=INVALID_EVENT_CONTRACT",
          record.topic(),
          record.partition(),
          record.offset(),
          failure.getClass().getSimpleName());
      throw new NonRetryableProcessingFailure("INVALID_EVENT_CONTRACT");
    }
    try {
      var result = handler.handle(event);
      metrics.consumed(result == NotificationEventHandler.ProcessingResult.DUPLICATE);
    } catch (IllegalArgumentException invalidContract) {
      log.warn(
          "Notification event contract invalid; eventId={} eventType={} topic={} partition={} offset={} category=INVALID_EVENT_CONTRACT",
          event.eventId(),
          event.eventType(),
          record.topic(),
          record.partition(),
          record.offset());
      throw new NonRetryableProcessingFailure("INVALID_EVENT_CONTRACT");
    } catch (RuntimeException failure) {
      SQLException sql = findSqlException(failure);
      if (sql != null) {
        log.warn(
            "Notification handling failed; eventId={} eventType={} topic={} partition={} offset={} exceptionType={} sqlState={} errorCode={} category=NOTIFICATION_PROCESSING_FAILED",
            event.eventId(),
            event.eventType(),
            record.topic(),
            record.partition(),
            record.offset(),
            failure.getClass().getSimpleName(),
            sql.getSQLState(),
            sql.getErrorCode());
      } else {
        log.warn(
            "Notification handling failed; eventId={} eventType={} topic={} partition={} offset={} exceptionType={} category=NOTIFICATION_PROCESSING_FAILED",
            event.eventId(),
            event.eventType(),
            record.topic(),
            record.partition(),
            record.offset(),
            failure.getClass().getSimpleName());
      }
      // SQL exceptions may contain credentials or payloads. Never let raw messages reach Kafka logging.
      throw new ProcessingFailure("NOTIFICATION_PROCESSING_FAILED");
    }
    // RECORD mode acknowledges only after this call (and the handler's transaction) returns.
  }

  private static SQLException findSqlException(Throwable failure) {
    for (Throwable current = failure; current != null; current = current.getCause()) {
      if (current instanceof SQLException sql) {
        return sql;
      }
    }
    return null;
  }

  /** Safe, stackless boundary: no raw exception/cause can enter framework logs or headers. */
  static class ProcessingFailure extends RuntimeException {
    ProcessingFailure(String category) {
      super(category, null, false, false);
    }
  }

  /** Permanent contract failure routed immediately to DLT without consuming partition backoff. */
  static final class NonRetryableProcessingFailure extends ProcessingFailure {
    NonRetryableProcessingFailure(String category) {
      super(category);
    }
  }
}

package com.volunteerflow.infrastructure.event;

import static org.assertj.core.api.Assertions.*;

import com.fasterxml.jackson.databind.json.JsonMapper;
import java.time.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.support.TransactionSynchronizationManager;

class OutboxRelayServiceTest {
  private final RelayFixture f = new RelayFixture();

  private OutboxRelayService relay(KafkaEventGateway gateway) {
    return f.advised(new OutboxRelayService(f.claims(), new OutboxStateService(f.mapper, f.clock, f.properties),
        gateway, new DomainEventCodec(JsonMapper.builder().findAndAddModules().build()),
        new EventTopicRouter("volunteerflow.activity-events.v1", "volunteerflow.registration-events.v1"),
        f.properties, f.clock, new EventPipelineTestMetrics().metrics));
  }

  @Test
  void publishesOutsideTheClaimTransaction() {
    f.row(1, "PENDING");
    assertThat(relay((topic, key, json) -> {
      assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
      assertThat(f.transactions.commits).isEqualTo(1);
      assertThat(topic).isEqualTo("volunteerflow.registration-events.v1"); assertThat(key).isEqualTo("1001:3001");
      assertThat(json).isEqualTo(f.rows.get(1L).getPayloadJson());
      return CompletableFuture.completedFuture(new KafkaPublishReceipt(3, 42));
    }).publishBatch("worker")).isEqualTo(1);
  }

  @Test
  void recordsPartitionAndOffsetForTheCurrentOwner() {
    OutboxEvent row = f.row(1, "PENDING");
    assertThat(relay(success()).publishBatch("worker")).isEqualTo(1);
    assertThat(row.getStatus()).isEqualTo("PUBLISHED");
    assertThat(row.getPublishedPartition()).isEqualTo(3); assertThat(row.getPublishedOffset()).isEqualTo(42);
    assertThat(row.getPublishedAt()).isEqualTo(f.now()); assertThat(row.getLockedBy()).isNull();
  }

  @Test
  void publishSuccessWithStateUpdateFailureLeavesRowReclaimable() {
    OutboxEvent row = f.row(1, "PENDING"); f.failPublished = true;
    assertThat(relay(success()).publishBatch("worker")).isZero();
    assertThat(row.getStatus()).isEqualTo("PROCESSING"); assertThat(row.getRetryCount()).isZero();
    assertThat(row.getLockedUntil()).isEqualTo(f.now().plusSeconds(60));
    Clock later = Clock.offset(f.clock, Duration.ofSeconds(61));
    OutboxClaimService recovery = f.advised(new OutboxClaimService(f.mapper, f.properties, later));
    assertThat(recovery.claimBatch("recovery")).extracting(OutboxEvent::getId).containsExactly(1L);
    assertThat(row.getLockedBy()).isEqualTo("recovery");
  }

  @Test
  void retriesBrokerFailuresWithoutMarkingDead() {
    OutboxEvent row = f.row(1, "PENDING"); row.setRetryCount(1000);
    assertThat(relay((t, k, j) -> CompletableFuture.failedFuture(new IllegalArgumentException("password=secret payload contact")))
        .publishBatch("worker")).isZero();
    assertThat(row.getStatus()).isEqualTo("RETRY"); assertThat(row.getRetryCount()).isEqualTo(1001);
    assertThat(row.getNextRetryAt()).isBetween(f.now().plusSeconds(240), f.now().plusSeconds(300));
    assertThat(row.getLastError()).isEqualTo("BROKER_PUBLISH_FAILED");
  }

  @Test
  void marksPermanentContractFailureDead() {
    for (String invalid : new String[]{"not-json", f.row(9, "PENDING").getPayloadJson().replace(".v1", ".v2")}) {
      f.rows.clear(); OutboxEvent row = f.row(1, "PENDING"); row.setPayloadJson(invalid);
      assertThat(relay((t, k, j) -> { throw new AssertionError("Invalid contract reached Kafka"); }).publishBatch("worker")).isZero();
      assertThat(row.getStatus()).isEqualTo("DEAD"); assertThat(row.getLastError()).isEqualTo("INVALID_EVENT_CONTRACT");
    }
  }

  @Test
  void rejectsMismatchedStoredRoutingBeforeBrokerIo() {
    OutboxEvent row = f.row(1, "PENDING"); row.setMessageKey("wrong-key");
    relay((t, k, j) -> { throw new AssertionError("Invalid routing reached Kafka"); }).publishBatch("worker");
    assertThat(row.getStatus()).isEqualTo("DEAD");
  }

  @Test
  void timesOutUnacknowledgedSendAndContinuesTheBatch() {
    f.properties.setSendTimeout(Duration.ofMillis(5)); f.row(1, "PENDING", 3001L); f.row(2, "PENDING", 3002L);
    AtomicInteger calls = new AtomicInteger();
    assertThat(relay((t, k, j) -> calls.incrementAndGet() == 1 ? new CompletableFuture<>()
        : CompletableFuture.completedFuture(new KafkaPublishReceipt(3, 42))).publishBatch("worker")).isEqualTo(1);
    assertThat(f.rows.get(1L).getStatus()).isEqualTo("RETRY"); assertThat(f.rows.get(2L).getStatus()).isEqualTo("PUBLISHED");
  }

  @Test
  void retryDelayHasBoundedJitterAtInitialAndMaximumAttempts() {
    OutboxStateService states = new OutboxStateService(f.mapper, f.clock, f.properties);
    for (int attempt : new int[]{0, 1, 5, 1000}) {
      OutboxEvent row = f.row(1, "PROCESSING"); row.setLockedBy("worker"); row.setRetryCount(attempt);
      assertThat(states.markRetry(row, "worker")).isTrue();
      long cap = switch (attempt) { case 0 -> 5; case 1 -> 10; case 5 -> 160; default -> 300; };
      assertThat(Duration.between(f.now(), row.getNextRetryAt()).toMillis()).isBetween(cap * 800, cap * 1000);
    }
  }

  @Test
  void pipelinesAllClaimedSendsBeforeAwaitingAndUpdatesDatabaseInSingleBatch() {
    f.row(1, "PENDING", 3001L);
    f.row(2, "PENDING", 3002L);
    f.row(3, "PENDING", 3003L);
    AtomicInteger dispatched = new AtomicInteger();
    CompletableFuture<KafkaPublishReceipt> f1 = new CompletableFuture<>();
    CompletableFuture<KafkaPublishReceipt> f2 = new CompletableFuture<>();
    CompletableFuture<KafkaPublishReceipt> f3 = new CompletableFuture<>();
    java.util.List<CompletableFuture<KafkaPublishReceipt>> futures = java.util.List.of(f1, f2, f3);
    KafkaEventGateway pipelinedGateway = (topic, key, json) -> {
      int idx = dispatched.getAndIncrement();
      if (idx == 2) {
        // Complete all futures only once the third dispatch happens, proving non-blocking pipelining.
        f1.complete(new KafkaPublishReceipt(0, 11));
        f2.complete(new KafkaPublishReceipt(1, 22));
        f3.complete(new KafkaPublishReceipt(2, 33));
      }
      return futures.get(idx);
    };

    OutboxStateService spyStates = org.mockito.Mockito.spy(new OutboxStateService(f.mapper, f.clock, f.properties));
    OutboxRelayService relay = f.advised(new OutboxRelayService(f.claims(), spyStates, pipelinedGateway,
        new DomainEventCodec(JsonMapper.builder().findAndAddModules().build()),
        new EventTopicRouter("volunteerflow.activity-events.v1", "volunteerflow.registration-events.v1"),
        f.properties, f.clock, new EventPipelineTestMetrics().metrics));

    assertThat(relay.publishBatch("worker")).isEqualTo(3);
    assertThat(dispatched.get()).isEqualTo(3);
    org.mockito.Mockito.verify(spyStates, org.mockito.Mockito.times(1))
        .markPublishedBatch(org.mockito.ArgumentMatchers.argThat(list -> list.size() == 3), org.mockito.ArgumentMatchers.eq("worker"));
    org.mockito.Mockito.verify(spyStates, org.mockito.Mockito.never())
        .markPublished(org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any());
    assertThat(f.rows.get(1L).getPublishedOffset()).isEqualTo(11);
    assertThat(f.rows.get(2L).getPublishedOffset()).isEqualTo(22);
    assertThat(f.rows.get(3L).getPublishedOffset()).isEqualTo(33);
  }

  @Test
  void mixedBatchMarksInvalidDeadFailedRetryAndSucceededPublishedInOneBatch() {
    f.properties.setSendTimeout(Duration.ofMillis(20));
    OutboxEvent valid1 = f.row(1, "PENDING", 3001L);
    OutboxEvent invalid = f.row(2, "PENDING", 3002L);
    invalid.setPayloadJson("not-json");
    OutboxEvent timedOut = f.row(3, "PENDING", 3003L);
    OutboxEvent valid2 = f.row(4, "PENDING", 3004L);
    AtomicInteger calls = new AtomicInteger();

    int published = relay((t, k, j) -> {
      int n = calls.incrementAndGet();
      return n == 2 ? new CompletableFuture<>() : CompletableFuture.completedFuture(new KafkaPublishReceipt(0, 100L + n));
    }).publishBatch("worker");

    assertThat(published).isEqualTo(2);
    assertThat(valid1.getStatus()).isEqualTo("PUBLISHED");
    assertThat(invalid.getStatus()).isEqualTo("DEAD");
    assertThat(timedOut.getStatus()).isEqualTo("RETRY");
    assertThat(valid2.getStatus()).isEqualTo("PUBLISHED");
  }

  @Test
  void sameMessageKeyPreservesOrderWhenFirstEventFails() {
    f.properties.setSendTimeout(Duration.ofMillis(20));
    OutboxEvent first = f.row(1, "PENDING");
    OutboxEvent second = f.row(2, "PENDING");
    OutboxEvent third = f.row(3, "PENDING");
    AtomicInteger calls = new AtomicInteger();

    int published = relay((t, k, j) -> {
      calls.incrementAndGet();
      return CompletableFuture.failedFuture(new IllegalStateException("broker down"));
    }).publishBatch("worker");

    assertThat(published).isZero();
    assertThat(calls.get()).isEqualTo(1);
    assertThat(first.getStatus()).isEqualTo("RETRY");
    assertThat(second.getStatus()).isEqualTo("RETRY");
    assertThat(third.getStatus()).isEqualTo("RETRY");
    assertThat(first.getRetryCount()).isEqualTo(1);
    assertThat(second.getRetryCount()).isZero();
    assertThat(third.getRetryCount()).isZero();
    assertThat(first.getNextRetryAt()).isBefore(second.getNextRetryAt());
    assertThat(second.getNextRetryAt()).isBefore(third.getNextRetryAt());
  }

  @Test
  void relayJobDrainsFullClaimedBatchEvenWithDeadRowAndStopsOnZeroPublished() {
    OutboxRelayService mockRelay = org.mockito.Mockito.mock(OutboxRelayService.class);
    org.mockito.Mockito.when(mockRelay.publishBatchDetailed(org.mockito.ArgumentMatchers.anyString()))
        .thenReturn(
            new OutboxRelayService.BatchResult(10, 9),
            new OutboxRelayService.BatchResult(10, 0),
            new OutboxRelayService.BatchResult(10, 10));
    OutboxRelayJob job = new OutboxRelayJob(mockRelay, 10);
    assertThat(job.publishBatch()).isEqualTo(9);
    org.mockito.Mockito.verify(mockRelay, org.mockito.Mockito.times(2))
        .publishBatchDetailed(org.mockito.ArgumentMatchers.anyString());
  }

  private KafkaEventGateway success() { return (t, k, j) -> CompletableFuture.completedFuture(new KafkaPublishReceipt(3, 42)); }
}

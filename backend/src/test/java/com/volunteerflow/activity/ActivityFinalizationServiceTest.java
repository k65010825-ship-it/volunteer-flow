package com.volunteerflow.activity;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.volunteerflow.activity.ActivityMapper.DueActivityId;
import com.volunteerflow.audit.AuditLog;
import com.volunteerflow.audit.AuditLogMapper;
import com.volunteerflow.audit.AuditService;
import java.time.*;
import java.util.*;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.AnnotationTransactionAttributeSource;
import org.springframework.transaction.interceptor.TransactionInterceptor;
import org.springframework.transaction.support.*;

class ActivityFinalizationServiceTest {
  private final ActivityMapper activities = mock(ActivityMapper.class);
  private final ActivityDetailCacheInvalidator cacheInvalidator =
      mock(ActivityDetailCacheInvalidator.class);
  private final AuditLogMapper logs = mock(AuditLogMapper.class);
  private final List<AuditLog> storedAudits = new ArrayList<>();
  private final LocalDateTime now = LocalDateTime.of(2026, 10, 10, 12, 0);
  private final Activity activity = new Activity();
  private ActivityFinalizationService service;

  @BeforeEach
  void setup() {
    activity.setId(11L);
    activity.setOrganizationId(7L);
    activity.setStatus("PUBLISHED");
    activity.setActivityEndAt(now);
    service =
        new ActivityFinalizationService(
            activities, new AuditService(logs, new ObjectMapper()), cacheInvalidator);
  }

  @Test
  void losingClaimPerformsNoReadOrAuditWork() {
    assertThat(service.finalizeOne(11L, now)).isFalse();
    verify(activities).claimFinished(11L, now);
    verifyNoMoreInteractions(activities);
    verifyNoInteractions(logs);
  }

  @ParameterizedTest
  @ValueSource(ints = {-1, 2})
  void impossibleClaimCountAborts(int rows) {
    when(activities.claimFinished(11L, now)).thenReturn(rows);
    assertThatThrownBy(() -> service.finalizeOne(11L, now))
        .isInstanceOf(OptimisticLockingFailureException.class);
    verifyNoInteractions(logs);
  }

  @Test
  void successfulClaimWritesCheckedAuditAndEvictsCache() {
    arrangePersistence();
    assertThat(proxied(new ModelTransactions()).finalizeOne(11L, now)).isTrue();
    assertThat(activity.getStatus()).isEqualTo("FINISHED");
    assertThat(storedAudits)
        .singleElement()
        .satisfies(
            log -> {
              assertThat(log.getAction()).isEqualTo("activity.finished");
              assertThat(log.getOrganizationId()).isEqualTo(7L);
              assertThat(log.getActorUserId()).isNull();
              assertThat(log.getResourceId()).isEqualTo(11L);
              assertThat(log.getBeforeJson()).contains("PUBLISHED");
              assertThat(log.getAfterJson()).contains("FINISHED");
            });
    var order = inOrder(activities, logs);
    order.verify(activities).claimFinished(11L, now);
    order.verify(activities).selectByIdForUpdate(11L);
    order.verify(logs).insert(any(AuditLog.class));
    verify(cacheInvalidator).evictAfterCommit(11L);
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void auditExceptionOrZeroInsertRollsBackClaimAndRetryCanWin(boolean zeroRows) {
    arrangePersistence();
    ModelTransactions tx = new ModelTransactions();
    ActivityFinalizationService proxy = proxied(tx);
    if (zeroRows) when(logs.insert(any(AuditLog.class))).thenReturn(0);
    else
      when(logs.insert(any(AuditLog.class)))
          .thenThrow(new IllegalStateException("audit unavailable"));
    assertThatThrownBy(() -> proxy.finalizeOne(11L, now)).isInstanceOf(RuntimeException.class);
    assertThat(activity.getStatus()).isEqualTo("PUBLISHED");
    assertThat(storedAudits).isEmpty();
    assertThat(tx.rollbacks).isEqualTo(1);
    when(logs.insert(any(AuditLog.class)))
        .thenAnswer(
            call -> {
              storedAudits.add(call.getArgument(0));
              return 1;
            });
    assertThat(proxy.finalizeOne(11L, now)).isTrue();
    assertThat(activity.getStatus()).isEqualTo("FINISHED");
    assertThat(tx.commits).isEqualTo(1);
    assertThat(storedAudits).hasSize(1);
    assertThat(proxy.finalizeOne(11L, now)).isFalse();
    assertThat(storedAudits).hasSize(1);
  }

  @Test
  void missingActivityAfterClaimAbortsWithoutAudit() {
    when(activities.claimFinished(11L, now)).thenReturn(1);
    assertThatThrownBy(() -> service.finalizeOne(11L, now))
        .isInstanceOf(OptimisticLockingFailureException.class);
    verifyNoInteractions(logs);
  }

  @Test
  void jobCallsSeparateRequiresNewProxyPerActivityAndSuspendsAmbientTransaction() {
    arrangePersistence();
    ModelTransactions tx = new ModelTransactions();
    var proxy = proxied(tx);
    var properties = new ActivityFinalizationProperties();
    properties.setBatchSize(2);
    properties.setMaxBatchesPerRun(1);
    when(activities.selectDueIds(now, null, null, 2))
        .thenReturn(List.of(new DueActivityId(11L, now), new DueActivityId(12L, now)));
    when(activities.claimFinished(12L, now))
        .thenAnswer(
            call -> {
              assertThat(tx.current.get().id).isEqualTo(3);
              assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isTrue();
              return 0;
            });
    var job =
        new ActivityFinalizationJob(
            activities, proxy, properties, Clock.fixed(now.toInstant(ZoneOffset.UTC), ZoneOffset.UTC));
    new TransactionTemplate(tx)
        .executeWithoutResult(
            status -> {
              assertThat(tx.current.get().id).isEqualTo(1);
              assertThat(job.finalizeBatch()).isEqualTo(1);
              assertThat(tx.current.get().id).isEqualTo(1);
            });
    assertThat(tx.propagations)
        .containsExactly(
            TransactionDefinition.PROPAGATION_REQUIRED,
            TransactionDefinition.PROPAGATION_REQUIRES_NEW,
            TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    assertThat(tx.suspensions).isEqualTo(2);
    assertThat(tx.commits).isEqualTo(3);
    assertThat(tx.current.get()).isNull();
  }

  private void arrangePersistence() {
    when(activities.claimFinished(11L, now))
        .thenAnswer(
            call -> {
              assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isTrue();
              if (!"PUBLISHED".equals(activity.getStatus())) return 0;
              activity.setStatus("FINISHED");
              return 1;
            });
    when(activities.selectByIdForUpdate(11L)).thenReturn(activity);
    when(logs.insert(any(AuditLog.class)))
        .thenAnswer(
            call -> {
              storedAudits.add(call.getArgument(0));
              return 1;
            });
  }

  private ActivityFinalizationService proxied(ModelTransactions tx) {
    ProxyFactory factory = new ProxyFactory(service);
    factory.addAdvice(new TransactionInterceptor(tx, new AnnotationTransactionAttributeSource()));
    return (ActivityFinalizationService) factory.getProxy();
  }

  private final class ModelTransactions extends AbstractPlatformTransactionManager {
    private final ThreadLocal<Tx> current = new ThreadLocal<>();
    private final List<Integer> propagations = new ArrayList<>();
    private int sequence, commits, rollbacks, suspensions;

    @Override
    protected Object doGetTransaction() {
      return new Holder(current.get());
    }

    @Override
    protected boolean isExistingTransaction(Object transaction) {
      return ((Holder) transaction).tx != null;
    }

    @Override
    protected void doBegin(Object transaction, TransactionDefinition definition) {
      Tx tx = new Tx(++sequence, activity.getStatus(), storedAudits.size());
      ((Holder) transaction).tx = tx;
      current.set(tx);
      propagations.add(definition.getPropagationBehavior());
    }

    @Override
    protected Object doSuspend(Object transaction) {
      Holder holder = (Holder) transaction;
      Tx suspended = holder.tx;
      holder.tx = null;
      current.remove();
      suspensions++;
      return suspended;
    }

    @Override
    protected void doResume(Object transaction, Object suspended) {
      ((Holder) transaction).tx = (Tx) suspended;
      current.set((Tx) suspended);
    }

    @Override
    protected void doCommit(DefaultTransactionStatus status) {
      commits++;
    }

    @Override
    protected void doRollback(DefaultTransactionStatus status) {
      Tx tx = ((Holder) status.getTransaction()).tx;
      activity.setStatus(tx.activityStatus);
      storedAudits.subList(tx.auditCount, storedAudits.size()).clear();
      rollbacks++;
    }

    @Override
    protected void doCleanupAfterCompletion(Object transaction) {
      current.remove();
    }
  }

  private static final class Holder {
    private Tx tx;

    private Holder(Tx tx) {
      this.tx = tx;
    }
  }

  private record Tx(int id, String activityStatus, int auditCount) {}
}

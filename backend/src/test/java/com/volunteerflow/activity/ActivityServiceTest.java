package com.volunteerflow.activity;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.*;

import com.volunteerflow.audit.AuditService;
import com.volunteerflow.infrastructure.event.*;
import com.volunteerflow.infrastructure.web.BusinessException;
import com.volunteerflow.rbac.OrganizationAuthorizationService;
import com.volunteerflow.registration.CapturingDomainEventPublisher;
import com.volunteerflow.registration.RegistrationCycleMapper;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.dao.OptimisticLockingFailureException;

class ActivityServiceTest {
  private final ActivityMapper activityMapper = mock(ActivityMapper.class);
  private final ActivityPositionMapper positionMapper = mock(ActivityPositionMapper.class);
  private final ActivityQuestionMapper activityQuestionMapper = mock(ActivityQuestionMapper.class);
  private final ActivityPositionQuestionMapper positionQuestionMapper =
      mock(ActivityPositionQuestionMapper.class);
  private final OrganizationAuthorizationService authorization =
      mock(OrganizationAuthorizationService.class);
  private final AuditService auditService = mock(AuditService.class);
  private final RegistrationCycleMapper cycleMapper = mock(RegistrationCycleMapper.class);
  private final CapturingDomainEventPublisher events = new CapturingDomainEventPublisher();
  private final ActivityDetailCache detailCache = mock(ActivityDetailCache.class);
  private final ActivityDetailCacheInvalidator cacheInvalidator =
      mock(ActivityDetailCacheInvalidator.class);
  private final Clock clock = Clock.fixed(Instant.parse("2026-09-15T00:00:00Z"), ZoneOffset.UTC);
  private final ActivityService service =
      new ActivityService(
          activityMapper,
          positionMapper,
          activityQuestionMapper,
          positionQuestionMapper,
          authorization,
          auditService,
          cycleMapper,
          events,
          detailCache,
          cacheInvalidator,
          clock);

  @BeforeEach
  void persistSingleRowWrites() {
    when(activityMapper.updateById(any(Activity.class))).thenReturn(1);
    when(positionMapper.insert(any(ActivityPosition.class))).thenReturn(1);
    when(detailCache.getOrLoad(anyLong(), any()))
        .thenAnswer(
            invocation -> {
              @SuppressWarnings("unchecked")
              java.util.function.Supplier<Optional<ActivityService.ActivityDetail>> loader =
                  invocation.getArgument(1);
              return loader == null ? Optional.empty() : loader.get();
            });
  }

  @Test
  void draftActivityUpdateClearsCancellationDeadlineWithExplicitReplacement() {
    Activity draft = validDraft();
    draft.setVersion(2);
    draft.setFreeCancelDeadlineAt(draft.getActivityStartAt().minusHours(1));
    when(activityMapper.selectByIdForUpdate(1L)).thenReturn(draft);
    when(activityMapper.updateDraftFields(any(Activity.class))).thenReturn(1);
    var request =
        new ActivityService.ActivityRequest(
            "标题",
            "介绍",
            "地点",
            draft.getRegistrationStartAt(),
            draft.getRegistrationEndAt(),
            null,
            draft.getActivityStartAt(),
            draft.getActivityEndAt());

    var result = service.update(7L, 1L, request);

    assertThat(result.getFreeCancelDeadlineAt()).isNull();
    assertThat(result.getVersion()).isEqualTo(3);
    verify(activityMapper).updateDraftFields(result);
    verify(activityMapper, never()).updateById(any(Activity.class));
    verify(auditService).record(100L, 7L, "activity.updated", "activity", 1L, null);
  }

  @Test
  void draftActivityZeroRowReplacementFailsBeforeAudit() {
    Activity draft = validDraft();
    when(activityMapper.selectByIdForUpdate(1L)).thenReturn(draft);
    var request =
        new ActivityService.ActivityRequest(
            "标题",
            "介绍",
            "地点",
            draft.getRegistrationStartAt(),
            draft.getRegistrationEndAt(),
            null,
            draft.getActivityStartAt(),
            draft.getActivityEndAt());

    assertThatThrownBy(() -> service.update(7L, 1L, request))
        .isInstanceOf(OptimisticLockingFailureException.class);
    verifyNoInteractions(auditService);
  }

  @Test
  void draftDetailUsesCreatePermissionWithoutPublicReadOrCache() {
    Activity draft = validDraft();
    when(activityMapper.selectById(1L)).thenReturn(draft);
    when(positionMapper.selectActiveByActivity(100L, 1L)).thenReturn(List.of(activePosition()));
    assertThat(service.draftDetail(7L, 1L).positions()).hasSize(1);
    verify(authorization).requirePermission(7L, 100L, "activity:create");
    verify(authorization, never()).requirePermission(7L, 100L, "activity:read");
    verifyNoInteractions(detailCache);
  }

  @Test
  void draftListClampsPaginationAndLoadsOnlyScopedActivePositions() {
    Activity draft = validDraft();
    when(activityMapper.selectDraftPage(any(), eq(100L)))
        .thenAnswer(
            call -> {
              com.baomidou.mybatisplus.core.metadata.IPage<Activity> page = call.getArgument(0);
              assertThat(page.getCurrent()).isEqualTo(1);
              assertThat(page.getSize()).isEqualTo(100);
              page.setRecords(List.of(draft));
              page.setTotal(1);
              return page;
            });
    when(positionMapper.selectActiveByActivities(100L, List.of(1L)))
        .thenReturn(List.of(activePosition()));
    var result = service.listDrafts(7L, 100L, -1, 500);
    assertThat(result.data()).hasSize(1);
    assertThat(result.data().get(0).positions()).hasSize(1);
    verify(authorization).requirePermission(7L, 100L, "activity:create");
  }

  @Test
  void draftPositionRejectsCrossOrganizationChildAfterParentLock() {
    ActivityPosition existing = activePosition();
    ActivityPosition changed = activePosition();
    changed.setOrganizationId(200L);
    when(positionMapper.selectById(30L)).thenReturn(existing);
    when(activityMapper.selectByIdForUpdate(1L)).thenReturn(validDraft());
    when(positionMapper.selectByIdForUpdate(30L)).thenReturn(changed);
    assertThatThrownBy(() -> service.updateDraftPosition(7L, 30L, validPositionRequest()))
        .isInstanceOf(BusinessException.class)
        .extracting(ex -> ((BusinessException) ex).code())
        .isEqualTo("POSITION_NOT_FOUND");
    verify(positionMapper, never()).updateDraftFields(any());
  }

  @Test
  void draftPositionUpdateRejectsInvalidScheduleAndZeroRowWriteBeforeAudit() {
    ActivityPosition existing = activePosition();
    when(positionMapper.selectById(30L)).thenReturn(existing);
    when(positionMapper.selectByIdForUpdate(30L)).thenReturn(existing);
    when(activityMapper.selectByIdForUpdate(1L)).thenReturn(validDraft());
    var invalid =
        new ActivityService.PositionRequest(
            "岗位",
            "说明",
            2,
            "FIRST_COME",
            120,
            LocalDateTime.of(2026, 9, 16, 0, 0),
            LocalDateTime.of(2026, 9, 17, 3, 0),
            null);
    assertThatThrownBy(() -> service.updateDraftPosition(7L, 30L, invalid))
        .isInstanceOf(BusinessException.class)
        .extracting(ex -> ((BusinessException) ex).code())
        .isEqualTo("INVALID_POSITION_TIME");
    verify(positionMapper, never()).updateDraftFields(any());
    assertThatThrownBy(() -> service.updateDraftPosition(7L, 30L, validPositionRequest()))
        .isInstanceOf(OptimisticLockingFailureException.class);
    verifyNoInteractions(auditService);
  }

  @Test
  void draftPositionDeleteRejectsForbiddenMemberBeforeReadingLockedChild() {
    when(positionMapper.selectById(30L)).thenReturn(activePosition());
    when(activityMapper.selectByIdForUpdate(1L)).thenReturn(validDraft());
    doThrow(
            new BusinessException(
                org.springframework.http.HttpStatus.FORBIDDEN, "PERMISSION_DENIED", "Forbidden"))
        .when(authorization)
        .requirePermission(7L, 100L, "activity:create");
    assertThatThrownBy(() -> service.deleteDraftPosition(7L, 30L))
        .isInstanceOf(BusinessException.class);
    verify(positionMapper, never()).selectByIdForUpdate(anyLong());
    verify(positionMapper, never()).markDraftDeleted(anyLong(), anyLong(), anyLong());
  }

  @Test
  void draftDetailCannotReadPublishedActivity() {
    Activity published = validDraft();
    published.setStatus("PUBLISHED");
    when(activityMapper.selectById(1L)).thenReturn(published);
    assertThatThrownBy(() -> service.draftDetail(7L, 1L))
        .isInstanceOf(BusinessException.class)
        .extracting(ex -> ((BusinessException) ex).code())
        .isEqualTo("ACTIVITY_NOT_DRAFT");
    verifyNoInteractions(positionMapper, detailCache);
  }

  @Test
  void draftPositionUpdateLocksParentThenChildAndClearsNullableFields() {
    Activity draft = validDraft();
    ActivityPosition existing = activePosition();
    existing.setVersion(2);
    when(activityMapper.selectByIdForUpdate(1L)).thenReturn(draft);
    when(positionMapper.selectById(30L)).thenReturn(existing);
    when(positionMapper.selectByIdForUpdate(30L)).thenReturn(existing);
    when(positionMapper.updateDraftFields(any())).thenReturn(1);
    var result =
        service.updateDraftPosition(
            7L,
            30L,
            new ActivityService.PositionRequest("新岗", "说明", 3, "REVIEW", 60, null, null, null));
    assertThat(result.getRegistrationMode()).isEqualTo("REVIEW");
    assertThat(result.getVersion()).isEqualTo(3);
    assertThat(result.getServiceStartAt()).isNull();
    assertThat(result.getMeetingLocation()).isNull();
    var order = inOrder(activityMapper, positionMapper);
    order.verify(positionMapper).selectById(30L);
    order.verify(activityMapper).selectByIdForUpdate(1L);
    order.verify(positionMapper).selectByIdForUpdate(30L);
    order.verify(positionMapper).updateDraftFields(existing);
  }

  @Test
  void draftPositionDeletePreservesCoreRowAndRejectsPublicationRace() {
    Activity draft = validDraft();
    ActivityPosition existing = activePosition();
    when(activityMapper.selectByIdForUpdate(1L)).thenReturn(draft);
    when(positionMapper.selectById(30L)).thenReturn(existing);
    when(positionMapper.selectByIdForUpdate(30L)).thenReturn(existing);
    when(positionMapper.markDraftDeleted(30L, 100L, 1L)).thenReturn(1);
    service.deleteDraftPosition(7L, 30L);
    verify(positionMapper).markDraftDeleted(30L, 100L, 1L);
    verify(positionMapper, never()).deleteById(30L);
    draft.setStatus("PUBLISHED");
    assertThatThrownBy(() -> service.deleteDraftPosition(7L, 30L))
        .isInstanceOf(BusinessException.class)
        .extracting(ex -> ((BusinessException) ex).code())
        .isEqualTo("ACTIVITY_NOT_DRAFT");
  }

  @Test
  void publishedActivityAddsDraftPositionWithChangePermission() {
    Activity published = validDraft();
    published.setStatus("PUBLISHED");
    when(activityMapper.selectById(1L)).thenReturn(published);
    when(activityMapper.selectByIdForUpdate(1L)).thenReturn(published);

    ActivityPosition result = service.addPosition(7L, 1L, validPositionRequest());

    assertThat(result.getStatus()).isEqualTo("DRAFT");
    verify(authorization).requirePermission(7L, 100L, "activity:change");
    verify(positionMapper).insert(result);
    verify(auditService)
        .record(100L, 7L, "activity.position.created", "activity_position", result.getId(), null);
  }

  @Test
  void draftActivityStillAddsActivePositionWithCreatePermission() {
    Activity draft = validDraft();
    when(activityMapper.selectById(1L)).thenReturn(draft);
    when(activityMapper.selectByIdForUpdate(1L)).thenReturn(draft);

    ActivityPosition result = service.addPosition(7L, 1L, validPositionRequest());

    assertThat(result.getStatus()).isEqualTo("ACTIVE");
    verify(authorization).requirePermission(7L, 100L, "activity:create");
  }

  @Test
  void publishedPositionServiceTimesMustStayWithinActivity() {
    Activity published = validDraft();
    published.setStatus("PUBLISHED");
    when(activityMapper.selectById(1L)).thenReturn(published);
    when(activityMapper.selectByIdForUpdate(1L)).thenReturn(published);
    ActivityService.PositionRequest request =
        new ActivityService.PositionRequest(
            "礼仪岗",
            "负责接待",
            10,
            "FIRST_COME",
            120,
            published.getActivityStartAt().minusMinutes(1),
            published.getActivityEndAt(),
            "东门");

    assertThatThrownBy(() -> service.addPosition(7L, 1L, request))
        .isInstanceOf(BusinessException.class)
        .extracting(error -> ((BusinessException) error).code())
        .isEqualTo("INVALID_POSITION_TIME");

    verify(positionMapper, never()).insert(any(ActivityPosition.class));
  }

  @Test
  void zeroRowPublishedPositionInsertFailsBeforeAudit() {
    Activity published = validDraft();
    published.setStatus("PUBLISHED");
    when(activityMapper.selectById(1L)).thenReturn(published);
    when(activityMapper.selectByIdForUpdate(1L)).thenReturn(published);
    when(positionMapper.insert(any(ActivityPosition.class))).thenReturn(0);

    assertThatThrownBy(() -> service.addPosition(7L, 1L, validPositionRequest()))
        .isInstanceOf(OptimisticLockingFailureException.class);

    verifyNoInteractions(auditService);
  }

  @Test
  void nonMemberCannotObserveFinalActivityStateWhenAddingPosition() {
    Activity canceled = validDraft();
    canceled.setStatus("CANCELED");
    when(activityMapper.selectByIdForUpdate(1L)).thenReturn(canceled);
    BusinessException hidden =
        new BusinessException(
            org.springframework.http.HttpStatus.NOT_FOUND,
            "ORGANIZATION_NOT_FOUND",
            "Organization was not found");
    doThrow(hidden).when(authorization).requireMembership(99L, 100L);

    assertThatThrownBy(() -> service.addPosition(99L, 1L, validPositionRequest())).isSameAs(hidden);

    verify(authorization, never()).requirePermission(anyLong(), anyLong(), anyString());
    verify(positionMapper, never()).insert(any(ActivityPosition.class));
  }

  @Test
  void managementDetailRequiresChangePermissionAndIncludesDraftPositionsOnlyForManagers() {
    Activity published = validDraft();
    published.setStatus("PUBLISHED");
    ActivityPosition active = activePosition();
    ActivityPosition draft = activePosition();
    draft.setId(31L);
    draft.setStatus("DRAFT");
    ActivityPositionQuestion question = new ActivityPositionQuestion();
    question.setId(41L);
    question.setPositionId(31L);
    question.setTitle("接待经验");
    when(activityMapper.selectById(1L)).thenReturn(published);
    when(positionMapper.selectManageableByActivity(100L, 1L)).thenReturn(List.of(active, draft));
    when(activityQuestionMapper.countByActivity(1L)).thenReturn(3L);
    when(positionQuestionMapper.selectByPosition(100L, 1L, 30L)).thenReturn(List.of());
    when(positionQuestionMapper.selectByPosition(100L, 1L, 31L)).thenReturn(List.of(question));

    ActivityService.ActivityManagementDetail detail = service.managementDetail(7L, 1L);

    assertThat(detail.positions())
        .extracting(ActivityService.ManagedPosition::position)
        .containsExactly(active, draft);
    assertThat(detail.positions().get(1).questions()).containsExactly(question);
    assertThat(detail.commonQuestionCount()).isEqualTo(3);
    verify(authorization).requirePermission(7L, 100L, "activity:change");
    verifyNoInteractions(detailCache);
  }

  @Test
  void managementDetailDoesNotQueryPositionsWhenCrossOrganizationUserIsRejected() {
    Activity published = validDraft();
    published.setStatus("PUBLISHED");
    when(activityMapper.selectById(1L)).thenReturn(published);
    BusinessException denied =
        new BusinessException(
            org.springframework.http.HttpStatus.NOT_FOUND,
            "ORGANIZATION_NOT_FOUND",
            "Organization was not found");
    doThrow(denied).when(authorization).requireMembership(99L, 100L);

    assertThatThrownBy(() -> service.managementDetail(99L, 1L)).isSameAs(denied);

    verifyNoInteractions(positionMapper, positionQuestionMapper);
  }

  @Test
  void publicDetailContinuesToReadOnlyActivePositions() {
    Activity published = validDraft();
    published.setStatus("PUBLISHED");
    ActivityPosition active = activePosition();
    when(activityMapper.selectById(1L)).thenReturn(published);
    when(positionMapper.selectActiveByActivity(100L, 1L)).thenReturn(List.of(active));

    ActivityService.ActivityDetail detail = service.detail(7L, 1L);

    assertThat(detail.positions()).containsExactly(active);
    verify(positionMapper, never()).selectManageableByActivity(anyLong(), anyLong());
    verify(detailCache).getOrLoad(eq(1L), any());
  }

  @Test
  void publishedDetailCacheHitStillRequiresMembershipAndSkipsDatabaseReads() {
    Activity published = validDraft();
    published.setStatus("PUBLISHED");
    ActivityService.ActivityDetail cached =
        new ActivityService.ActivityDetail(published, List.of(activePosition()));
    doReturn(Optional.of(cached)).when(detailCache).getOrLoad(eq(1L), any());

    ActivityService.ActivityDetail result = service.detail(7L, 1L);

    assertThat(result).isSameAs(cached);
    verify(authorization).requireMembership(7L, 100L);
    verifyNoInteractions(activityMapper, positionMapper);
    verify(detailCache, never()).put(any());
  }

  @Test
  void cacheMissFallsBackToDatabaseAndPopulatesPublishedDetail() {
    Activity published = validDraft();
    published.setStatus("PUBLISHED");
    ActivityPosition active = activePosition();
    when(activityMapper.selectById(1L)).thenReturn(published);
    when(positionMapper.selectActiveByActivity(100L, 1L)).thenReturn(List.of(active));

    ActivityService.ActivityDetail result = service.detail(7L, 1L);

    assertThat(result.activity()).isSameAs(published);
    assertThat(result.positions()).containsExactly(active);
    verify(detailCache).getOrLoad(eq(1L), any());
  }

  @Test
  void draftDetailUsesDatabaseAndIsNotCached() {
    Activity draft = validDraft();
    when(activityMapper.selectById(1L)).thenReturn(draft);
    when(positionMapper.selectActiveByActivity(100L, 1L)).thenReturn(List.of());

    ActivityService.ActivityDetail result = service.detail(7L, 1L);

    assertThat(result.activity()).isSameAs(draft);
    verify(authorization).requirePermission(7L, 100L, "activity:read");
    verify(detailCache, never()).put(any());
  }

  @Test
  void publicationRequiresAtLeastOneActivePosition() {
    Activity activity = validDraft();
    when(activityMapper.selectByIdForUpdate(1L)).thenReturn(activity);
    when(positionMapper.selectActiveByActivityForUpdate(100L, 1L)).thenReturn(List.of());

    assertThatThrownBy(() -> service.publish(7L, 1L))
        .isInstanceOf(BusinessException.class)
        .extracting(ex -> ((BusinessException) ex).status().value())
        .isEqualTo(422);
    verify(activityMapper, never()).updateById(org.mockito.ArgumentMatchers.<Activity>any());
  }

  @Test
  void validDraftCanBePublished() {
    Activity activity = validDraft();
    when(activityMapper.selectByIdForUpdate(1L)).thenReturn(activity);
    when(positionMapper.selectActiveByActivityForUpdate(100L, 1L))
        .thenReturn(List.of(activePosition()));
    when(activityQuestionMapper.selectIdsByActivityForUpdate(1L))
        .thenReturn(Collections.nCopies(4, 1L));
    when(positionQuestionMapper.selectPositionIdsByActivityForUpdate(1L))
        .thenReturn(Collections.nCopies(6, 30L));

    events.beforePublish(
        () -> {
          assertThat(activity.getStatus()).isEqualTo("PUBLISHED");
          verify(auditService).record(100L, 7L, "activity.published", "activity", 1L, null);
        });
    Activity result = service.publish(7L, 1L);
    assertThat(events.commands())
        .containsExactly(
            new DomainEventCommand(
                100L,
                1L,
                "ACTIVITY",
                "1",
                "activity.published.v1",
                new ActivityStatusPayload(7L, "PUBLISHED")));

    assertThat(result.getStatus()).isEqualTo("PUBLISHED");
    assertThat(result.getPublishedAt())
        .isEqualTo(LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC));
    verify(authorization).requirePermission(7L, 100L, "activity:publish");
    verify(activityMapper).updateById(activity);
    var order =
        inOrder(activityMapper, positionMapper, activityQuestionMapper, positionQuestionMapper);
    order.verify(activityMapper).selectByIdForUpdate(1L);
    order.verify(positionMapper).selectActiveByActivityForUpdate(100L, 1L);
    order.verify(activityQuestionMapper).selectIdsByActivityForUpdate(1L);
    order.verify(positionQuestionMapper).selectPositionIdsByActivityForUpdate(1L);
    order.verify(activityMapper).updateById(activity);
    verify(cacheInvalidator).evictAfterCommit(1L);
  }

  @Test
  void publicationRejectsAnyPositionWithMoreThanTenCombinedQuestions() {
    Activity activity = validDraft();
    when(activityMapper.selectByIdForUpdate(1L)).thenReturn(activity);
    when(positionMapper.selectActiveByActivityForUpdate(100L, 1L))
        .thenReturn(List.of(activePosition()));
    when(activityQuestionMapper.selectIdsByActivityForUpdate(1L))
        .thenReturn(Collections.nCopies(6, 1L));
    when(positionQuestionMapper.selectPositionIdsByActivityForUpdate(1L))
        .thenReturn(Collections.nCopies(5, 30L));

    assertThatThrownBy(() -> service.publish(7L, 1L))
        .isInstanceOf(BusinessException.class)
        .extracting(error -> ((BusinessException) error).code())
        .isEqualTo("TOO_MANY_REGISTRATION_QUESTIONS");
    verify(activityMapper, never()).updateById(activity);
  }

  @Test
  void positionServiceTimeMustBeProvidedAsAValidPair() {
    Activity activity = validDraft();
    when(activityMapper.selectById(1L)).thenReturn(activity);
    when(activityMapper.selectByIdForUpdate(1L)).thenReturn(activity);
    var request =
        new ActivityService.PositionRequest(
            "礼仪岗", "负责接待", 10, "FIRST_COME", 120, LocalDateTime.of(2026, 9, 17, 1, 0), null, null);

    assertThatThrownBy(() -> service.addPosition(7L, 1L, request))
        .isInstanceOf(BusinessException.class)
        .extracting(ex -> ((BusinessException) ex).code())
        .isEqualTo("INVALID_POSITION_TIME");

    verify(positionMapper, never()).insert(org.mockito.ArgumentMatchers.<ActivityPosition>any());
  }

  @Test
  void cancellationCapturesEligibleRecipientsBeforeFinalStateAndNotifiesEachUserOnce() {
    Activity activity = validDraft();
    activity.setTitle("迎新志愿服务");
    activity.setStatus("PUBLISHED");
    when(activityMapper.selectByIdForUpdate(1L)).thenReturn(activity);
    when(activityMapper.cancelCurrent(eq(1L), eq(100L), any())).thenReturn(1);
    when(cycleMapper.selectAffectedUserIdsForActivityCancellation(100L, 1L))
        .thenReturn(List.of(21L, 22L, 21L));
    events.beforePublish(
        () -> {
          assertThat(activity.getStatus()).isEqualTo("CANCELED");
          verify(activityMapper).cancelCurrent(1L, 100L, LocalDateTime.now(clock));
          verify(auditService).record(100L, 7L, "activity.canceled", "activity", 1L, "天气原因");
        });

    Activity result = service.cancel(7L, 1L, "天气原因");

    assertThat(result.getStatus()).isEqualTo("CANCELED");
    assertThat(events.commands())
        .containsExactly(
            new DomainEventCommand(
                100L,
                1L,
                "ACTIVITY",
                "1",
                "activity.cancelled.v1",
                new NotificationIntentPayload(
                    21L, "ACTIVITY_CANCELED", "活动已取消", "迎新志愿服务已取消：天气原因", "ACTIVITY", 1L)),
            new DomainEventCommand(
                100L,
                1L,
                "ACTIVITY",
                "1",
                "activity.cancelled.v1",
                new NotificationIntentPayload(
                    22L, "ACTIVITY_CANCELED", "活动已取消", "迎新志愿服务已取消：天气原因", "ACTIVITY", 1L)));
    var order = inOrder(cycleMapper, activityMapper, authorization);
    order.verify(activityMapper).selectByIdForUpdate(1L);
    order.verify(authorization).requirePermission(7L, 100L, "activity:cancel");
    order.verify(cycleMapper).selectAffectedUserIdsForActivityCancellation(100L, 1L);
    order.verify(activityMapper).cancelCurrent(1L, 100L, LocalDateTime.now(clock));
    verify(activityMapper, never()).updateById(any(Activity.class));
    verify(cacheInvalidator).evictAfterCommit(1L);
  }

  @Test
  void zeroRowCancellationUpdateFailsBeforeAuditAndNotification() {
    Activity activity = validDraft();
    activity.setTitle("迎新志愿服务");
    activity.setStatus("PUBLISHED");
    when(activityMapper.selectByIdForUpdate(1L)).thenReturn(activity);
    when(cycleMapper.selectAffectedUserIdsForActivityCancellation(100L, 1L))
        .thenReturn(List.of(21L));
    when(activityMapper.cancelCurrent(eq(1L), eq(100L), any())).thenReturn(0);

    assertThatThrownBy(() -> service.cancel(7L, 1L, "天气原因"))
        .isInstanceOf(OptimisticLockingFailureException.class);

    verifyNoInteractions(auditService);
    assertThat(events.commands()).isEmpty();
  }

  @ParameterizedTest
  @ValueSource(strings = {"published", "cancelled"})
  void activityAndAuditCommitWithRoutedUtcOutboxWithoutKafka(String action) {
    BusinessOutboxFixture f = new BusinessOutboxFixture(clock);
    Activity activity = arrangeTransactionalActivity(f, action);
    ActivityService proxied = transactionalService(f);
    if ("published".equals(action)) proxied.publish(7L, 1L);
    else proxied.cancel(7L, 1L, "天气原因");
    assertThat(f.commits).isEqualTo(1);
    assertThat(f.rollbacks).isZero();
    assertThat(f.committed)
        .anyMatch(Activity.class::isInstance)
        .anyMatch(com.volunteerflow.audit.AuditLog.class::isInstance);
    assertThat(f.rows()).hasSize("published".equals(action) ? 1 : 2);
    assertThat(f.rows()).extracting(OutboxEvent::getEventId).doesNotHaveDuplicates();
    assertThat(f.rows())
        .allSatisfy(
            row -> {
              assertThat(row.getTopic()).isEqualTo("volunteerflow.activity-events.v1");
              assertThat(row.getMessageKey()).isEqualTo("100:1");
              assertThat(row.getStatus()).isEqualTo("PENDING");
              var event = f.codec.decode(row.getPayloadJson());
              assertThat(event.eventType()).isEqualTo("activity." + action + ".v1");
              assertThat(event.aggregateType()).isEqualTo("ACTIVITY");
              assertThat(event.aggregateId()).isEqualTo("1");
              assertThat(event.organizationId()).isEqualTo(100L);
              assertThat(event.activityId()).isEqualTo(1L);
              assertThat(event.occurredAt()).isEqualTo(Instant.parse("2026-09-15T00:00:00Z"));
            });
    if ("cancelled".equals(action)) {
      assertThat(f.rows())
          .extracting(
              row ->
                  ((NotificationIntentPayload) f.codec.decode(row.getPayloadJson()).payload())
                      .userId())
          .containsExactly(21L, 22L);
      activity.setTitle("later mutable title");
      assertThat(f.rows())
          .allSatisfy(
              row ->
                  assertThat(
                          ((NotificationIntentPayload)
                                  f.codec.decode(row.getPayloadJson()).payload())
                              .content())
                      .isEqualTo("迎新志愿服务已取消：天气原因"));
    }
    verifyNoInteractions(f.unavailableKafka);
  }

  @ParameterizedTest
  @ValueSource(strings = {"published", "cancelled"})
  void activityAuditAndEarlierFanoutRollBackWhenOutboxInsertFails(String action) {
    BusinessOutboxFixture f = new BusinessOutboxFixture(clock);
    arrangeTransactionalActivity(f, action);
    f.failAtInsert = "published".equals(action) ? 1 : 2;
    assertThatThrownBy(
            () -> {
              if ("published".equals(action)) transactionalService(f).publish(7L, 1L);
              else transactionalService(f).cancel(7L, 1L, "天气原因");
            })
        .isSameAs(f.failure);
    assertThat(f.insertAttempts).isEqualTo(f.failAtInsert);
    assertThat(f.rollbacks).isEqualTo(1);
    assertThat(f.commits).isZero();
    assertThat(f.staged).isEmpty();
    assertThat(f.committed).isEmpty();
    verifyNoInteractions(f.unavailableKafka, cacheInvalidator);
  }

  private Activity arrangeTransactionalActivity(BusinessOutboxFixture f, String action) {
    Activity activity = validDraft();
    activity.setTitle("迎新志愿服务");
    when(activityMapper.selectByIdForUpdate(1L)).thenReturn(activity);
    if ("published".equals(action)) {
      when(positionMapper.selectActiveByActivityForUpdate(100L, 1L))
          .thenReturn(List.of(activePosition()));
      when(activityMapper.updateById(any(Activity.class)))
          .thenAnswer(call -> f.stage(call.getArgument(0)));
    } else {
      activity.setStatus("PUBLISHED");
      when(cycleMapper.selectAffectedUserIdsForActivityCancellation(100L, 1L))
          .thenReturn(List.of(21L, 22L, 21L));
      when(activityMapper.cancelCurrent(eq(1L), eq(100L), any()))
          .thenAnswer(call -> f.stage(activity));
    }
    return activity;
  }

  private ActivityService transactionalService(BusinessOutboxFixture f) {
    return f.proxy(
        new ActivityService(
            activityMapper,
            positionMapper,
            activityQuestionMapper,
            positionQuestionMapper,
            authorization,
            f.audit,
            cycleMapper,
            f.publisher,
            detailCache,
            cacheInvalidator,
            clock));
  }

  private Activity validDraft() {
    Activity activity = new Activity();
    activity.setId(1L);
    activity.setOrganizationId(100L);
    activity.setStatus("DRAFT");
    activity.setRegistrationStartAt(LocalDateTime.of(2026, 9, 15, 1, 0));
    activity.setRegistrationEndAt(LocalDateTime.of(2026, 9, 16, 0, 0));
    activity.setActivityStartAt(LocalDateTime.of(2026, 9, 17, 0, 0));
    activity.setActivityEndAt(LocalDateTime.of(2026, 9, 17, 4, 0));
    return activity;
  }

  @Test
  void publicationRejectsAlreadyPublishedStateFromTheSharedLockWithoutReadingQuestions() {
    Activity published = validDraft();
    published.setStatus("PUBLISHED");
    when(activityMapper.selectById(1L)).thenReturn(validDraft());
    when(activityMapper.selectByIdForUpdate(1L)).thenReturn(published);

    assertThatThrownBy(() -> service.publish(7L, 1L))
        .isInstanceOf(BusinessException.class)
        .extracting(error -> ((BusinessException) error).code())
        .isEqualTo("ACTIVITY_NOT_DRAFT");
    verifyNoInteractions(
        positionMapper, activityQuestionMapper, positionQuestionMapper, auditService);
    verify(activityMapper, never()).updateById(any(Activity.class));
  }

  private ActivityPosition activePosition() {
    ActivityPosition position = new ActivityPosition();
    position.setId(30L);
    position.setActivityId(1L);
    position.setOrganizationId(100L);
    position.setStatus("ACTIVE");
    return position;
  }

  private ActivityService.PositionRequest validPositionRequest() {
    return new ActivityService.PositionRequest(
        "礼仪岗",
        "负责接待",
        10,
        "FIRST_COME",
        120,
        LocalDateTime.of(2026, 9, 17, 1, 0),
        LocalDateTime.of(2026, 9, 17, 3, 0),
        "东门");
  }
}

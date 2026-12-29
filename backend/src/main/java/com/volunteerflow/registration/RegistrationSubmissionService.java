package com.volunteerflow.registration;

import com.fasterxml.jackson.databind.JsonNode;
import com.volunteerflow.activity.ActivityRegistrationPolicyService;
import com.volunteerflow.activity.ActivityRegistrationPolicyService.RegistrationForm;
import com.volunteerflow.audit.AuditService;
import com.volunteerflow.infrastructure.event.DomainEventPublisher;
import com.volunteerflow.infrastructure.metrics.PerformanceMetrics;
import com.volunteerflow.infrastructure.web.BusinessException;
import com.volunteerflow.organization.OrganizationMemberMapper;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import java.time.Clock;
import java.util.List;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

/**
 * Orchestrates registration submission outside the database transaction: form loading (Redis +
 * singleflight) and immutable form validation execute before acquiring any HikariCP connection.
 */
@Service
@Profile("!test")
public class RegistrationSubmissionService {
  private final ActivityRegistrationPolicyService policies;
  private final RegistrationAnswerValidator validator;
  private final RegistrationSubmissionExecutor executor;
  private final PerformanceMetrics metrics;

  public RegistrationSubmissionService(
      ActivityRegistrationPolicyService policies,
      OrganizationMemberMapper members,
      RegistrationMapper registrations,
      RegistrationCycleMapper cycles,
      RegistrationAnswerMapper answers,
      PromotionOfferMapper offers,
      RegistrationAnswerValidator validator,
      AuditService audit,
      DomainEventPublisher events,
      Clock clock) {
    this(
        policies,
        validator,
        new RegistrationSubmissionExecutor(
            policies, members, registrations, cycles, answers, offers, audit, events, clock),
        PerformanceMetrics.noop());
  }

  @Autowired
  public RegistrationSubmissionService(
      ActivityRegistrationPolicyService policies,
      RegistrationAnswerValidator validator,
      RegistrationSubmissionExecutor executor,
      ObjectProvider<PerformanceMetrics> metricsProvider) {
    this(
        policies,
        validator,
        executor,
        metricsProvider.getIfAvailable(PerformanceMetrics::noop));
  }

  RegistrationSubmissionService(
      ActivityRegistrationPolicyService policies,
      RegistrationAnswerValidator validator,
      RegistrationSubmissionExecutor executor,
      PerformanceMetrics metrics) {
    this.policies = policies;
    this.validator = validator;
    this.executor = executor;
    this.metrics = metrics == null ? PerformanceMetrics.noop() : metrics;
  }

  public RegistrationResult submit(
      Long userId, Long activityId, SubmitRegistrationRequest request) {
    long startNanos = System.nanoTime();
    String outcomeTag = "ERROR";
    try {
      // Pre-tx Redis/singleflight read + validation: never hold a HikariCP connection while waiting on Redis.
      RegistrationForm form = policies.loadForm(userId, activityId, request.positionId());
      validator.validate(form.questions(), request.answers());
      Long organizationId = form.activity().getOrganizationId();

      RegistrationResult result =
          executor.commitSubmission(userId, activityId, organizationId, request);
      outcomeTag = result.status();
      return result;
    } catch (BusinessException businessException) {
      outcomeTag = businessException.status() == HttpStatus.CONFLICT ? "CONFLICT" : "REJECTED";
      throw businessException;
    } finally {
      metrics.recordRegistration(outcomeTag, System.nanoTime() - startNanos);
    }
  }

  public record SubmitRegistrationRequest(
      @NotNull @Positive Long positionId, @NotNull List<@NotNull @Valid AnswerInput> answers) {}

  public record AnswerInput(
      @NotBlank String questionScope, @NotNull @Positive Long questionId, JsonNode answer) {}

  public record RegistrationResult(
      Long registrationId,
      Long cycleId,
      String status,
      Long waitlistSequence,
      Integer currentPosition) {}
}

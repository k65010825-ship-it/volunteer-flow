package com.volunteerflow.activity;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.volunteerflow.activity.ActivityRegistrationPolicyService.QuestionDefinition;
import com.volunteerflow.activity.ActivityRegistrationPolicyService.RegistrationForm;
import com.volunteerflow.infrastructure.metrics.PerformanceMetrics;
import com.volunteerflow.infrastructure.redis.RedisKeyFactory;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.io.ClassPathResource;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.scripting.support.ResourceScriptSource;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

/**
 * Best-effort Redis Hash cache for immutable published registration forms, keyed per activityId for
 * O(1) activity-level invalidation and guarded by per-JVM singleflight.
 */
@Component
public class RegistrationFormCache {

  private static final Logger log = LoggerFactory.getLogger(RegistrationFormCache.class);
  private static final String CACHE_NAME = "registration_form";
  private static final int SCHEMA_VERSION = 1;
  private static final long SINGLEFLIGHT_WAIT_TIMEOUT_MILLIS = 3_000L;
  private static final Set<String> REGISTRATION_MODES = Set.of("FIRST_COME", "REVIEW");
  private static final DefaultRedisScript<Long> PUT_SCRIPT = putScript();

  private final StringRedisTemplate redis;
  private final ObjectMapper objectMapper;
  private final RedisKeyFactory keys;
  private final ActivityDetailCacheProperties properties;
  private final PerformanceMetrics metrics;
  private final ConcurrentHashMap<FormKey, CompletableFuture<Optional<RegistrationForm>>> inFlight =
      new ConcurrentHashMap<>();

  public RegistrationFormCache(
      StringRedisTemplate redis,
      ObjectMapper objectMapper,
      RedisKeyFactory keys,
      ActivityDetailCacheProperties properties) {
    this(redis, objectMapper, keys, properties, PerformanceMetrics.noop());
  }

  @Autowired
  public RegistrationFormCache(
      StringRedisTemplate redis,
      ObjectMapper objectMapper,
      RedisKeyFactory keys,
      ActivityDetailCacheProperties properties,
      ObjectProvider<PerformanceMetrics> metricsProvider) {
    this(
        redis,
        objectMapper,
        keys,
        properties,
        metricsProvider.getIfAvailable(PerformanceMetrics::noop));
  }

  RegistrationFormCache(
      StringRedisTemplate redis,
      ObjectMapper objectMapper,
      RedisKeyFactory keys,
      ActivityDetailCacheProperties properties,
      PerformanceMetrics metrics) {
    this.redis = redis;
    this.objectMapper = objectMapper;
    this.keys = keys;
    this.properties = properties;
    this.metrics = metrics == null ? PerformanceMetrics.noop() : metrics;
  }

  public Optional<RegistrationForm> getOrLoad(
      Long activityId, Long positionId, Supplier<Optional<RegistrationForm>> loader) {
    Lookup lookup = lookup(activityId, positionId);
    if (lookup.state() == LookupState.HIT) {
      metrics.recordCache(CACHE_NAME, "hit");
      return lookup.form();
    }
    if (lookup.state() == LookupState.ERROR) {
      metrics.recordCache(CACHE_NAME, "error");
      return loader.get();
    }

    FormKey formKey = new FormKey(activityId, positionId);
    CompletableFuture<Optional<RegistrationForm>> created = new CompletableFuture<>();
    CompletableFuture<Optional<RegistrationForm>> existing = inFlight.putIfAbsent(formKey, created);
    if (existing != null) {
      metrics.recordCache(CACHE_NAME, "singleflight_wait");
      return joinLeader(existing, loader);
    }

    metrics.recordCache(CACHE_NAME, "miss");
    try {
      Optional<RegistrationForm> loaded = loader.get();
      if (loaded.isPresent()) {
        put(loaded.orElseThrow());
      }
      created.complete(loaded);
      return loaded;
    } catch (Throwable failure) {
      created.completeExceptionally(failure);
      throw failure;
    } finally {
      inFlight.remove(formKey, created);
    }
  }

  public void put(RegistrationForm form) {
    if (form == null
        || form.activity() == null
        || form.position() == null
        || !"PUBLISHED".equals(form.activity().getStatus())
        || !"ACTIVE".equals(form.position().getStatus())) {
      return;
    }
    Long activityId = form.activity().getId();
    Long positionId = form.position().getId();
    String redisKey = key(activityId);
    try {
      String json = objectMapper.writeValueAsString(CacheDocument.from(form));
      redis.execute(
          PUT_SCRIPT,
          List.of(redisKey),
          Long.toString(positionId),
          json,
          Long.toString(randomizedTtl().toMillis()));
    } catch (JsonProcessingException | DataAccessException exception) {
      log.warn(
          "Registration form cache write failed activityId={} positionId={} cause={}; continuing",
          activityId,
          positionId,
          exception.getClass().getSimpleName());
    }
  }

  public void evictActivity(Long activityId) {
    try {
      redis.delete(key(activityId));
    } catch (DataAccessException exception) {
      log.warn(
          "Registration form cache eviction failed activityId={} cause={}; TTL will bound staleness",
          activityId,
          exception.getClass().getSimpleName());
    }
  }

  private Lookup lookup(Long activityId, Long positionId) {
    String redisKey = key(activityId);
    String field = Long.toString(positionId);
    Object raw;
    try {
      raw = redis.opsForHash().get(redisKey, field);
    } catch (DataAccessException exception) {
      log.warn(
          "Registration form cache read failed activityId={} positionId={} cause={}; falling back to MySQL",
          activityId,
          positionId,
          exception.getClass().getSimpleName());
      return new Lookup(LookupState.ERROR, Optional.empty());
    }
    if (!(raw instanceof String json)) {
      return new Lookup(LookupState.MISS, Optional.empty());
    }
    try {
      CacheDocument document = objectMapper.readValue(json, CacheDocument.class);
      validate(document, activityId, positionId);
      return new Lookup(LookupState.HIT, Optional.of(document.toForm()));
    } catch (JsonProcessingException | IllegalArgumentException exception) {
      log.warn(
          "Invalid registration form cache entry activityId={} positionId={}; treating as miss",
          activityId,
          positionId);
      try {
        redis.opsForHash().delete(redisKey, field);
      } catch (DataAccessException ignored) {
        // TTL will bound stale invalid entry if Redis delete also fails.
      }
      return new Lookup(LookupState.MISS, Optional.empty());
    }
  }

  private Optional<RegistrationForm> joinLeader(
      CompletableFuture<Optional<RegistrationForm>> future,
      Supplier<Optional<RegistrationForm>> loader) {
    try {
      return future.get(SINGLEFLIGHT_WAIT_TIMEOUT_MILLIS, TimeUnit.MILLISECONDS);
    } catch (TimeoutException timeout) {
      metrics.recordCache(CACHE_NAME, "singleflight_timeout");
      log.warn("Registration form singleflight wait timed out after {}ms; falling back to loader",
          SINGLEFLIGHT_WAIT_TIMEOUT_MILLIS);
      return loader.get();
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException("Interrupted while waiting for registration form cache load",
          interrupted);
    } catch (ExecutionException | CompletionException exception) {
      Throwable cause = exception.getCause();
      if (cause instanceof RuntimeException runtime) {
        throw runtime;
      }
      if (cause instanceof Error error) {
        throw error;
      }
      throw new IllegalStateException("Registration form cache load failed", cause);
    }
  }

  private static DefaultRedisScript<Long> putScript() {
    DefaultRedisScript<Long> script = new DefaultRedisScript<>();
    script.setScriptSource(
        new ResourceScriptSource(new ClassPathResource("redis/cache-hash-put-expire.lua")));
    script.setResultType(Long.class);
    return script;
  }

  private String key(Long activityId) {
    return keys.key("registration-form", activityId + ":v1");
  }

  private Duration randomizedTtl() {
    long maxJitterMillis = properties.maxJitter().toMillis();
    long jitterMillis =
        maxJitterMillis == 0 ? 0 : ThreadLocalRandom.current().nextLong(maxJitterMillis + 1);
    return properties.formTtl().plusMillis(jitterMillis);
  }

  private void validate(CacheDocument document, Long activityId, Long positionId) {
    if (document == null
        || document.schemaVersion() != SCHEMA_VERSION
        || !validActivity(document.activity(), activityId)
        || !validPosition(document.position(), document.activity(), positionId)
        || document.questions() == null) {
      throw new IllegalArgumentException("Registration form cache document is invalid");
    }
    for (CachedQuestion question : document.questions()) {
      if (question == null
          || !StringUtils.hasText(question.scope())
          || question.id() == null
          || !StringUtils.hasText(question.type())
          || !StringUtils.hasText(question.title())
          || question.options() == null) {
        throw new IllegalArgumentException("Registration form cached question is invalid");
      }
    }
  }

  private boolean validActivity(CachedActivity activity, Long expectedActivityId) {
    return activity != null
        && expectedActivityId.equals(activity.id())
        && activity.organizationId() != null
        && "PUBLISHED".equals(activity.status())
        && activity.registrationStartAt() != null
        && activity.registrationEndAt() != null
        && activity.activityEndAt() != null;
  }

  private boolean validPosition(
      CachedPosition position, CachedActivity activity, Long expectedPositionId) {
    return position != null
        && expectedPositionId.equals(position.id())
        && activity.id().equals(position.activityId())
        && activity.organizationId().equals(position.organizationId())
        && "ACTIVE".equals(position.status())
        && position.capacity() != null
        && position.capacity() >= 1
        && REGISTRATION_MODES.contains(position.registrationMode())
        && position.nextWaitlistSequence() != null
        && position.nextWaitlistSequence() >= 1;
  }

  private enum LookupState {
    HIT,
    MISS,
    ERROR
  }

  private record Lookup(LookupState state, Optional<RegistrationForm> form) {}

  private record FormKey(Long activityId, Long positionId) {}

  private record CacheDocument(
      int schemaVersion,
      CachedActivity activity,
      CachedPosition position,
      List<CachedQuestion> questions) {

    private static CacheDocument from(RegistrationForm form) {
      return new CacheDocument(
          SCHEMA_VERSION,
          CachedActivity.from(form.activity()),
          CachedPosition.from(form.position()),
          form.questions().stream().map(CachedQuestion::from).toList());
    }

    private RegistrationForm toForm() {
      return new RegistrationForm(
          activity.toEntity(),
          position.toEntity(),
          questions.stream().map(CachedQuestion::toDefinition).toList());
    }
  }

  private record CachedActivity(
      Long id,
      Long organizationId,
      String title,
      LocalDateTime registrationStartAt,
      LocalDateTime registrationEndAt,
      LocalDateTime freeCancelDeadlineAt,
      LocalDateTime activityStartAt,
      LocalDateTime activityEndAt,
      String status,
      Integer version) {

    private static CachedActivity from(Activity activity) {
      return new CachedActivity(
          activity.getId(),
          activity.getOrganizationId(),
          activity.getTitle(),
          activity.getRegistrationStartAt(),
          activity.getRegistrationEndAt(),
          activity.getFreeCancelDeadlineAt(),
          activity.getActivityStartAt(),
          activity.getActivityEndAt(),
          activity.getStatus(),
          activity.getVersion());
    }

    private Activity toEntity() {
      Activity activity = new Activity();
      activity.setId(id);
      activity.setOrganizationId(organizationId);
      activity.setTitle(title);
      activity.setRegistrationStartAt(registrationStartAt);
      activity.setRegistrationEndAt(registrationEndAt);
      activity.setFreeCancelDeadlineAt(freeCancelDeadlineAt);
      activity.setActivityStartAt(activityStartAt);
      activity.setActivityEndAt(activityEndAt);
      activity.setStatus(status);
      activity.setVersion(version);
      return activity;
    }
  }

  private record CachedPosition(
      Long id,
      Long organizationId,
      Long activityId,
      String name,
      Integer capacity,
      String registrationMode,
      Integer promotionTimeoutMinutes,
      Long nextWaitlistSequence,
      String status,
      Integer version) {

    private static CachedPosition from(ActivityPosition position) {
      return new CachedPosition(
          position.getId(),
          position.getOrganizationId(),
          position.getActivityId(),
          position.getName(),
          position.getCapacity(),
          position.getRegistrationMode(),
          position.getPromotionTimeoutMinutes(),
          position.getNextWaitlistSequence(),
          position.getStatus(),
          position.getVersion());
    }

    private ActivityPosition toEntity() {
      ActivityPosition position = new ActivityPosition();
      position.setId(id);
      position.setOrganizationId(organizationId);
      position.setActivityId(activityId);
      position.setName(name);
      position.setCapacity(capacity);
      position.setRegistrationMode(registrationMode);
      position.setPromotionTimeoutMinutes(promotionTimeoutMinutes);
      position.setNextWaitlistSequence(nextWaitlistSequence);
      position.setStatus(status);
      position.setVersion(version);
      return position;
    }
  }

  private record CachedQuestion(
      String scope,
      Long id,
      String type,
      String title,
      boolean required,
      List<String> options,
      int sortOrder) {

    private static CachedQuestion from(QuestionDefinition question) {
      return new CachedQuestion(
          question.scope(),
          question.id(),
          question.type(),
          question.title(),
          question.required(),
          question.options(),
          question.sortOrder());
    }

    private QuestionDefinition toDefinition() {
      return new QuestionDefinition(scope, id, type, title, required, options, sortOrder);
    }
  }
}

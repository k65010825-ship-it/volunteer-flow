package com.volunteerflow.activity;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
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
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

/**
 * Best-effort Cache Aside gateway for published activity details with singleflight breakdown
 * protection and short-TTL null sentinel penetration protection.
 */
@Component
public class ActivityDetailCache {

  static final String NULL_SENTINEL = "__NULL__";

  private static final Logger log = LoggerFactory.getLogger(ActivityDetailCache.class);
  private static final String CACHE_NAME = "activity_detail";
  private static final int SCHEMA_VERSION = 1;
  private static final long SINGLEFLIGHT_WAIT_TIMEOUT_MILLIS = 3_000L;
  private static final Set<String> REGISTRATION_MODES = Set.of("FIRST_COME", "REVIEW");

  private final StringRedisTemplate redis;
  private final ObjectMapper objectMapper;
  private final RedisKeyFactory keys;
  private final ActivityDetailCacheProperties properties;
  private final PerformanceMetrics metrics;
  private final ConcurrentHashMap<Long, CompletableFuture<Optional<ActivityService.ActivityDetail>>>
      inFlight = new ConcurrentHashMap<>();

  public ActivityDetailCache(
      StringRedisTemplate redis,
      ObjectMapper objectMapper,
      RedisKeyFactory keys,
      ActivityDetailCacheProperties properties) {
    this(redis, objectMapper, keys, properties, PerformanceMetrics.noop());
  }

  @Autowired
  public ActivityDetailCache(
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

  ActivityDetailCache(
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

  public Optional<ActivityService.ActivityDetail> get(Long activityId) {
    CacheLookup lookup = lookup(activityId);
    return lookup.detail();
  }

  /**
   * Reads from Redis or coalesces concurrent cache-miss database loads via per-JVM singleflight.
   * Non-existent activities are cached briefly via {@link #NULL_SENTINEL}; non-published activities
   * (e.g. drafts) are returned without caching.
   */
  public Optional<ActivityService.ActivityDetail> getOrLoad(
      Long activityId, Supplier<Optional<ActivityService.ActivityDetail>> loader) {
    CacheLookup lookup = lookup(activityId);
    if (lookup.state() == LookupState.HIT) {
      metrics.recordCache(CACHE_NAME, "hit");
      return lookup.detail();
    }
    if (lookup.state() == LookupState.NULL_HIT) {
      metrics.recordCache(CACHE_NAME, "null_hit");
      return Optional.empty();
    }
    if (lookup.state() == LookupState.ERROR) {
      metrics.recordCache(CACHE_NAME, "error");
      return loader.get();
    }

    CompletableFuture<Optional<ActivityService.ActivityDetail>> created = new CompletableFuture<>();
    CompletableFuture<Optional<ActivityService.ActivityDetail>> existing =
        inFlight.putIfAbsent(activityId, created);
    if (existing != null) {
      metrics.recordCache(CACHE_NAME, "singleflight_wait");
      return joinLeader(existing, loader);
    }

    metrics.recordCache(CACHE_NAME, "miss");
    try {
      Optional<ActivityService.ActivityDetail> loaded = loader.get();
      if (loaded.isEmpty()) {
        putNull(activityId);
      } else {
        ActivityService.ActivityDetail detail = loaded.orElseThrow();
        if ("PUBLISHED".equals(detail.activity().getStatus())) {
          put(detail);
        }
      }
      created.complete(loaded);
      return loaded;
    } catch (Throwable failure) {
      created.completeExceptionally(failure);
      throw failure;
    } finally {
      inFlight.remove(activityId, created);
    }
  }

  public void put(ActivityService.ActivityDetail detail) {
    if (!"PUBLISHED".equals(detail.activity().getStatus())) {
      return;
    }
    Long activityId = detail.activity().getId();
    try {
      String json = objectMapper.writeValueAsString(CacheDocument.from(detail));
      redis.opsForValue().set(key(activityId), json, randomizedTtl(properties.ttl()));
    } catch (JsonProcessingException | DataAccessException exception) {
      log.warn(
          "Activity detail cache write failed activityId={} cause={}; returning database result",
          activityId,
          exception.getClass().getSimpleName());
    }
  }

  public void evict(Long activityId) {
    try {
      redis.delete(key(activityId));
    } catch (DataAccessException exception) {
      log.warn(
          "Activity detail cache eviction failed activityId={} cause={}; TTL will bound staleness",
          activityId,
          exception.getClass().getSimpleName());
    }
  }

  private void putNull(Long activityId) {
    try {
      redis
          .opsForValue()
          .set(key(activityId), NULL_SENTINEL, randomizedNullTtl(properties.nullTtl()));
    } catch (DataAccessException exception) {
      log.warn(
          "Activity detail null-sentinel write failed activityId={} cause={}",
          activityId,
          exception.getClass().getSimpleName());
    }
  }

  private CacheLookup lookup(Long activityId) {
    String key = key(activityId);
    String json;
    try {
      json = redis.opsForValue().get(key);
    } catch (DataAccessException exception) {
      log.warn(
          "Activity detail cache read failed activityId={} cause={}; falling back to MySQL",
          activityId,
          exception.getClass().getSimpleName());
      return new CacheLookup(LookupState.ERROR, Optional.empty());
    }
    if (json == null) {
      return new CacheLookup(LookupState.MISS, Optional.empty());
    }
    if (NULL_SENTINEL.equals(json)) {
      return new CacheLookup(LookupState.NULL_HIT, Optional.empty());
    }
    try {
      CacheDocument document = objectMapper.readValue(json, CacheDocument.class);
      validate(document, activityId);
      return new CacheLookup(LookupState.HIT, Optional.of(document.toDetail()));
    } catch (JsonProcessingException | IllegalArgumentException exception) {
      log.warn(
          "Invalid activity detail cache entry activityId={}; treating it as a miss", activityId);
      evict(activityId);
      return new CacheLookup(LookupState.MISS, Optional.empty());
    }
  }

  private Optional<ActivityService.ActivityDetail> joinLeader(
      CompletableFuture<Optional<ActivityService.ActivityDetail>> future,
      Supplier<Optional<ActivityService.ActivityDetail>> loader) {
    try {
      return future.get(SINGLEFLIGHT_WAIT_TIMEOUT_MILLIS, TimeUnit.MILLISECONDS);
    } catch (TimeoutException timeout) {
      metrics.recordCache(CACHE_NAME, "singleflight_timeout");
      log.warn("Activity detail singleflight wait timed out after {}ms; falling back to loader",
          SINGLEFLIGHT_WAIT_TIMEOUT_MILLIS);
      return loader.get();
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException("Interrupted while waiting for activity detail cache load",
          interrupted);
    } catch (ExecutionException | CompletionException exception) {
      Throwable cause = exception.getCause();
      if (cause instanceof RuntimeException runtime) {
        throw runtime;
      }
      if (cause instanceof Error error) {
        throw error;
      }
      throw new IllegalStateException("Activity detail cache load failed", cause);
    }
  }

  private String key(Long activityId) {
    return keys.key("activity-detail", activityId + ":v1");
  }

  private Duration randomizedTtl(Duration base) {
    long maxJitterMillis = properties.maxJitter().toMillis();
    long jitterMillis =
        maxJitterMillis == 0 ? 0 : ThreadLocalRandom.current().nextLong(maxJitterMillis + 1);
    return base.plusMillis(jitterMillis);
  }

  private Duration randomizedNullTtl(Duration baseNullTtl) {
    long maxJitterMillis = Math.min(properties.maxJitter().toMillis(), baseNullTtl.toMillis() / 2);
    long jitterMillis =
        maxJitterMillis <= 0 ? 0 : ThreadLocalRandom.current().nextLong(maxJitterMillis + 1);
    return baseNullTtl.plusMillis(jitterMillis);
  }

  private enum LookupState {
    HIT,
    NULL_HIT,
    MISS,
    ERROR
  }

  private record CacheLookup(LookupState state, Optional<ActivityService.ActivityDetail> detail) {}

  private void validate(CacheDocument document, Long expectedActivityId) {
    if (document == null
        || document.schemaVersion() != SCHEMA_VERSION
        || !validActivity(document.activity(), expectedActivityId)
        || document.positions() == null
        || document.positions().stream()
            .anyMatch(position -> !validPosition(position, document.activity()))) {
      throw new IllegalArgumentException("Activity detail cache document is invalid");
    }
  }

  private boolean validActivity(CachedActivity activity, Long expectedActivityId) {
    return activity != null
        && expectedActivityId.equals(activity.id())
        && activity.organizationId() != null
        && StringUtils.hasText(activity.title())
        && StringUtils.hasText(activity.description())
        && StringUtils.hasText(activity.location())
        && activity.registrationStartAt() != null
        && activity.registrationEndAt() != null
        && activity.activityStartAt() != null
        && activity.activityEndAt() != null
        && "PUBLISHED".equals(activity.status())
        && activity.createdBy() != null
        && activity.publishedAt() != null
        && activity.version() != null;
  }

  private boolean validPosition(CachedPosition position, CachedActivity activity) {
    if (position == null
        || position.id() == null
        || !activity.id().equals(position.activityId())
        || !activity.organizationId().equals(position.organizationId())
        || !StringUtils.hasText(position.name())
        || !StringUtils.hasText(position.description())
        || position.capacity() == null
        || position.capacity() < 1
        || !REGISTRATION_MODES.contains(position.registrationMode())
        || position.promotionTimeoutMinutes() == null
        || position.promotionTimeoutMinutes() < 30
        || position.promotionTimeoutMinutes() > 720
        || position.nextWaitlistSequence() == null
        || position.nextWaitlistSequence() < 1
        || !"ACTIVE".equals(position.status())
        || position.version() == null) {
      return false;
    }
    return (position.serviceStartAt() == null) == (position.serviceEndAt() == null)
        && (position.serviceStartAt() == null
            || position.serviceStartAt().isBefore(position.serviceEndAt()));
  }

  private record CacheDocument(
      int schemaVersion, CachedActivity activity, List<CachedPosition> positions) {

    private static CacheDocument from(ActivityService.ActivityDetail detail) {
      return new CacheDocument(
          SCHEMA_VERSION,
          CachedActivity.from(detail.activity()),
          detail.positions().stream().map(CachedPosition::from).toList());
    }

    private ActivityService.ActivityDetail toDetail() {
      return new ActivityService.ActivityDetail(
          activity.toEntity(), positions.stream().map(CachedPosition::toEntity).toList());
    }
  }

  private record CachedActivity(
      Long id,
      Long organizationId,
      String title,
      String description,
      String location,
      LocalDateTime registrationStartAt,
      LocalDateTime registrationEndAt,
      LocalDateTime freeCancelDeadlineAt,
      LocalDateTime activityStartAt,
      LocalDateTime activityEndAt,
      String status,
      Long createdBy,
      LocalDateTime publishedAt,
      LocalDateTime canceledAt,
      Integer version) {

    private static CachedActivity from(Activity activity) {
      return new CachedActivity(
          activity.getId(),
          activity.getOrganizationId(),
          activity.getTitle(),
          activity.getDescription(),
          activity.getLocation(),
          activity.getRegistrationStartAt(),
          activity.getRegistrationEndAt(),
          activity.getFreeCancelDeadlineAt(),
          activity.getActivityStartAt(),
          activity.getActivityEndAt(),
          activity.getStatus(),
          activity.getCreatedBy(),
          activity.getPublishedAt(),
          activity.getCanceledAt(),
          activity.getVersion());
    }

    private Activity toEntity() {
      Activity activity = new Activity();
      activity.setId(id);
      activity.setOrganizationId(organizationId);
      activity.setTitle(title);
      activity.setDescription(description);
      activity.setLocation(location);
      activity.setRegistrationStartAt(registrationStartAt);
      activity.setRegistrationEndAt(registrationEndAt);
      activity.setFreeCancelDeadlineAt(freeCancelDeadlineAt);
      activity.setActivityStartAt(activityStartAt);
      activity.setActivityEndAt(activityEndAt);
      activity.setStatus(status);
      activity.setCreatedBy(createdBy);
      activity.setPublishedAt(publishedAt);
      activity.setCanceledAt(canceledAt);
      activity.setVersion(version);
      return activity;
    }
  }

  private record CachedPosition(
      Long id,
      Long organizationId,
      Long activityId,
      String name,
      String description,
      Integer capacity,
      String registrationMode,
      Integer promotionTimeoutMinutes,
      LocalDateTime serviceStartAt,
      LocalDateTime serviceEndAt,
      String meetingLocation,
      Long nextWaitlistSequence,
      String status,
      Integer version) {

    private static CachedPosition from(ActivityPosition position) {
      return new CachedPosition(
          position.getId(),
          position.getOrganizationId(),
          position.getActivityId(),
          position.getName(),
          position.getDescription(),
          position.getCapacity(),
          position.getRegistrationMode(),
          position.getPromotionTimeoutMinutes(),
          position.getServiceStartAt(),
          position.getServiceEndAt(),
          position.getMeetingLocation(),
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
      position.setDescription(description);
      position.setCapacity(capacity);
      position.setRegistrationMode(registrationMode);
      position.setPromotionTimeoutMinutes(promotionTimeoutMinutes);
      position.setServiceStartAt(serviceStartAt);
      position.setServiceEndAt(serviceEndAt);
      position.setMeetingLocation(meetingLocation);
      position.setNextWaitlistSequence(nextWaitlistSequence);
      position.setStatus(status);
      position.setVersion(version);
      return position;
    }
  }
}

package com.volunteerflow.activity;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.volunteerflow.activity.ActivityRegistrationPolicyService.QuestionDefinition;
import com.volunteerflow.activity.ActivityRegistrationPolicyService.RegistrationForm;
import com.volunteerflow.infrastructure.redis.RedisKeyFactory;
import com.volunteerflow.infrastructure.redis.RedisKeyProperties;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.core.HashOperations;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;

@SuppressWarnings("unchecked")
class RegistrationFormCacheTest {

  private final StringRedisTemplate redis = mock(StringRedisTemplate.class);
  private final HashOperations<String, Object, Object> hashes = mock(HashOperations.class);
  private final ObjectMapper objectMapper = new ObjectMapper().registerModule(new JavaTimeModule());
  private final ActivityDetailCacheProperties properties =
      new ActivityDetailCacheProperties(Duration.ofMinutes(5), Duration.ofSeconds(60));
  private final RegistrationFormCache cache =
      new RegistrationFormCache(
          redis, objectMapper, new RedisKeyFactory(new RedisKeyProperties("test")), properties);

  @BeforeEach
  void exposeHashOperations() {
    when(redis.opsForHash()).thenReturn(hashes);
  }

  @Test
  void publishedFormRoundTripsThroughActivityHashWithAtomicPutExpireScriptAndO1Eviction() {
    RegistrationForm form = sampleForm();
    ArgumentCaptor<String> json = ArgumentCaptor.forClass(String.class);
    ArgumentCaptor<String> ttlMillis = ArgumentCaptor.forClass(String.class);

    when(hashes.get("volunteerflow:test:registration-form:10:v1", "30")).thenReturn(null);
    when(redis.execute(any(RedisScript.class), any(List.class), any(), any(), any()))
        .thenReturn(1L);
    RegistrationForm loaded =
        cache.getOrLoad(10L, 30L, () -> Optional.of(form)).orElseThrow();

    assertThat(loaded).isSameAs(form);
    verify(redis)
        .execute(
            any(RedisScript.class),
            org.mockito.ArgumentMatchers.eq(List.of("volunteerflow:test:registration-form:10:v1")),
            org.mockito.ArgumentMatchers.eq("30"),
            json.capture(),
            ttlMillis.capture());
    assertThat(Long.parseLong(ttlMillis.getValue()))
        .isBetween(Duration.ofMinutes(10).toMillis(), Duration.ofMinutes(11).toMillis());

    when(hashes.get("volunteerflow:test:registration-form:10:v1", "30")).thenReturn(json.getValue());
    RegistrationForm restored =
        cache
            .getOrLoad(
                10L,
                30L,
                () -> {
                  throw new AssertionError("Should hit Redis cache");
                })
            .orElseThrow();

    assertThat(restored.activity().getId()).isEqualTo(10L);
    assertThat(restored.position().getId()).isEqualTo(30L);
    assertThat(restored.questions()).hasSize(1);
    assertThat(restored.questions().get(0).options()).containsExactly("可以", "不可以");

    cache.evictActivity(10L);
    verify(redis).delete("volunteerflow:test:registration-form:10:v1");
  }

  @Test
  void singleflightCoalescesConcurrentColdFormLoads() throws Exception {
    when(hashes.get("volunteerflow:test:registration-form:10:v1", "30")).thenReturn(null);
    AtomicInteger dbLoads = new AtomicInteger();
    CountDownLatch entered = new CountDownLatch(1);
    CountDownLatch release = new CountDownLatch(1);
    CountDownLatch startWaiters = new CountDownLatch(1);
    ExecutorService pool = Executors.newFixedThreadPool(16);
    try {
      RegistrationForm form = sampleForm();
      Future<Optional<RegistrationForm>> leader =
          pool.submit(
              () ->
                  cache.getOrLoad(
                      10L,
                      30L,
                      () -> {
                        dbLoads.incrementAndGet();
                        entered.countDown();
                        try {
                          release.await(5, TimeUnit.SECONDS);
                        } catch (InterruptedException interrupted) {
                          Thread.currentThread().interrupt();
                        }
                        return Optional.of(form);
                      }));
      assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();

      List<Future<Optional<RegistrationForm>>> waiters = new ArrayList<>();
      for (int i = 0; i < 15; i++) {
        waiters.add(
            pool.submit(
                () -> {
                  startWaiters.await();
                  return cache.getOrLoad(
                      10L,
                      30L,
                      () -> {
                        dbLoads.incrementAndGet();
                        return Optional.of(form);
                      });
                }));
      }
      startWaiters.countDown();
      Thread.sleep(50);
      release.countDown();

      assertThat(leader.get(5, TimeUnit.SECONDS)).contains(form);
      for (var waiter : waiters) {
        assertThat(waiter.get(5, TimeUnit.SECONDS)).contains(form);
      }
      assertThat(dbLoads.get()).isEqualTo(1);
    } finally {
      pool.shutdownNow();
    }
  }

  @Test
  void redisOutageFallsBackCleanlyToDatabaseLoader() {
    when(hashes.get(anyString(), any())).thenThrow(new RedisConnectionFailureException("down"));
    RegistrationForm form = sampleForm();

    Optional<RegistrationForm> result = cache.getOrLoad(10L, 30L, () -> Optional.of(form));

    assertThat(result).contains(form);
  }

  private RegistrationForm sampleForm() {
    Activity activity = new Activity();
    activity.setId(10L);
    activity.setOrganizationId(20L);
    activity.setTitle("校园志愿服务");
    activity.setStatus("PUBLISHED");
    activity.setRegistrationStartAt(LocalDateTime.of(2026, 9, 1, 8, 0));
    activity.setRegistrationEndAt(LocalDateTime.of(2026, 9, 10, 18, 0));
    activity.setActivityStartAt(LocalDateTime.of(2026, 9, 12, 8, 0));
    activity.setActivityEndAt(LocalDateTime.of(2026, 9, 12, 18, 0));
    activity.setVersion(1);

    ActivityPosition position = new ActivityPosition();
    position.setId(30L);
    position.setOrganizationId(20L);
    position.setActivityId(10L);
    position.setName("引导岗");
    position.setCapacity(20);
    position.setRegistrationMode("FIRST_COME");
    position.setPromotionTimeoutMinutes(120);
    position.setNextWaitlistSequence(1L);
    position.setStatus("ACTIVE");
    position.setVersion(1);

    QuestionDefinition question =
        new QuestionDefinition("ACTIVITY", 100L, "SINGLE_CHOICE", "是否参加培训", true, List.of("可以", "不可以"), 1);
    return new RegistrationForm(activity, position, List.of(question));
  }
}

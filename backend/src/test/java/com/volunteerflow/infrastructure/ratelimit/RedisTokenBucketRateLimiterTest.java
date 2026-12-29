package com.volunteerflow.infrastructure.ratelimit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.volunteerflow.infrastructure.redis.RedisKeyFactory;
import com.volunteerflow.infrastructure.redis.RedisKeyProperties;
import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;

@SuppressWarnings({"rawtypes", "unchecked"})
class RedisTokenBucketRateLimiterTest {

  private final StringRedisTemplate redis = org.mockito.Mockito.mock(StringRedisTemplate.class);
  private final RedisTokenBucketRateLimiter limiter =
      new RedisTokenBucketRateLimiter(redis, new RedisKeyFactory(new RedisKeyProperties("test")));

  @Test
  void programmingFailureDoesNotTriggerStoreUnavailableFallback() {
    IllegalStateException failure = new IllegalStateException("invalid script wiring");
    when(redis.execute(any(RedisScript.class), anyList(), any(), any(), any(), any()))
        .thenThrow(failure);
    assertThatThrownBy(() -> limiter.evaluate("registration", "opaque", policy(3, 10)))
        .isSameAs(failure);
  }

  @Test
  void usesEnvironmentAwareBucketKeyAndTokenBucketArguments() {
    when(redis.execute(any(RedisScript.class), anyList(), any(), any(), any(), any()))
        .thenReturn(List.of(1L, 0L, 4L));

    RateLimitDecision decision =
        limiter.evaluate(
            "registration",
            "opaque-subject",
            new RateLimitProperties.Policy(3, Duration.ofSeconds(10), 5));

    assertThat(decision.allowed()).isTrue();
    assertThat(decision.retryAfterSeconds()).isZero();
    ArgumentCaptor<List<String>> keys = ArgumentCaptor.forClass(List.class);
    ArgumentCaptor<Object> args = ArgumentCaptor.forClass(Object.class);
    verify(redis)
        .execute(
            any(RedisScript.class),
            keys.capture(),
            args.capture(),
            args.capture(),
            args.capture(),
            args.capture());
    assertThat(keys.getValue())
        .containsExactly("volunteerflow:test:rate-limit-tb:registration:opaque-subject");
    assertThat(args.getAllValues().get(0)).isEqualTo("5");
    assertThat(Double.parseDouble(args.getAllValues().get(1).toString())).isEqualTo(0.0003d);
    assertThat(args.getAllValues().get(2)).isEqualTo("1");
    assertThat(Long.parseLong(args.getAllValues().get(3).toString())).isGreaterThanOrEqualTo(20_000L);
  }

  @Test
  void retryAfterRoundsUpFromMillisecondsAndIsNeverBelowOneSecond() {
    when(redis.execute(any(RedisScript.class), anyList(), any(), any(), any(), any()))
        .thenReturn(List.of(0L, 1L, 0L), List.of(0L, 1_001L, 0L));

    RateLimitDecision minimumRetry = limiter.evaluate("registration", "opaque", policy(3, 10));
    RateLimitDecision roundedRetry = limiter.evaluate("registration", "opaque", policy(3, 10));

    assertThat(minimumRetry.allowed()).isFalse();
    assertThat(minimumRetry.retryAfterSeconds()).isEqualTo(1L);
    assertThat(roundedRetry.allowed()).isFalse();
    assertThat(roundedRetry.retryAfterSeconds()).isEqualTo(2L);
  }

  @Test
  void malformedScriptReplyIsUnavailable() {
    when(redis.execute(any(RedisScript.class), anyList(), any(), any(), any(), any()))
        .thenReturn(null);

    assertThatThrownBy(() -> limiter.evaluate("registration", "opaque", policy(3, 10)))
        .isInstanceOf(RateLimitStoreUnavailableException.class)
        .hasMessage("Rate-limit store is unavailable");
  }

  @Test
  void redisConnectionFailureIsUnavailable() {
    when(redis.execute(any(RedisScript.class), anyList(), any(), any(), any(), any()))
        .thenThrow(new RedisConnectionFailureException("down"));

    assertThatThrownBy(() -> limiter.evaluate("registration", "opaque", policy(3, 10)))
        .isInstanceOf(RateLimitStoreUnavailableException.class)
        .hasCauseInstanceOf(RedisConnectionFailureException.class);
  }

  @Test
  void doesNotLeakActionSubjectOrKeyThroughExceptionText() {
    when(redis.execute(any(RedisScript.class), anyList(), any(), any(), any(), any()))
        .thenThrow(new RedisConnectionFailureException("down"));

    assertThatThrownBy(() -> limiter.evaluate("secret-action", "secret-subject", policy(3, 10)))
        .isInstanceOf(RateLimitStoreUnavailableException.class)
        .hasMessageNotContaining("secret-action")
        .hasMessageNotContaining("secret-subject")
        .hasMessageNotContaining("volunteerflow");
  }

  private RateLimitProperties.Policy policy(int limit, long seconds) {
    return new RateLimitProperties.Policy(limit, Duration.ofSeconds(seconds));
  }
}

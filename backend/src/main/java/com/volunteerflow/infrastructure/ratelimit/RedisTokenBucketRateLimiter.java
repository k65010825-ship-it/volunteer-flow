package com.volunteerflow.infrastructure.ratelimit;

import com.volunteerflow.infrastructure.redis.RedisKeyFactory;
import java.util.List;
import org.springframework.core.io.ClassPathResource;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.scripting.support.ResourceScriptSource;

/** Atomic Redis Hash + Lua token bucket rate limiter backed by Redis server TIME. */
public final class RedisTokenBucketRateLimiter implements RateLimitStore {

  private static final DefaultRedisScript<List> SCRIPT = script();

  private final StringRedisTemplate redis;
  private final RedisKeyFactory keys;

  public RedisTokenBucketRateLimiter(StringRedisTemplate redis, RedisKeyFactory keys) {
    this.redis = redis;
    this.keys = keys;
  }

  @Override
  public RateLimitDecision evaluate(
      String action, String subjectHash, RateLimitProperties.Policy policy) {
    requireText(action, "action");
    requireText(subjectHash, "subjectHash");
    String key = keys.key("rate-limit-tb", action + ":" + subjectHash);

    try {
      List<?> reply =
          redis.execute(
              SCRIPT,
              List.of(key),
              Integer.toString(policy.effectiveCapacity()),
              Double.toString(policy.refillRatePerMillis()),
              "1",
              Long.toString(policy.idleTtlMillis()));
      if (reply == null || reply.size() != 3) {
        throw new RateLimitStoreUnavailableException();
      }
      long allowedFlag = number(reply.get(0));
      long retryAfterMillis = number(reply.get(1));
      number(reply.get(2));
      if ((allowedFlag != 0L && allowedFlag != 1L) || retryAfterMillis < 0L) {
        throw new RateLimitStoreUnavailableException();
      }
      if (allowedFlag == 1L) {
        return new RateLimitDecision(true, 0L);
      }
      long retryAfterSeconds = Math.max(1L, (retryAfterMillis + 999L) / 1_000L);
      return new RateLimitDecision(false, retryAfterSeconds);
    } catch (DataAccessException exception) {
      throw new RateLimitStoreUnavailableException(exception);
    }
  }

  private static long number(Object value) {
    if (!(value instanceof Number number)) {
      throw new RateLimitStoreUnavailableException();
    }
    return number.longValue();
  }

  private static DefaultRedisScript<List> script() {
    DefaultRedisScript<List> script = new DefaultRedisScript<>();
    script.setScriptSource(
        new ResourceScriptSource(new ClassPathResource("redis/rate-limit-token-bucket.lua")));
    script.setResultType(List.class);
    return script;
  }

  private static void requireText(String value, String name) {
    if (value == null || value.isBlank()) {
      throw new IllegalArgumentException(name + " must not be blank");
    }
  }
}

package com.volunteerflow.activity;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.ConstructorBinding;

/** Runtime policy for the optional published-activity detail and registration-form Redis caches. */
@ConfigurationProperties(prefix = "volunteerflow.cache.activity-detail")
public record ActivityDetailCacheProperties(
    Duration ttl, Duration maxJitter, Duration nullTtl, Duration formTtl) {

  private static final Duration DEFAULT_NULL_TTL = Duration.ofSeconds(30);
  private static final Duration DEFAULT_FORM_TTL = Duration.ofMinutes(10);

  public ActivityDetailCacheProperties(Duration ttl, Duration maxJitter) {
    this(ttl, maxJitter, DEFAULT_NULL_TTL, DEFAULT_FORM_TTL);
  }

  @ConstructorBinding
  public ActivityDetailCacheProperties {
    if (ttl == null || ttl.isZero() || ttl.isNegative()) {
      throw new IllegalArgumentException(
          "volunteerflow.cache.activity-detail.ttl must be positive");
    }
    if (maxJitter == null || maxJitter.isNegative()) {
      throw new IllegalArgumentException(
          "volunteerflow.cache.activity-detail.max-jitter must not be negative");
    }
    nullTtl = nullTtl == null ? DEFAULT_NULL_TTL : nullTtl;
    if (nullTtl.isZero() || nullTtl.isNegative()) {
      throw new IllegalArgumentException(
          "volunteerflow.cache.activity-detail.null-ttl must be positive");
    }
    formTtl = formTtl == null ? DEFAULT_FORM_TTL : formTtl;
    if (formTtl.isZero() || formTtl.isNegative()) {
      throw new IllegalArgumentException(
          "volunteerflow.cache.activity-detail.form-ttl must be positive");
    }
  }
}

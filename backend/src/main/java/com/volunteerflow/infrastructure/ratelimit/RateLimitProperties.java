package com.volunteerflow.infrastructure.ratelimit;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Objects;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.ConstructorBinding;

@ConfigurationProperties(prefix = "volunteerflow.rate-limit")
public record RateLimitProperties(
    boolean enabled,
    String keySecret,
    LoginPolicies login,
    Policy register,
    Policy refresh,
    Policy registration,
    Policy registrationActivity,
    Policy promotionResponse,
    LocalLogin localLogin) {

  private static final Policy DEFAULT_REGISTER = new Policy(5, Duration.ofMinutes(5));
  private static final Policy DEFAULT_REFRESH = new Policy(30, Duration.ofMinutes(1));
  private static final Policy DEFAULT_REGISTRATION_ACTIVITY =
      new Policy(200, Duration.ofSeconds(1), 200);

  public RateLimitProperties(
      boolean enabled,
      String keySecret,
      LoginPolicies login,
      Policy register,
      Policy registration,
      Policy registrationActivity,
      Policy promotionResponse,
      LocalLogin localLogin) {
    this(
        enabled,
        keySecret,
        login,
        register,
        DEFAULT_REFRESH,
        registration,
        registrationActivity,
        promotionResponse,
        localLogin);
  }

  public RateLimitProperties(
      boolean enabled,
      String keySecret,
      LoginPolicies login,
      Policy registration,
      Policy registrationActivity,
      Policy promotionResponse,
      LocalLogin localLogin) {
    this(
        enabled,
        keySecret,
        login,
        DEFAULT_REGISTER,
        DEFAULT_REFRESH,
        registration,
        registrationActivity,
        promotionResponse,
        localLogin);
  }

  public RateLimitProperties(
      boolean enabled,
      String keySecret,
      LoginPolicies login,
      Policy registration,
      Policy promotionResponse,
      LocalLogin localLogin) {
    this(
        enabled,
        keySecret,
        login,
        DEFAULT_REGISTER,
        DEFAULT_REFRESH,
        registration,
        DEFAULT_REGISTRATION_ACTIVITY,
        promotionResponse,
        localLogin);
  }

  @ConstructorBinding
  public RateLimitProperties {
    keySecret = keySecret == null ? "" : keySecret;
    login = Objects.requireNonNull(login, "login must not be null");
    register = register == null ? DEFAULT_REGISTER : register;
    refresh = refresh == null ? DEFAULT_REFRESH : refresh;
    registration = Objects.requireNonNull(registration, "registration must not be null");
    registrationActivity =
        registrationActivity == null ? DEFAULT_REGISTRATION_ACTIVITY : registrationActivity;
    promotionResponse =
        Objects.requireNonNull(promotionResponse, "promotionResponse must not be null");
    localLogin = Objects.requireNonNull(localLogin, "localLogin must not be null");

    if (enabled && keySecret.getBytes(StandardCharsets.UTF_8).length < 32) {
      throw new IllegalArgumentException("keySecret must contain at least 32 UTF-8 bytes");
    }
    int largestLocalLimit =
        Math.max(
            Math.max(register.effectiveCapacity(), refresh.effectiveCapacity()),
            Math.max(login.ip().effectiveCapacity(), login.username().effectiveCapacity()));
    if (localLogin.maxEntries() < largestLocalLimit) {
      throw new IllegalArgumentException(
          "localLogin.maxEntries must cover the login, register, and refresh limits");
    }
  }

  public record Policy(int limit, Duration window, Integer burstCapacity) {
    public Policy(int limit, Duration window) {
      this(limit, window, null);
    }

    @ConstructorBinding
    public Policy {
      if (limit <= 0) {
        throw new IllegalArgumentException("limit must be positive");
      }
      if (window == null || window.compareTo(Duration.ofSeconds(1)) < 0) {
        throw new IllegalArgumentException("window must be at least one second");
      }
      if (burstCapacity != null && burstCapacity <= 0) {
        throw new IllegalArgumentException("burstCapacity must be positive");
      }
    }

    public int effectiveCapacity() {
      return burstCapacity != null ? burstCapacity : limit;
    }

    public double refillRatePerMillis() {
      return (double) limit / (double) window.toMillis();
    }

    public long idleTtlMillis() {
      long refillFullMillis = Math.round(Math.ceil(effectiveCapacity() / refillRatePerMillis()));
      return Math.max(window.toMillis() * 2L, refillFullMillis * 2L) + 1_000L;
    }
  }

  public record LoginPolicies(Policy ip, Policy username) {
    public LoginPolicies {
      ip = Objects.requireNonNull(ip, "ip policy must not be null");
      username = Objects.requireNonNull(username, "username policy must not be null");
    }
  }

  public record LocalLogin(int maxEntries, Duration cleanupInterval) {
    public LocalLogin {
      if (maxEntries <= 0) {
        throw new IllegalArgumentException("maxEntries must be positive");
      }
      if (cleanupInterval == null || cleanupInterval.compareTo(Duration.ofSeconds(1)) < 0) {
        throw new IllegalArgumentException("cleanupInterval must be at least one second");
      }
    }
  }
}

package com.volunteerflow.infrastructure.ratelimit;

import com.volunteerflow.infrastructure.metrics.PerformanceMetrics;
import java.util.Locale;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Applies endpoint-specific rate-limit policies without exposing raw subjects to Redis or logs. */
public final class RateLimitGuard {

  private static final Logger log = LoggerFactory.getLogger(RateLimitGuard.class);

  private final RateLimitProperties properties;
  private final RateLimitStore store;
  private final LocalLoginRateLimiter localLogin;
  private final RateLimitSubjectHasher hasher;
  private final PerformanceMetrics metrics;

  public RateLimitGuard(
      RateLimitProperties properties,
      RateLimitStore store,
      LocalLoginRateLimiter localLogin,
      RateLimitSubjectHasher hasher) {
    this(properties, store, localLogin, hasher, PerformanceMetrics.noop());
  }

  public RateLimitGuard(
      RateLimitProperties properties,
      RateLimitStore store,
      LocalLoginRateLimiter localLogin,
      RateLimitSubjectHasher hasher,
      PerformanceMetrics metrics) {
    this.properties = properties;
    this.store = store;
    this.localLogin = localLogin;
    this.hasher = hasher;
    this.metrics = metrics == null ? PerformanceMetrics.noop() : metrics;
  }

  public void checkRegister(String clientAddress) {
    if (!properties.enabled()) {
      return;
    }
    String ipHash = hasher.hash("register-ip", clientAddress);
    RateLimitDecision decision;
    try {
      decision = store.evaluate("register-ip", ipHash, properties.register());
      recordDecision("register-ip", "subject", decision);
    } catch (RateLimitStoreUnavailableException exception) {
      log.warn(
          "Rate-limit store unavailable; using bounded local register fallback; failureType={}",
          failureType(exception));
      decision = localLogin.evaluate("register-ip", ipHash, properties.register());
      metrics.recordRateLimit("register-ip", "subject", decision.allowed() ? "fallback" : "rejected");
    }
    rejectIfNecessary(decision);
  }

  public void checkRefresh(String clientAddress) {
    if (!properties.enabled()) {
      return;
    }
    String ipHash = hasher.hash("refresh-ip", clientAddress);
    RateLimitDecision decision;
    try {
      decision = store.evaluate("refresh-ip", ipHash, properties.refresh());
      recordDecision("refresh-ip", "subject", decision);
    } catch (RateLimitStoreUnavailableException exception) {
      log.warn(
          "Rate-limit store unavailable; using bounded local refresh fallback; failureType={}",
          failureType(exception));
      decision = localLogin.evaluate("refresh-ip", ipHash, properties.refresh());
      metrics.recordRateLimit("refresh-ip", "subject", decision.allowed() ? "fallback" : "rejected");
    }
    rejectIfNecessary(decision);
  }

  public void checkLogin(String clientAddress, String username) {
    if (!properties.enabled()) {
      return;
    }
    String normalizedUsername = username == null ? null : username.trim().toLowerCase(Locale.ROOT);
    String ipHash = hasher.hash("login-ip", clientAddress);
    String usernameHash = hasher.hash("login-username", normalizedUsername);
    RateLimitDecision ipDecision;
    RateLimitDecision usernameDecision;
    try {
      // Short-circuit on rejected IP so an abusive IP cannot burn another user's account bucket.
      ipDecision = store.evaluate("login-ip", ipHash, properties.login().ip());
      recordDecision("login-ip", "subject", ipDecision);
      if (!ipDecision.allowed()) {
        rejectIfNecessary(ipDecision);
      }
      usernameDecision =
          store.evaluate("login-username", usernameHash, properties.login().username());
      recordDecision("login-username", "subject", usernameDecision);
    } catch (RateLimitStoreUnavailableException exception) {
      log.warn(
          "Rate-limit store unavailable; using bounded local login fallback; failureType={}",
          failureType(exception));
      ipDecision = localLogin.evaluate("login-ip", ipHash, properties.login().ip());
      metrics.recordRateLimit("login-ip", "subject", ipDecision.allowed() ? "fallback" : "rejected");
      if (!ipDecision.allowed()) {
        rejectIfNecessary(ipDecision);
      }
      usernameDecision =
          localLogin.evaluate("login-username", usernameHash, properties.login().username());
      metrics.recordRateLimit(
          "login-username", "subject", usernameDecision.allowed() ? "fallback" : "rejected");
    }
    rejectIfNecessary(ipDecision, usernameDecision);
  }

  public void checkRegistration(long userId, long activityId) {
    if (!properties.enabled()) {
      return;
    }
    // Check per-user subject bucket first so an abusive user never drains the shared activity bucket.
    checkBusiness("registration", "subject", userId + ":" + activityId, properties.registration());
    checkBusiness(
        "registration-activity",
        "activity",
        Long.toString(activityId),
        properties.registrationActivity());
  }

  public void checkPromotionResponse(long userId, long offerId) {
    checkBusiness(
        "promotion-response",
        "subject",
        userId + ":" + offerId,
        properties.promotionResponse());
  }

  private void checkBusiness(
      String action, String tier, String rawSubject, RateLimitProperties.Policy policy) {
    if (!properties.enabled()) {
      return;
    }
    String subjectHash = hasher.hash(action, rawSubject);
    try {
      RateLimitDecision decision = store.evaluate(action, subjectHash, policy);
      recordDecision(action, tier, decision);
      rejectIfNecessary(decision);
    } catch (RateLimitStoreUnavailableException exception) {
      metrics.recordRateLimit(action, tier, "fallback");
      log.warn(
          "Rate-limit store unavailable; allowing business action: action={}, failureType={}",
          action,
          failureType(exception));
    }
  }

  private void recordDecision(String action, String tier, RateLimitDecision decision) {
    metrics.recordRateLimit(action, tier, decision.allowed() ? "allowed" : "rejected");
  }

  private static String failureType(RateLimitStoreUnavailableException exception) {
    Throwable failure = exception.getCause() == null ? exception : exception.getCause();
    return failure.getClass().getName();
  }

  private static void rejectIfNecessary(RateLimitDecision... decisions) {
    long retryAfterSeconds = 0;
    for (RateLimitDecision decision : decisions) {
      if (!decision.allowed()) {
        retryAfterSeconds = Math.max(retryAfterSeconds, decision.retryAfterSeconds());
      }
    }
    if (retryAfterSeconds > 0) {
      throw new RateLimitExceededException(retryAfterSeconds);
    }
  }
}

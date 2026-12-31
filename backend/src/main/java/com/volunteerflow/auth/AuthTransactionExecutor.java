package com.volunteerflow.auth;

import com.baomidou.mybatisplus.core.toolkit.IdWorker;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.volunteerflow.infrastructure.web.BusinessException;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.Objects;
import org.springframework.context.annotation.Profile;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Owns short database transactions for authentication flows so CPU-intensive BCrypt hashing never
 * holds HikariCP connections or row locks.
 */
@Service
@Profile("!test")
public class AuthTransactionExecutor {
  private final AppUserMapper userMapper;
  private final RefreshSessionMapper sessionMapper;
  private final AccessTokenIssuer accessTokenIssuer;
  private final RefreshTokenGenerator refreshTokenGenerator;
  private final Clock clock;

  public AuthTransactionExecutor(
      AppUserMapper userMapper,
      RefreshSessionMapper sessionMapper,
      AccessTokenIssuer accessTokenIssuer,
      RefreshTokenGenerator refreshTokenGenerator,
      Clock clock) {
    this.userMapper = userMapper;
    this.sessionMapper = sessionMapper;
    this.accessTokenIssuer = accessTokenIssuer;
    this.refreshTokenGenerator = refreshTokenGenerator;
    this.clock = clock;
  }

  @Transactional
  public AuthTokens commitRegister(
      RegisterRequest request, String passwordHash, String deviceName) {
    AppUser user = new AppUser();
    user.setId(IdWorker.getId());
    user.setUsername(request.username().trim());
    user.setPasswordHash(passwordHash);
    user.setRealName(request.realName().trim());
    user.setStudentNumber(request.studentNumber().trim());
    user.setContact(request.contact().trim());
    user.setStatus("ACTIVE");
    user.setPlatformRole("USER");
    user.setVersion(0);
    try {
      userMapper.insert(user);
    } catch (DuplicateKeyException exception) {
      if (hasUniqueKeyViolation(exception, "uk_app_user_username")) {
        throw new BusinessException(
            HttpStatus.CONFLICT, "USERNAME_ALREADY_EXISTS", "Username is already registered");
      }
      if (hasUniqueKeyViolation(exception, "uk_app_user_student_number")) {
        throw new BusinessException(
            HttpStatus.CONFLICT,
            "STUDENT_NUMBER_ALREADY_EXISTS",
            "Student number is already registered");
      }
      throw exception;
    }
    return createTokens(user, deviceName, null);
  }

  @Transactional
  public AuthTokens completeLogin(
      String username, String expectedPasswordHash, Integer expectedVersion, String deviceName) {
    // Re-lock and confirm credentials/status did not change while BCrypt ran outside the tx.
    AppUser user = userMapper.selectByUsernameForUpdate(username);
    if (user == null
        || !"ACTIVE".equals(user.getStatus())
        || !Objects.equals(user.getPasswordHash(), expectedPasswordHash)
        || !Objects.equals(user.getVersion(), expectedVersion)) {
      throw AuthService.invalidCredentials();
    }
    return createTokens(user, deviceName, null);
  }

  @Transactional
  public void commitPasswordChange(
      Long userId, int expectedVersion, String expectedPasswordHash, String encodedNewPassword) {
    AppUser user = userMapper.selectByIdForUpdate(userId);
    if (user == null || !"ACTIVE".equals(user.getStatus())) {
      throw new BusinessException(HttpStatus.UNAUTHORIZED, "INVALID_TOKEN", "User is unavailable");
    }
    int currentVersion = user.getVersion() == null ? 0 : user.getVersion();
    if (currentVersion != expectedVersion
        || currentVersion == Integer.MAX_VALUE
        || !Objects.equals(user.getPasswordHash(), expectedPasswordHash)
        || userMapper.updatePassword(userId, encodedNewPassword, currentVersion) != 1) {
      throw new BusinessException(
          HttpStatus.CONFLICT,
          "CREDENTIALS_CHANGED",
          "Credentials changed; retry after signing in");
    }
    sessionMapper.revokeAllForUser(
        userId, LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC));
  }

  @Transactional
  public RefreshOutcome rotateRefreshSession(String tokenHash, String deviceName) {
    // Discovery is non-locking. Every flow takes the user lock before any session write lock.
    RefreshSession discovered =
        sessionMapper.selectOne(
            Wrappers.<RefreshSession>lambdaQuery()
                .eq(RefreshSession::getTokenHash, tokenHash)
                .last("LIMIT 1"));
    if (discovered == null) {
      return new RefreshOutcome.Invalid();
    }
    AppUser user = userMapper.selectByIdForUpdate(discovered.getUserId());
    if (user == null || !"ACTIVE".equals(user.getStatus())) {
      return new RefreshOutcome.Invalid();
    }
    // Re-read current committed state after waiting for the user lock; never trust the snapshot.
    RefreshSession session = sessionMapper.selectByTokenHashForUpdate(tokenHash);
    if (session == null
        || !user.getId().equals(session.getUserId())
        || !tokenHash.equals(session.getTokenHash())) {
      return new RefreshOutcome.Invalid();
    }
    LocalDateTime now = LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC);
    Long familyId = effectiveFamilyId(session);
    if (session.getReplacedAt() != null) {
      // Return normally so Spring commits the family revocation instead of rolling back on 401.
      sessionMapper.revokeFamily(familyId, now);
      return new RefreshOutcome.ReuseRevoked();
    }
    if (session.getRevokedAt() != null || !session.getExpiresAt().isAfter(now)) {
      return new RefreshOutcome.Invalid();
    }
    if (sessionMapper.markReplaced(session.getId(), now) != 1) {
      return new RefreshOutcome.Invalid();
    }
    return new RefreshOutcome.Rotated(createTokens(user, deviceName, familyId));
  }

  @Transactional
  public void revokeSessionForLogout(Long currentUserId, String tokenHash) {
    RefreshSession session = sessionMapper.selectByTokenHashForUpdate(tokenHash);
    if (session == null || !session.getUserId().equals(currentUserId)) {
      return;
    }
    LocalDateTime now = LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC);
    if (session.getFamilyId() != null) {
      sessionMapper.revokeFamily(session.getFamilyId(), now);
      return;
    }
    if (session.getRevokedAt() == null) {
      session.setRevokedAt(now);
      sessionMapper.updateById(session);
    }
  }

  @Transactional
  public CurrentUser updateProfile(Long userId, UpdateProfileRequest request) {
    AppUser user = userMapper.selectByIdForUpdate(userId);
    if (user == null || !"ACTIVE".equals(user.getStatus())) {
      throw new BusinessException(HttpStatus.UNAUTHORIZED, "INVALID_TOKEN", "User is unavailable");
    }
    String realName = request.realName().trim();
    String contact = request.contact().trim();
    // Never persist a caller-controlled entity or rewrite credentials/role/version.
    userMapper.updateProfile(userId, realName, contact);
    user.setRealName(realName);
    user.setContact(contact);
    return CurrentUser.from(user);
  }

  private AuthTokens createTokens(AppUser user, String deviceName, Long existingFamilyId) {
    Instant now = clock.instant();
    LocalDateTime nowUtc = LocalDateTime.ofInstant(now, ZoneOffset.UTC);
    String refreshToken = refreshTokenGenerator.generate();
    Long sessionId = IdWorker.getId();
    RefreshSession session = new RefreshSession();
    session.setId(sessionId);
    session.setUserId(user.getId());
    session.setFamilyId(existingFamilyId != null ? existingFamilyId : sessionId);
    session.setTokenHash(AuthService.hash(refreshToken));
    session.setDeviceName(normalizeDeviceName(deviceName));
    session.setExpiresAt(LocalDateTime.ofInstant(now.plus(30, ChronoUnit.DAYS), ZoneOffset.UTC));
    session.setLastUsedAt(nowUtc);
    sessionMapper.insert(session);
    IssuedAccessToken accessToken = accessTokenIssuer.issue(user);
    return new AuthTokens(accessToken.value(), refreshToken, accessToken.expiresAt());
  }

  private static Long effectiveFamilyId(RefreshSession session) {
    return session.getFamilyId() != null ? session.getFamilyId() : session.getId();
  }

  private static boolean hasUniqueKeyViolation(DuplicateKeyException exception, String keyName) {
    for (Throwable cause = exception; cause != null; cause = cause.getCause()) {
      if (cause instanceof SQLException sql
          && sql.getErrorCode() == 1062
          && "23000".equals(sql.getSQLState())) {
        String message = sql.getMessage();
        return message != null
            && (message.contains("for key '" + keyName + "'")
                || message.contains("for key 'app_user." + keyName + "'"));
      }
    }
    return false;
  }

  private static String normalizeDeviceName(String deviceName) {
    if (deviceName == null) {
      return null;
    }
    String normalized = deviceName.trim();
    return normalized.length() <= 128 ? normalized : normalized.substring(0, 128);
  }

  public sealed interface RefreshOutcome {
    record Rotated(AuthTokens tokens) implements RefreshOutcome {}

    record ReuseRevoked() implements RefreshOutcome {}

    record Invalid() implements RefreshOutcome {}
  }
}

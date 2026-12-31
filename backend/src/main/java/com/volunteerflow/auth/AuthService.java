package com.volunteerflow.auth;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.volunteerflow.auth.AuthTransactionExecutor.RefreshOutcome;
import com.volunteerflow.infrastructure.web.BusinessException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.util.HexFormat;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpStatus;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Implements credential login and refresh-session rotation with token-family reuse detection.
 * Expensive BCrypt operations execute outside database transactions and row locks.
 */
@Service
@Profile("!test")
public class AuthService {
  private final AppUserMapper userMapper;
  private final PasswordEncoder passwordEncoder;
  private final AuthTransactionExecutor executor;

  public AuthService(
      AppUserMapper userMapper,
      RefreshSessionMapper sessionMapper,
      PasswordEncoder passwordEncoder,
      AccessTokenIssuer accessTokenIssuer,
      RefreshTokenGenerator refreshTokenGenerator,
      Clock clock) {
    this(
        userMapper,
        passwordEncoder,
        new AuthTransactionExecutor(
            userMapper, sessionMapper, accessTokenIssuer, refreshTokenGenerator, clock));
  }

  @Autowired
  public AuthService(
      AppUserMapper userMapper,
      PasswordEncoder passwordEncoder,
      AuthTransactionExecutor executor) {
    this.userMapper = userMapper;
    this.passwordEncoder = passwordEncoder;
    this.executor = executor;
  }

  public AuthTokens register(RegisterRequest request, String deviceName) {
    if (userMapper.selectCount(
            Wrappers.<AppUser>lambdaQuery().eq(AppUser::getUsername, request.username()))
        > 0) {
      throw new BusinessException(
          HttpStatus.CONFLICT, "USERNAME_ALREADY_EXISTS", "Username is already registered");
    }
    if (userMapper.selectCount(
            Wrappers.<AppUser>lambdaQuery().eq(AppUser::getStudentNumber, request.studentNumber()))
        > 0) {
      throw new BusinessException(
          HttpStatus.CONFLICT,
          "STUDENT_NUMBER_ALREADY_EXISTS",
          "Student number is already registered");
    }
    // Hash password outside the DB transaction so HikariCP connections are never held on BCrypt.
    String passwordHash = passwordEncoder.encode(request.password());
    return executor.commitRegister(request, passwordHash, deviceName);
  }

  public AuthTokens login(LoginRequest request, String deviceName) {
    // BCrypt accepts at most 72 bytes, not 72 Java characters. Keep login failures generic.
    if (request.password().getBytes(StandardCharsets.UTF_8).length > 72) {
      throw invalidCredentials();
    }
    // Read snapshot and run BCrypt outside any transaction or row lock.
    AppUser user = userMapper.selectByUsername(request.username());
    if (user == null
        || !"ACTIVE".equals(user.getStatus())
        || !passwordEncoder.matches(request.password(), user.getPasswordHash())) {
      throw invalidCredentials();
    }
    return executor.completeLogin(
        request.username(), user.getPasswordHash(), user.getVersion(), deviceName);
  }

  public AuthTokens refresh(String rawRefreshToken, String deviceName) {
    if (rawRefreshToken == null || rawRefreshToken.isBlank()) {
      throw invalidRefreshToken();
    }
    RefreshOutcome outcome = executor.rotateRefreshSession(hash(rawRefreshToken), deviceName);
    if (outcome instanceof RefreshOutcome.Rotated rotated) {
      return rotated.tokens();
    }
    // For ReuseRevoked, the family revocation transaction has already committed.
    throw invalidRefreshToken();
  }

  public void logout(Long currentUserId, String rawRefreshToken) {
    if (rawRefreshToken == null || rawRefreshToken.isBlank()) {
      return;
    }
    executor.revokeSessionForLogout(currentUserId, hash(rawRefreshToken));
  }

  @Transactional(readOnly = true)
  public CurrentUser me(Long userId) {
    AppUser user = userMapper.selectById(userId);
    if (user == null || !"ACTIVE".equals(user.getStatus())) {
      throw new BusinessException(HttpStatus.UNAUTHORIZED, "INVALID_TOKEN", "User is unavailable");
    }
    return CurrentUser.from(user);
  }

  public CurrentUser updateProfile(Long userId, UpdateProfileRequest request) {
    return executor.updateProfile(userId, request);
  }

  public void changePassword(Long userId, ChangePasswordRequest request) {
    AppUser user = userMapper.selectById(userId);
    if (user == null || !"ACTIVE".equals(user.getStatus())) {
      throw new BusinessException(HttpStatus.UNAUTHORIZED, "INVALID_TOKEN", "User is unavailable");
    }
    String currentPassword = request.currentPassword();
    if (currentPassword.getBytes(StandardCharsets.UTF_8).length > 72
        || !passwordEncoder.matches(currentPassword, user.getPasswordHash())) {
      throw new BusinessException(
          HttpStatus.BAD_REQUEST, "INVALID_CURRENT_PASSWORD", "Current password is incorrect");
    }
    String newPassword = request.newPassword();
    if (passwordEncoder.matches(newPassword, user.getPasswordHash())) {
      throw new BusinessException(
          HttpStatus.BAD_REQUEST, "PASSWORD_UNCHANGED", "Choose a different password");
    }
    int version = user.getVersion() == null ? 0 : user.getVersion();
    if (version == Integer.MAX_VALUE) {
      throw new BusinessException(
          HttpStatus.CONFLICT,
          "CREDENTIALS_CHANGED",
          "Credentials changed; retry after signing in");
    }
    String encodedNewPassword = passwordEncoder.encode(newPassword);
    executor.commitPasswordChange(userId, version, user.getPasswordHash(), encodedNewPassword);
  }

  static String hash(String token) {
    try {
      // Refresh tokens are bearer credentials, so only their digest is persisted.
      return HexFormat.of()
          .formatHex(
              MessageDigest.getInstance("SHA-256").digest(token.getBytes(StandardCharsets.UTF_8)));
    } catch (NoSuchAlgorithmException exception) {
      throw new IllegalStateException("SHA-256 is unavailable", exception);
    }
  }

  static BusinessException invalidCredentials() {
    return new BusinessException(
        HttpStatus.UNAUTHORIZED, "INVALID_CREDENTIALS", "Username or password is incorrect");
  }

  static BusinessException invalidRefreshToken() {
    return new BusinessException(
        HttpStatus.UNAUTHORIZED, "INVALID_REFRESH_TOKEN", "Refresh token is invalid or expired");
  }
}

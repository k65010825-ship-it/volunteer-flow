package com.volunteerflow.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.volunteerflow.infrastructure.web.BusinessException;
import java.sql.Connection;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import javax.sql.DataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.transaction.annotation.AnnotationTransactionAttributeSource;
import org.springframework.transaction.interceptor.TransactionInterceptor;
import org.springframework.transaction.support.TransactionSynchronizationManager;

class AuthServiceTest {
  private final AppUserMapper userMapper = mock(AppUserMapper.class);
  private final RefreshSessionMapper sessionMapper = mock(RefreshSessionMapper.class);
  private final Clock clock = Clock.fixed(Instant.parse("2026-09-14T08:00:00Z"), ZoneOffset.UTC);
  private final AccessTokenIssuer accessTokenIssuer =
      user ->
          new IssuedAccessToken(
              "access-for-" + user.getUsername(), clock.instant().plusSeconds(1800));
  private final RefreshTokenGenerator refreshTokenGenerator = mock(RefreshTokenGenerator.class);
  private AuthService authService;

  @BeforeEach
  void setUp() {
    authService =
        new AuthService(
            userMapper,
            sessionMapper,
            new BCryptPasswordEncoder(4),
            accessTokenIssuer,
            refreshTokenGenerator,
            clock);
  }

  @Test
  void loginRejectsOversizedUtf8WithoutQueryingAccount() {
    assertThat(catchLoginFailure("student1", "密".repeat(25)).code())
        .isEqualTo("INVALID_CREDENTIALS");
    verify(userMapper, never()).selectByUsername(any());
    verify(userMapper, never()).selectByUsernameForUpdate(any());
    verify(sessionMapper, never()).insert(any(RefreshSession.class));
  }

  @Test
  void registrationAlwaysCreatesOrdinaryUserAndStartsTokenFamily() {
    when(userMapper.selectCount(any())).thenReturn(0L, 0L);
    when(refreshTokenGenerator.generate()).thenReturn("refresh-secret");

    AuthTokens tokens =
        authService.register(
            new RegisterRequest(
                "student1", "Strong-password-123", "张三", "20260001", "student@example.test"),
            "Chrome");

    ArgumentCaptor<AppUser> userCaptor = ArgumentCaptor.forClass(AppUser.class);
    verify(userMapper).insert(userCaptor.capture());
    assertThat(userCaptor.getValue().getPlatformRole()).isEqualTo("USER");
    assertThat(userCaptor.getValue().getStatus()).isEqualTo("ACTIVE");
    ArgumentCaptor<RefreshSession> sessionCaptor = ArgumentCaptor.forClass(RefreshSession.class);
    verify(sessionMapper).insert(sessionCaptor.capture());
    assertThat(sessionCaptor.getValue().getFamilyId()).isEqualTo(sessionCaptor.getValue().getId());
    assertThat(tokens.accessToken()).isEqualTo("access-for-student1");
  }

  @Test
  void rejectsDuplicateUsername() {
    when(userMapper.selectCount(any())).thenReturn(1L);
    var request =
        new RegisterRequest("student1", "Strong-password-123", "张三", "20260001", "contact");

    assertThatThrownBy(() -> authService.register(request, null))
        .isInstanceOfSatisfying(
            BusinessException.class,
            ex -> assertThat(ex.status()).isEqualTo(HttpStatus.CONFLICT));
  }

  @Test
  void unknownUserAndWrongPasswordUseSameFailure() {
    when(userMapper.selectByUsername(any())).thenReturn(null);
    var unknown = catchLoginFailure("missing", "password");

    AppUser existing = activeUser("student1", new BCryptPasswordEncoder(4).encode("correct"));
    when(userMapper.selectByUsername(any())).thenReturn(existing);
    var wrong = catchLoginFailure("student1", "wrong");

    assertThat(unknown.code()).isEqualTo("INVALID_CREDENTIALS");
    assertThat(wrong.code()).isEqualTo(unknown.code());
    assertThat(wrong.getMessage()).isEqualTo(unknown.getMessage());
    verify(userMapper, never()).selectByUsernameForUpdate(any());
  }

  @Test
  void disabledUserCannotLogin() {
    AppUser user = activeUser("student1", new BCryptPasswordEncoder(4).encode("correct"));
    user.setStatus("DISABLED");
    when(userMapper.selectByUsername(any())).thenReturn(user);

    assertThat(catchLoginFailure("student1", "correct").code()).isEqualTo("INVALID_CREDENTIALS");
    verify(userMapper, never()).selectByUsernameForUpdate(any());
  }

  @Test
  void loginRejectsWhenPasswordChangesBetweenSnapshotAndLock() {
    String oldHash = new BCryptPasswordEncoder(4).encode("correct");
    AppUser snapshot = activeUser("student1", oldHash);
    snapshot.setVersion(0);
    AppUser changed = activeUser("student1", new BCryptPasswordEncoder(4).encode("new-pass"));
    changed.setVersion(1);
    when(userMapper.selectByUsername("student1")).thenReturn(snapshot);
    when(userMapper.selectByUsernameForUpdate("student1")).thenReturn(changed);

    assertThat(catchLoginFailure("student1", "correct").code()).isEqualTo("INVALID_CREDENTIALS");
    verify(sessionMapper, never()).insert(any(RefreshSession.class));
  }

  @Test
  void loginStoresOnlyRefreshTokenHash() {
    AppUser user = activeUser("student1", new BCryptPasswordEncoder(4).encode("correct"));
    when(userMapper.selectByUsername("student1")).thenReturn(user);
    when(userMapper.selectByUsernameForUpdate("student1")).thenReturn(user);
    when(refreshTokenGenerator.generate()).thenReturn("refresh-secret");

    AuthTokens tokens = authService.login(new LoginRequest("student1", "correct"), "x".repeat(200));

    ArgumentCaptor<RefreshSession> captor = ArgumentCaptor.forClass(RefreshSession.class);
    verify(sessionMapper).insert(captor.capture());
    assertThat(captor.getValue().getTokenHash()).hasSize(64).doesNotContain("refresh-secret");
    assertThat(captor.getValue().getFamilyId()).isEqualTo(captor.getValue().getId());
    assertThat(captor.getValue().getDeviceName()).hasSize(128);
    assertThat(tokens.refreshToken()).isEqualTo("refresh-secret");
  }

  @Test
  void bcryptExecutesOutsideDatabaseTransactionForRegisterLoginAndPasswordChange() throws Exception {
    PasswordEncoder verifyingEncoder =
        new PasswordEncoder() {
          private final BCryptPasswordEncoder delegate = new BCryptPasswordEncoder(4);

          @Override
          public String encode(CharSequence rawPassword) {
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
            return delegate.encode(rawPassword);
          }

          @Override
          public boolean matches(CharSequence rawPassword, String encodedPassword) {
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
            return delegate.matches(rawPassword, encodedPassword);
          }
        };

    DataSource dataSource = mock(DataSource.class);
    Connection connection = mock(Connection.class);
    when(dataSource.getConnection()).thenReturn(connection);
    when(connection.getAutoCommit()).thenReturn(true);
    AuthTransactionExecutor proxiedExecutor =
        transactionalExecutor(new DataSourceTransactionManager(dataSource));
    AuthService service = new AuthService(userMapper, verifyingEncoder, proxiedExecutor);

    when(userMapper.selectCount(any())).thenReturn(0L, 0L);
    when(refreshTokenGenerator.generate()).thenReturn("r1", "r2");
    service.register(
        new RegisterRequest("u1", "Strong-password-123", "张三", "20260001", "c@example.test"),
        "Chrome");

    AppUser user = activeUser("u1", new BCryptPasswordEncoder(4).encode("Strong-password-123"));
    user.setVersion(0);
    when(userMapper.selectByUsername("u1")).thenReturn(user);
    when(userMapper.selectByUsernameForUpdate("u1")).thenReturn(user);
    service.login(new LoginRequest("u1", "Strong-password-123"), "Chrome");

    when(userMapper.selectById(1L)).thenReturn(user);
    when(userMapper.selectByIdForUpdate(1L)).thenReturn(user);
    when(userMapper.updatePassword(eq(1L), any(), eq(0))).thenReturn(1);
    service.changePassword(
        1L, new ChangePasswordRequest("Strong-password-123", "New-Strong-pass-456"));
  }

  @Test
  void refreshRotatesWithinSameFamilyAndReplayingReplacedTokenCommitsFamilyRevocation()
      throws Exception {
    AppUser user = activeUser("student1", "unused");
    RefreshSession original = activeSession("old-refresh", user.getId(), 100L);
    LocalDateTime nowUtc = LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC);

    DataSource dataSource = mock(DataSource.class);
    Connection connection = mock(Connection.class);
    when(dataSource.getConnection()).thenReturn(connection);
    when(connection.getAutoCommit()).thenReturn(true);
    AuthService transactionalAuth =
        new AuthService(
            userMapper,
            new BCryptPasswordEncoder(4),
            transactionalExecutor(new DataSourceTransactionManager(dataSource)));

    when(sessionMapper.selectOne(any())).thenReturn(original);
    when(sessionMapper.selectByTokenHashForUpdate(AuthService.hash("old-refresh")))
        .thenReturn(original);
    when(userMapper.selectByIdForUpdate(user.getId())).thenReturn(user);
    when(sessionMapper.markReplaced(original.getId(), nowUtc)).thenReturn(1);
    when(refreshTokenGenerator.generate()).thenReturn("new-refresh");

    AuthTokens tokens = transactionalAuth.refresh("old-refresh", "Chrome");

    assertThat(tokens.refreshToken()).isEqualTo("new-refresh");
    verify(sessionMapper).markReplaced(original.getId(), nowUtc);
    ArgumentCaptor<RefreshSession> insertedCaptor = ArgumentCaptor.forClass(RefreshSession.class);
    verify(sessionMapper).insert(insertedCaptor.capture());
    assertThat(insertedCaptor.getValue().getId()).isNotEqualTo(original.getId());
    assertThat(insertedCaptor.getValue().getFamilyId()).isEqualTo(100L);
    assertThat(insertedCaptor.getValue().getTokenHash()).isEqualTo(AuthService.hash("new-refresh"));
    assertThat(insertedCaptor.getValue().getReplacedAt()).isNull();
    verify(connection).commit();

    // Now simulate replay of the replaced old token: must revoke family AND commit before 401.
    original.setReplacedAt(nowUtc);
    assertThatThrownBy(() -> transactionalAuth.refresh("old-refresh", "Chrome"))
        .isInstanceOfSatisfying(
            BusinessException.class,
            ex -> {
              assertThat(ex.status()).isEqualTo(HttpStatus.UNAUTHORIZED);
              assertThat(ex.code()).isEqualTo("INVALID_REFRESH_TOKEN");
            });
    verify(sessionMapper).revokeFamily(100L, nowUtc);
    verify(connection, org.mockito.Mockito.times(2)).commit();
    verify(connection, never()).rollback();
  }

  @Test
  void logoutRevokesEntireTokenFamilyOwnedByCurrentUser() {
    RefreshSession session = activeSession("current-refresh", 1L, 777L);
    when(sessionMapper.selectByTokenHashForUpdate(AuthService.hash("current-refresh")))
        .thenReturn(session);

    authService.logout(1L, "current-refresh");

    verify(sessionMapper)
        .revokeFamily(777L, LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC));
    verify(userMapper, never()).selectById(any());
  }

  @Test
  void logoutDoesNotRevokeAnotherUsersSession() {
    RefreshSession session = activeSession("other-refresh", 2L, 888L);
    when(sessionMapper.selectByTokenHashForUpdate(AuthService.hash("other-refresh")))
        .thenReturn(session);

    authService.logout(1L, "other-refresh");

    verify(sessionMapper, never()).revokeFamily(any(), any());
    verify(sessionMapper, never()).updateById(any(RefreshSession.class));
  }

  @Test
  void meReturnsActiveCurrentUserAndRejectsDisabledUser() {
    AppUser user = activeUser("student1", "unused");
    user.setRealName("张三");
    user.setStudentNumber("20260001");
    user.setContact("student@example.test");
    when(userMapper.selectById(1L)).thenReturn(user);

    CurrentUser currentUser = authService.me(1L);

    assertThat(currentUser.username()).isEqualTo("student1");
    user.setStatus("DISABLED");
    assertThatThrownBy(() -> authService.me(1L))
        .isInstanceOfSatisfying(
            BusinessException.class,
            ex -> assertThat(ex.status()).isEqualTo(HttpStatus.UNAUTHORIZED));
  }

  private AuthTransactionExecutor transactionalExecutor(DataSourceTransactionManager manager) {
    AuthTransactionExecutor target =
        new AuthTransactionExecutor(
            userMapper, sessionMapper, accessTokenIssuer, refreshTokenGenerator, clock);
    ProxyFactory factory = new ProxyFactory(target);
    factory.setProxyTargetClass(true);
    factory.addAdvice(
        new TransactionInterceptor(manager, new AnnotationTransactionAttributeSource()));
    return (AuthTransactionExecutor) factory.getProxy();
  }

  private BusinessException catchLoginFailure(String username, String password) {
    return org.assertj.core.api.Assertions.catchThrowableOfType(
        () -> authService.login(new LoginRequest(username, password), null),
        BusinessException.class);
  }

  private static AppUser activeUser(String username, String passwordHash) {
    AppUser user = new AppUser();
    user.setId(1L);
    user.setUsername(username);
    user.setPasswordHash(passwordHash);
    user.setStatus("ACTIVE");
    user.setPlatformRole("USER");
    return user;
  }

  private RefreshSession activeSession(String rawToken, Long userId, Long familyId) {
    RefreshSession session = new RefreshSession();
    session.setId(10L);
    session.setFamilyId(familyId);
    session.setUserId(userId);
    session.setTokenHash(AuthService.hash(rawToken));
    session.setExpiresAt(LocalDateTime.ofInstant(clock.instant().plusSeconds(3600), ZoneOffset.UTC));
    return session;
  }
}

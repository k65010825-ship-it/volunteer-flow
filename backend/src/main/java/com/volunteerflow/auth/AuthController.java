package com.volunteerflow.auth;

import com.volunteerflow.infrastructure.ratelimit.RateLimitGuard;
import com.volunteerflow.infrastructure.web.ApiResponse;
import com.volunteerflow.infrastructure.web.BusinessException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseCookie;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.CookieValue;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@Profile("!test")
@RequestMapping("/api/v1/auth")
public class AuthController {
  private final AuthService authService;
  private final RateLimitGuard rateLimits;
  private final boolean secureCookie;

  public AuthController(
      AuthService authService,
      RateLimitGuard rateLimits,
      @Value("${volunteerflow.auth.secure-cookie:false}") boolean secureCookie) {
    this.authService = authService;
    this.rateLimits = rateLimits;
    this.secureCookie = secureCookie;
  }

  @PostMapping("/register")
  public ResponseEntity<ApiResponse<AccessTokenResponse>> register(
      @Valid @RequestBody RegisterRequest request,
      @RequestHeader(value = "User-Agent", required = false) String deviceName,
      HttpServletRequest servletRequest) {
    rateLimits.checkRegister(servletRequest.getRemoteAddr());
    requireNewPasswordByteLimit(request.password());
    return response(authService.register(request, deviceName), HttpStatus.CREATED);
  }

  @PostMapping("/login")
  public ResponseEntity<ApiResponse<AccessTokenResponse>> login(
      @Valid @RequestBody LoginRequest request,
      @RequestHeader(value = "User-Agent", required = false) String deviceName,
      HttpServletRequest servletRequest) {
    rateLimits.checkLogin(servletRequest.getRemoteAddr(), request.username());
    return response(authService.login(request, deviceName), HttpStatus.OK);
  }

  @PostMapping("/refresh")
  public ResponseEntity<ApiResponse<AccessTokenResponse>> refresh(
      @CookieValue(value = "refresh_token", required = false) String refreshToken,
      @RequestHeader(value = "User-Agent", required = false) String deviceName,
      HttpServletRequest servletRequest) {
    rateLimits.checkRefresh(servletRequest.getRemoteAddr());
    return response(authService.refresh(refreshToken, deviceName), HttpStatus.OK);
  }

  @PostMapping("/logout")
  public ResponseEntity<Void> logout(
      @AuthenticationPrincipal CurrentUser currentUser,
      @CookieValue(value = "refresh_token", required = false) String refreshToken) {
    authService.logout(currentUser.id(), refreshToken);
    return ResponseEntity.noContent()
        .header(HttpHeaders.SET_COOKIE, clearRefreshCookie().toString())
        .build();
  }

  @GetMapping("/me")
  public ApiResponse<CurrentUser> me(@AuthenticationPrincipal CurrentUser currentUser) {
    return ApiResponse.of(authService.me(currentUser.id()));
  }

  @PutMapping("/me")
  public ApiResponse<CurrentUser> updateProfile(
      @AuthenticationPrincipal CurrentUser currentUser,
      @Valid @RequestBody UpdateProfileRequest request) {
    return ApiResponse.of(authService.updateProfile(currentUser.id(), request));
  }

  @PostMapping("/password")
  public ResponseEntity<Void> changePassword(
      @AuthenticationPrincipal CurrentUser currentUser,
      @Valid @RequestBody ChangePasswordRequest request) {
    requireNewPasswordByteLimit(request.newPassword());
    authService.changePassword(currentUser.id(), request);
    return ResponseEntity.noContent()
        .header(HttpHeaders.SET_COOKIE, clearRefreshCookie().toString())
        .build();
  }

  /** Character constraints are handled by @Valid; BCrypt additionally limits UTF-8 bytes. */
  private static void requireNewPasswordByteLimit(String password) {
    if (password.getBytes(StandardCharsets.UTF_8).length > 72) {
      throw new BusinessException(
          HttpStatus.BAD_REQUEST,
          "INVALID_NEW_PASSWORD",
          "New password must contain 12 to 72 characters and at most 72 UTF-8 bytes");
    }
  }

  private ResponseEntity<ApiResponse<AccessTokenResponse>> response(
      AuthTokens tokens, HttpStatus status) {
    ResponseCookie cookie =
        ResponseCookie.from("refresh_token", tokens.refreshToken())
            .httpOnly(true)
            .secure(secureCookie)
            .sameSite("Lax")
            .path("/api/v1/auth")
            .maxAge(Duration.ofDays(30))
            .build();
    return ResponseEntity.status(status)
        .header(HttpHeaders.SET_COOKIE, cookie.toString())
        .body(
            ApiResponse.of(
                new AccessTokenResponse(tokens.accessToken(), tokens.accessTokenExpiresAt())));
  }

  private ResponseCookie clearRefreshCookie() {
    return ResponseCookie.from("refresh_token", "")
        .httpOnly(true)
        .secure(secureCookie)
        .sameSite("Lax")
        .path("/api/v1/auth")
        .maxAge(Duration.ZERO)
        .build();
  }

  public record AccessTokenResponse(String accessToken, Instant expiresAt) {}
}

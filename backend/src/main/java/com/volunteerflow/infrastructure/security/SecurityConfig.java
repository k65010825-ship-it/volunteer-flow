package com.volunteerflow.infrastructure.security;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.security.config.Customizer;
import org.springframework.security.config.annotation.method.configuration.EnableMethodSecurity;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.util.matcher.AntPathRequestMatcher;
import org.springframework.security.web.util.matcher.OrRequestMatcher;
import org.springframework.security.web.util.matcher.RequestMatcher;

@Configuration
@EnableMethodSecurity
public class SecurityConfig {

  @Bean
  SecurityFilterChain securityFilterChain(
      HttpSecurity http,
      Environment environment,
      ObjectProvider<JwtDecoder> jwtDecoderProvider,
      ObjectProvider<DatabaseJwtAuthenticationConverter> converterProvider)
      throws Exception {
    Integer managementPort = environment.getProperty("management.server.port", Integer.class);
    Integer serverPort = environment.getProperty("server.port", Integer.class, 8080);
    boolean dedicatedManagementPort =
        managementPort != null && managementPort > 0 && !managementPort.equals(serverPort);

    http.csrf(csrf -> csrf.disable())
        .cors(Customizer.withDefaults())
        .formLogin(form -> form.disable())
        .httpBasic(basic -> basic.disable())
        .sessionManagement(
            session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
        .exceptionHandling(
            exceptions ->
                exceptions.authenticationEntryPoint(
                    (request, response, exception) ->
                        response.sendError(HttpStatus.UNAUTHORIZED.value())))
        .authorizeHttpRequests(
            authorize -> {
              if (environment.matchesProfiles("acceptance")) {
                authorize
                    .requestMatchers(HttpMethod.GET, "/api/v1/acceptance/identity")
                    .permitAll();
              }
              if (dedicatedManagementPort) {
                authorize
                    .requestMatchers(internalManagementEndpoints(managementPort))
                    .permitAll();
              }
              authorize
                  .requestMatchers(
                      "/actuator/health",
                      "/actuator/health/**",
                      "/api/v1/auth/register",
                      "/api/v1/auth/login",
                      "/api/v1/auth/refresh")
                  .permitAll()
                  .requestMatchers("/actuator/**")
                  .hasRole("PLATFORM_ADMIN")
                  .anyRequest()
                  .authenticated();
            });
    JwtDecoder jwtDecoder = jwtDecoderProvider.getIfAvailable();
    DatabaseJwtAuthenticationConverter converter = converterProvider.getIfAvailable();
    if (jwtDecoder != null && converter != null) {
      http.oauth2ResourceServer(
          resourceServer ->
              resourceServer.jwt(
                  jwt -> jwt.decoder(jwtDecoder).jwtAuthenticationConverter(converter)));
    }
    return http.build();
  }

  private static RequestMatcher internalManagementEndpoints(int managementPort) {
    RequestMatcher paths =
        new OrRequestMatcher(
            new AntPathRequestMatcher("/actuator/health"),
            new AntPathRequestMatcher("/actuator/health/**"),
            new AntPathRequestMatcher("/actuator/prometheus"),
            new AntPathRequestMatcher("/actuator/metrics"),
            new AntPathRequestMatcher("/actuator/metrics/**"));
    // Socket-level localPort cannot be spoofed via Host or X-Forwarded-Port headers.
    return request -> request.getLocalPort() == managementPort && paths.matches(request);
  }
}

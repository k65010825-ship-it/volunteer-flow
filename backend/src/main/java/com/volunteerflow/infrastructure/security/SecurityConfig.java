package com.volunteerflow.infrastructure.security;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.volunteerflow.infrastructure.web.RequestIdFilter;
import java.nio.charset.StandardCharsets;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ProblemDetail;
import org.springframework.http.converter.json.ProblemDetailJacksonMixin;
import org.springframework.security.config.Customizer;
import org.springframework.security.config.annotation.method.configuration.EnableMethodSecurity;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.server.resource.web.BearerTokenAuthenticationEntryPoint;
import org.springframework.security.web.AuthenticationEntryPoint;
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
      ObjectProvider<DatabaseJwtAuthenticationConverter> converterProvider,
      ObjectProvider<ObjectMapper> objectMapperProvider)
      throws Exception {
    Integer managementPort = environment.getProperty("management.server.port", Integer.class);
    Integer serverPort = environment.getProperty("server.port", Integer.class, 8080);
    boolean dedicatedManagementPort =
        managementPort != null && managementPort > 0 && !managementPort.equals(serverPort);
    ObjectMapper objectMapper =
        objectMapperProvider.getIfAvailable(SecurityConfig::problemDetailObjectMapper);
    AuthenticationEntryPoint unauthorizedEntryPoint = unauthorizedEntryPoint(objectMapper);

    http.csrf(csrf -> csrf.disable())
        .cors(Customizer.withDefaults())
        .formLogin(form -> form.disable())
        .httpBasic(basic -> basic.disable())
        .sessionManagement(
            session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
        .exceptionHandling(
            exceptions -> exceptions.authenticationEntryPoint(unauthorizedEntryPoint))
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
      BearerTokenAuthenticationEntryPoint bearerEntryPoint =
          new BearerTokenAuthenticationEntryPoint();
      http.oauth2ResourceServer(
          resourceServer ->
              resourceServer
                  .authenticationEntryPoint(
                      (request, response, exception) -> {
                        bearerEntryPoint.commence(request, response, exception);
                        unauthorizedEntryPoint.commence(request, response, exception);
                      })
                  .jwt(jwt -> jwt.decoder(jwtDecoder).jwtAuthenticationConverter(converter)));
    }
    return http.build();
  }

  private static AuthenticationEntryPoint unauthorizedEntryPoint(ObjectMapper objectMapper) {
    return (request, response, exception) -> {
      ProblemDetail body =
          ProblemDetail.forStatusAndDetail(HttpStatus.UNAUTHORIZED, "Authentication required");
      body.setProperty("code", "UNAUTHORIZED");
      body.setProperty("requestId", request.getAttribute(RequestIdFilter.ATTRIBUTE_NAME));
      response.setStatus(HttpStatus.UNAUTHORIZED.value());
      response.setCharacterEncoding(StandardCharsets.UTF_8.name());
      response.setContentType(MediaType.APPLICATION_PROBLEM_JSON_VALUE);
      objectMapper.writeValue(response.getWriter(), body);
    };
  }

  private static ObjectMapper problemDetailObjectMapper() {
    ObjectMapper mapper = new ObjectMapper();
    mapper.addMixIn(ProblemDetail.class, ProblemDetailJacksonMixin.class);
    return mapper;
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

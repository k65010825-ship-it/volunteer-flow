package com.volunteerflow.infrastructure.security;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;

@ActiveProfiles("test")
@SpringBootTest
@AutoConfigureMockMvc
class SecurityConfigTest {

  @Autowired private MockMvc mvc;

  @Test
  void readinessEndpointIsPublicAndDoesNotDependOnRedis() throws Exception {
    mvc.perform(get("/actuator/health/readiness")).andExpect(status().isOk());
  }

  @Test
  void applicationEndpointsRequireAuthentication() throws Exception {
    mvc.perform(get("/api/v1/private-probe")).andExpect(status().isUnauthorized());
  }

  @Test
  void currentUserEndpointRequiresAuthentication() throws Exception {
    mvc.perform(get("/api/v1/auth/me")).andExpect(status().isUnauthorized());
  }

  @Test
  void unauthenticatedRequestReturnsProblemDetailWithRequestId() throws Exception {
    mvc.perform(get("/api/v1/auth/me").header("X-Request-Id", "sec-req-1"))
        .andExpect(status().isUnauthorized())
        .andExpect(header().string("X-Request-Id", "sec-req-1"))
        .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
        .andExpect(jsonPath("$.status").value(401))
        .andExpect(jsonPath("$.code").value("UNAUTHORIZED"))
        .andExpect(jsonPath("$.detail").value("Authentication required"))
        .andExpect(jsonPath("$.requestId").value("sec-req-1"));
  }

  @Test
  void acceptanceIdentityRemainsPrivateOutsideAcceptanceProfile() throws Exception {
    mvc.perform(get("/api/v1/acceptance/identity")).andExpect(status().isUnauthorized());
  }

  @Test
  void acceptanceIdentityDoesNotExposeUnauthenticatedWrites() throws Exception {
    mvc.perform(post("/api/v1/acceptance/identity")).andExpect(status().isUnauthorized());
  }

  @Test
  void dedicatedManagementPortAllowsPrometheusWithoutExposingMainPort() throws Exception {
    var env =
        new org.springframework.mock.env.MockEnvironment()
            .withProperty("server.port", "8080")
            .withProperty("management.server.port", "8081");
    try (var context =
        new org.springframework.web.context.support.AnnotationConfigWebApplicationContext()) {
      context.setEnvironment(env);
      context.setServletContext(new org.springframework.mock.web.MockServletContext());
      context.register(DedicatedManagementProbeConfig.class);
      context.refresh();
      var mockMvc =
          org.springframework.test.web.servlet.setup.MockMvcBuilders.webAppContextSetup(context)
              .apply(
                  org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers
                      .springSecurity())
              .build();
      mockMvc
          .perform(
              get("/actuator/prometheus")
                  .with(
                      req -> {
                        req.setLocalPort(8080);
                        return req;
                      }))
          .andExpect(status().isUnauthorized())
          .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
          .andExpect(jsonPath("$.status").value(401))
          .andExpect(jsonPath("$.code").value("UNAUTHORIZED"));
      mockMvc
          .perform(
              get("/actuator/prometheus")
                  .with(
                      req -> {
                        req.setLocalPort(8081);
                        return req;
                      }))
          .andExpect(status().isOk());
    }
  }

  @org.springframework.boot.test.context.TestConfiguration(proxyBeanMethods = false)
  @org.springframework.security.config.annotation.web.configuration.EnableWebSecurity
  @org.springframework.context.annotation.Import(SecurityConfig.class)
  @org.springframework.web.servlet.config.annotation.EnableWebMvc
  static class DedicatedManagementProbeConfig {
    @org.springframework.web.bind.annotation.RestController
    static class ProbeController {
      @org.springframework.web.bind.annotation.GetMapping("/actuator/prometheus")
      String prometheus() {
        return "ok";
      }
    }
  }
}

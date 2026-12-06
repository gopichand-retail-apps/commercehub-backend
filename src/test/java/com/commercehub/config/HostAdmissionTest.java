package com.commercehub.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.commercehub.CommerceHubApplication;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;

@SpringBootTest(properties = "COMMERCEHUB_ALLOWED_HOSTS = shop.example.test, api.example.test")
@AutoConfigureMockMvc
@ActiveProfiles("test")
class HostAdmissionTest {
  @Autowired
  private MockMvc mvc;

  @ParameterizedTest
  @ValueSource(strings = {"/health", "/api/v1/products"})
  void rejectsUnlistedHostsBeforeControllerAndRequestId(String route) throws Exception {
    mvc.perform(get(route).header("Host", "evil.example"))
        .andExpect(status().is(421))
        .andExpect(header().string("Cache-Control", "no-store"))
        .andExpect(header().doesNotExist("X-Request-ID"))
        .andExpect(jsonPath("$.code").value("HOST_NOT_ALLOWED"))
        .andExpect(result -> assertThat(result.getHandler()).isNull());
  }

  @ParameterizedTest
  @ValueSource(strings = {"127.0.0.1", "localhost:5304", "[::1]:65535", "SHOP.EXAMPLE.TEST:443", "api.example.test"})
  void allowsLoopbackAndConfiguredHosts(String host) throws Exception {
    mvc.perform(get("/health").header("Host", host)).andExpect(status().isOk());
  }

  @Test
  void validatesTheContainerNameWhenTheHeaderIsMissing() throws Exception {
    mvc.perform(get("/health")).andExpect(status().isOk());
    mvc.perform(get("/health").with(request -> {
      request.setServerName("evil.example");
      return request;
    })).andExpect(status().is(421));
  }

  @ParameterizedTest
  @ValueSource(strings = {"*", "https://shop.example.test", "shop.example.test:443", "shop.example.test,,localhost"})
  void rejectsInvalidAllowlistAtStartup(String configuration) {
    assertThatThrownBy(() -> new SpringApplicationBuilder(CommerceHubApplication.class)
        .profiles("test").run("--server.port=0", "--COMMERCEHUB_ALLOWED_HOSTS=" + configuration).close())
        .hasRootCauseMessage("COMMERCEHUB_ALLOWED_HOSTS must contain comma-separated hostnames without ports");
  }

  @ParameterizedTest
  @ValueSource(strings = {"localhost:65536", "localhost:", "localhost.", "localhost,api.example.test", "::1"})
  void rejectsMalformedHostValues(String host) throws Exception {
    mvc.perform(get("/health").header("Host", host)).andExpect(status().is(421));
  }

  @Test
  void rejectsDuplicateHostHeaders() throws Exception {
    mvc.perform(get("/health").header("Host", "localhost", "api.example.test")).andExpect(status().is(421));
  }
}

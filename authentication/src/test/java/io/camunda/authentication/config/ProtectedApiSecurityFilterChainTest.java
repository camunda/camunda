/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.authentication.config;

import static org.assertj.core.api.Assertions.assertThat;

import io.camunda.authentication.config.controllers.TestApiController;
import io.camunda.authentication.config.controllers.WebSecurityConfigTestContext;
import io.camunda.security.spring.security.CamundaSecurityFilterChainConstants;
import jakarta.servlet.http.Cookie;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.test.web.servlet.assertj.MvcTestResult;

/**
 * Tests for the security filter chain behavior, specifically testing: - Valid /v2 endpoints with
 * authorized/unauthorized users - Invalid endpoints returning 404 (security by obscurity) -
 * Catch-all filter chain behavior
 */
@SpringBootTest(
    classes = {
      WebSecurityConfigTestContext.class,
      WebSecurityConfig.class,
    },
    properties = {
      "camunda.security.authentication.unprotected-api=false",
      "camunda.security.authentication.method=basic"
    })
public class ProtectedApiSecurityFilterChainTest extends AbstractWebSecurityConfigTest {

  @Test
  public void shouldReturn200ForValidV2EndpointWithAuthorizedUser() {
    // when
    final MvcTestResult result =
        mockMvcTester
            .get()
            .headers(basicAuthDemo())
            .uri("https://localhost" + TestApiController.DUMMY_V2_API_ENDPOINT)
            .exchange();

    // then
    assertThat(result).hasStatusOk();
  }

  @Test
  public void shouldReturn401ForValidV2EndpointWithoutAuthentication() {
    // when
    final MvcTestResult result =
        mockMvcTester
            .get()
            .uri("https://localhost" + TestApiController.DUMMY_V2_API_ENDPOINT)
            .exchange();

    // then
    assertThat(result).hasStatus(HttpStatus.UNAUTHORIZED);
  }

  @Test
  public void shouldReturn401ForValidV2EndpointWithInvalidCredentials() {
    // when
    final MvcTestResult result =
        mockMvcTester
            .get()
            .headers(basicAuthInvalid())
            .uri("https://localhost" + TestApiController.DUMMY_V2_API_ENDPOINT)
            .exchange();

    // then
    assertThat(result).hasStatus(HttpStatus.UNAUTHORIZED);
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        TestApiController.DUMMY_UNHANDLED_ENDPOINT,
        TestApiController.UNHANDLED_V1_ENDPOINT
      })
  public void shouldReturn404ForUnhandledApiEndpointWithoutAuthentication(final String endpoint) {
    // when
    final MvcTestResult result = mockMvcTester.get().uri("https://localhost" + endpoint).exchange();

    // then
    assertThat(result).hasStatus(HttpStatus.NOT_FOUND);
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        TestApiController.DUMMY_UNHANDLED_ENDPOINT,
        TestApiController.UNHANDLED_V1_ENDPOINT
      })
  public void shouldReturn404ForUnhandledApiEndpointWithValidAuthentication(final String endpoint) {
    // when
    final MvcTestResult result =
        mockMvcTester.get().headers(basicAuthDemo()).uri("https://localhost" + endpoint).exchange();

    // then
    assertThat(result).hasStatus(HttpStatus.NOT_FOUND);
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        TestApiController.DUMMY_UNHANDLED_ENDPOINT,
        TestApiController.UNHANDLED_V1_ENDPOINT
      })
  public void shouldReturn404ForUnhandledApiEndpointWithInvalidAuthentication(
      final String endpoint) {
    // when
    final MvcTestResult result =
        mockMvcTester
            .get()
            .headers(basicAuthInvalid())
            .uri("https://localhost" + endpoint)
            .exchange();

    // then
    assertThat(result).hasStatus(HttpStatus.NOT_FOUND);
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        TestApiController.V1_REDIRECT_TOPOLOGY_ENDPOINT,
        TestApiController.V1_REDIRECT_USER_TASK_ENDPOINT
      })
  public void shouldReachV1RedirectWithoutAuthentication(final String endpoint) {
    // when
    final MvcTestResult result = mockMvcTester.get().uri("https://localhost" + endpoint).exchange();

    // then
    assertThat(result).hasStatusOk();
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        TestApiController.V1_REDIRECT_TOPOLOGY_ENDPOINT,
        TestApiController.V1_REDIRECT_USER_TASK_ENDPOINT
      })
  public void shouldReachV1RedirectWithValidAuthentication(final String endpoint) {
    // when
    final MvcTestResult result =
        mockMvcTester.get().headers(basicAuthDemo()).uri("https://localhost" + endpoint).exchange();

    // then
    assertThat(result).hasStatusOk();
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        TestApiController.V1_REDIRECT_TOPOLOGY_ENDPOINT,
        TestApiController.V1_REDIRECT_USER_TASK_ENDPOINT
      })
  public void shouldReachV1RedirectWithInvalidAuthentication(final String endpoint) {
    // when
    final MvcTestResult result =
        mockMvcTester
            .get()
            .headers(basicAuthInvalid())
            .uri("https://localhost" + endpoint)
            .exchange();

    // then
    assertThat(result).hasStatusOk();
  }

  @Test
  public void shouldReachV1RedirectForPostWithoutCsrfToken() {
    // given: a CSRF token is only required once a session exists
    final Cookie sessionCookie =
        logInAsDemo("https://localhost/login")
            .getResponse()
            .getCookie(CamundaSecurityFilterChainConstants.SESSION_COOKIE);
    assertThat(sessionCookie).isNotNull();

    // when
    final MvcTestResult v1Result =
        postWithSession(sessionCookie, TestApiController.V1_REDIRECT_USER_TASK_ENDPOINT);
    final MvcTestResult v2Result =
        postWithSession(sessionCookie, TestApiController.DUMMY_V2_API_ENDPOINT);

    // then
    assertThat(v1Result).hasStatusOk();
    assertMissingCsrfToken(v2Result);
  }

  private MvcTestResult postWithSession(final Cookie sessionCookie, final String endpoint) {
    return mockMvcTester
        .post()
        .cookie(sessionCookie)
        .uri("https://localhost" + endpoint)
        .exchange();
  }

  private static HttpHeaders basicAuthDemo() {
    final HttpHeaders headers = new HttpHeaders();
    headers.add(HttpHeaders.AUTHORIZATION, basicAuthentication("demo", "demo"));
    return headers;
  }

  private static HttpHeaders basicAuthInvalid() {
    final HttpHeaders headers = new HttpHeaders();
    headers.add(HttpHeaders.AUTHORIZATION, basicAuthentication("invalid", "invalid"));
    return headers;
  }

  private static String basicAuthentication(final String username, final String password) {
    return "Basic "
        + Base64.getEncoder()
            .encodeToString((username + ":" + password).getBytes(StandardCharsets.UTF_8));
  }
}

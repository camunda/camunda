/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.gateway.rest.controller;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.request;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import io.camunda.zeebe.gateway.rest.RestControllerTest;
import java.net.URI;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;

@WebMvcTest(ZeebeRestV1RedirectController.class)
class ZeebeRestV1RedirectControllerTest extends RestControllerTest {

  @Autowired private MockMvc mockMvc;

  /** The documented v1 routes, and aliases of later /v2 endpoints the v1 mapping exposed. */
  static Stream<Arguments> v1Routes() {
    return Stream.of(
        Arguments.of(HttpMethod.GET, "/v1/topology", "../v2/topology"),
        Arguments.of(
            HttpMethod.POST, "/v1/user-tasks/1/completion", "../../../v2/user-tasks/1/completion"),
        Arguments.of(HttpMethod.POST, "/v1/user-tasks/1/lookup", "../../../v2/user-tasks/1/lookup"),
        Arguments.of(
            HttpMethod.POST, "/v1/user-tasks/1/assignment", "../../../v2/user-tasks/1/assignment"),
        Arguments.of(HttpMethod.PATCH, "/v1/user-tasks/1", "../../v2/user-tasks/1"),
        Arguments.of(
            HttpMethod.DELETE, "/v1/user-tasks/1/assignee", "../../../v2/user-tasks/1/assignee"),
        Arguments.of(HttpMethod.POST, "/v1/user-tasks/search", "../../v2/user-tasks/search"),
        Arguments.of(HttpMethod.GET, "/v1/user-tasks/1", "../../v2/user-tasks/1"),
        Arguments.of(HttpMethod.GET, "/v1/user-tasks/1/form", "../../../v2/user-tasks/1/form"),
        Arguments.of(
            HttpMethod.POST,
            "/v1/user-tasks/1/variables/search",
            "../../../../v2/user-tasks/1/variables/search"),
        Arguments.of(
            HttpMethod.POST,
            "/v1/user-tasks/1/effective-variables/search",
            "../../../../v2/user-tasks/1/effective-variables/search"),
        Arguments.of(
            HttpMethod.POST,
            "/v1/user-tasks/1/audit-logs/search",
            "../../../../v2/user-tasks/1/audit-logs/search"));
  }

  static Stream<Arguments> proxyPrefixedRoutes() {
    return Stream.of(
        Arguments.of(HttpMethod.GET, "/v1/topology", "../v2/topology", "/cluster-id/v2/topology"),
        Arguments.of(
            HttpMethod.POST,
            "/v1/user-tasks/1/completion",
            "../../../v2/user-tasks/1/completion",
            "/cluster-id/v2/user-tasks/1/completion"),
        Arguments.of(
            HttpMethod.GET,
            "/v1/user-tasks/a%2Fb/form",
            "../../../v2/user-tasks/a%2Fb/form",
            "/cluster-id/v2/user-tasks/a%2Fb/form"),
        Arguments.of(
            HttpMethod.POST,
            "/v1/user-tasks/1/variables/search",
            "../../../../v2/user-tasks/1/variables/search",
            "/cluster-id/v2/user-tasks/1/variables/search"));
  }

  static Stream<Arguments> nonExistentV1Routes() {
    return Stream.of(
        Arguments.of(HttpMethod.GET, "/v1/process-instances"),
        Arguments.of(HttpMethod.GET, "/v1/topology/"),
        Arguments.of(HttpMethod.GET, "/v1//topology"),
        Arguments.of(HttpMethod.GET, "/v1/user-tasks"),
        Arguments.of(HttpMethod.GET, "/v1/user-tasks/1/nonexistent"),
        Arguments.of(HttpMethod.POST, "/v1/user-tasks/1/future-endpoint"));
  }

  @ParameterizedTest
  @MethodSource("v1Routes")
  void shouldPermanentlyRedirectToV2KeepingTheMethod(
      final HttpMethod method, final String v1Path, final String v2Location) throws Exception {
    // when / then
    mockMvc
        .perform(request(method, v1Path).contentType(MediaType.APPLICATION_JSON).content("{}"))
        .andExpect(status().is(HttpStatus.PERMANENT_REDIRECT.value()))
        .andExpect(header().string(HttpHeaders.LOCATION, v2Location));
  }

  @Test
  void shouldKeepTheQueryString() throws Exception {
    // when / then
    mockMvc
        .perform(get("/v1/user-tasks/1/form?foo=bar&baz=1"))
        .andExpect(status().is(HttpStatus.PERMANENT_REDIRECT.value()))
        .andExpect(
            header().string(HttpHeaders.LOCATION, "../../../v2/user-tasks/1/form?foo=bar&baz=1"));
  }

  @Test
  void shouldKeepTheContextPath() throws Exception {
    // when
    final String location =
        mockMvc
            .perform(get("/camunda/v1/topology").contextPath("/camunda"))
            .andExpect(status().is(HttpStatus.PERMANENT_REDIRECT.value()))
            .andExpect(header().string(HttpHeaders.LOCATION, "../v2/topology"))
            .andReturn()
            .getResponse()
            .getHeader(HttpHeaders.LOCATION);

    // then
    assertThat(URI.create("https://example.test/camunda/v1/topology").resolve(location))
        .isEqualTo(URI.create("https://example.test/camunda/v2/topology"));
  }

  @Test
  void shouldStripPercentEncodedV1Prefix() throws Exception {
    // when
    final String location =
        mockMvc
            .perform(get(URI.create("/v%31/topology")))
            .andExpect(status().is(HttpStatus.PERMANENT_REDIRECT.value()))
            .andExpect(header().string(HttpHeaders.LOCATION, "../v2/topology"))
            .andReturn()
            .getResponse()
            .getHeader(HttpHeaders.LOCATION);

    // then
    assertThat(URI.create("https://example.test/v%31/topology").resolve(location))
        .isEqualTo(URI.create("https://example.test/v2/topology"));
  }

  @ParameterizedTest
  @MethodSource("proxyPrefixedRoutes")
  void shouldPreserveStrippedReverseProxyPrefix(
      final HttpMethod method,
      final String forwardedPath,
      final String expectedLocation,
      final String expectedResolvedPath)
      throws Exception {
    // when
    final String location =
        mockMvc
            .perform(request(method, URI.create(forwardedPath)))
            .andExpect(status().is(HttpStatus.PERMANENT_REDIRECT.value()))
            .andExpect(header().string(HttpHeaders.LOCATION, expectedLocation))
            .andReturn()
            .getResponse()
            .getHeader(HttpHeaders.LOCATION);

    // then
    final URI publicRequestUri = URI.create("https://example.test/cluster-id" + forwardedPath);
    assertThat(publicRequestUri.resolve(location).getRawPath()).isEqualTo(expectedResolvedPath);
  }

  @ParameterizedTest
  @MethodSource("nonExistentV1Routes")
  void shouldNotRedirectOtherV1Paths(final HttpMethod method, final String path) throws Exception {
    // when / then
    mockMvc.perform(request(method, URI.create(path))).andExpect(status().isNotFound());
  }

  @Test
  void shouldRejectUnsupportedMethodOnRedirectedV1Path() throws Exception {
    // when / then
    mockMvc
        .perform(request(HttpMethod.POST, "/v1/topology"))
        .andExpect(status().isMethodNotAllowed());
  }
}

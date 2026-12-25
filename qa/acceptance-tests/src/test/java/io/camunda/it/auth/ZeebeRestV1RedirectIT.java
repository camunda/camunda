/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.it.auth;

import static org.assertj.core.api.Assertions.assertThat;

import io.camunda.client.CamundaClient;
import io.camunda.qa.util.auth.TestUser;
import io.camunda.qa.util.auth.UserDefinition;
import io.camunda.qa.util.multidb.MultiDbTest;
import io.camunda.qa.util.multidb.MultiDbTestApplication;
import io.camunda.zeebe.qa.util.cluster.TestStandaloneBroker;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpClient.Redirect;
import java.net.http.HttpRequest;
import java.net.http.HttpRequest.BodyPublishers;
import java.net.http.HttpResponse;
import java.net.http.HttpResponse.BodyHandlers;
import java.util.Base64;
import java.util.List;
import org.junit.jupiter.api.AutoClose;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledIfSystemProperty;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/**
 * Full-stack tests for the removed Zeebe REST v1 routes: the security chain must let every caller
 * reach {@link io.camunda.zeebe.gateway.rest.controller.ZeebeRestV1RedirectController}, which
 * permanently redirects to /v2, where the credential is checked.
 */
@MultiDbTest
@DisabledIfSystemProperty(named = "test.integration.camunda.database.type", matches = "AWS_OS")
public class ZeebeRestV1RedirectIT {

  private static final String USERNAME = "v1-redirect-user";
  private static final String PASSWORD = "v1-redirect-password";
  private static final int PERMANENT_REDIRECT = 308;

  @MultiDbTestApplication
  private static final TestStandaloneBroker BROKER =
      new TestStandaloneBroker().withBasicAuth().withAuthenticatedAccess();

  @UserDefinition private static final TestUser USER = new TestUser(USERNAME, PASSWORD, List.of());

  private static CamundaClient camundaClient;

  @AutoClose private final HttpClient noRedirectClient = HttpClient.newHttpClient();

  @AutoClose
  private final HttpClient followingClient =
      HttpClient.newBuilder().followRedirects(Redirect.NORMAL).build();

  @ParameterizedTest
  @CsvSource({
    "GET, v1/topology, v2/topology, none",
    "GET, v1/topology, v2/topology, valid",
    "GET, v1/topology, v2/topology, invalid",
    "POST, v1/user-tasks/1/completion, v2/user-tasks/1/completion, none",
    "POST, v1/user-tasks/1/completion, v2/user-tasks/1/completion, invalid",
    "PATCH, v1/user-tasks/1, v2/user-tasks/1, valid",
    "DELETE, v1/user-tasks/1/assignee, v2/user-tasks/1/assignee, valid"
  })
  void shouldPermanentlyRedirectToV2WhateverTheCredential(
      final String method, final String v1Path, final String v2Path, final String credential)
      throws Exception {
    // when
    final HttpResponse<String> response =
        noRedirectClient.send(request(method, v1Path, credential), BodyHandlers.ofString());

    // then
    assertThat(response.statusCode()).isEqualTo(PERMANENT_REDIRECT);
    assertThat(response.headers().firstValue("Location"))
        .hasValueSatisfying(location -> assertThat(location).endsWith("/" + v2Path));
  }

  @Test
  void shouldServeTopologyAfterFollowingTheRedirect() throws Exception {
    // when
    final HttpResponse<String> response =
        followingClient.send(request("GET", "v1/topology", "valid"), BodyHandlers.ofString());

    // then
    assertThat(response.statusCode()).isEqualTo(200);
    assertThat(response.uri().getPath()).endsWith("/v2/topology");
  }

  @Test
  void shouldKeepTheMethodWhenFollowingTheRedirect() throws Exception {
    // when
    final HttpResponse<String> response =
        followingClient.send(
            request("POST", "v1/user-tasks/1/completion", "valid"), BodyHandlers.ofString());

    // then
    assertThat(response.uri().getPath()).endsWith("/v2/user-tasks/1/completion");
    assertThat(response.request().method()).isEqualTo("POST");
    // the body tells the engine's rejection apart from a 404 for a missing route
    assertThat(response.statusCode()).isEqualTo(404);
    assertThat(response.body()).contains("Command 'COMPLETE' rejected with code 'NOT_FOUND'");
  }

  @Test
  void shouldCheckTheCredentialAfterFollowingTheRedirect() throws Exception {
    // when
    final HttpResponse<String> response =
        followingClient.send(request("GET", "v1/topology", "invalid"), BodyHandlers.ofString());

    // then
    assertThat(response.uri().getPath()).endsWith("/v2/topology");
    assertThat(response.statusCode()).isEqualTo(401);
  }

  @ParameterizedTest
  @CsvSource({
    "v1/process-instances, none",
    "v1/process-instances, valid",
    "v1/topology/, none",
    "v1/topology/, valid",
    "v1/user-tasks/1/nonexistent, none",
    "v1/user-tasks/1/nonexistent, valid"
  })
  void shouldAnswerNotFoundForOtherV1Paths(final String path, final String credential)
      throws Exception {
    // when
    final HttpResponse<String> response =
        noRedirectClient.send(request("GET", path, credential), BodyHandlers.ofString());

    // then
    assertThat(response.statusCode()).isEqualTo(404);
  }

  @ParameterizedTest
  @CsvSource({"none", "valid"})
  void shouldRejectDoubledSlashInV1Path(final String credential) throws Exception {
    // when
    final HttpResponse<String> response =
        noRedirectClient.send(request("GET", "v1//topology", credential), BodyHandlers.ofString());

    // then
    assertThat(response.statusCode()).isEqualTo(400);
  }

  private static HttpRequest request(
      final String method, final String path, final String credential) {
    final HttpRequest.Builder builder =
        HttpRequest.newBuilder(rootUri(path))
            .header("Content-Type", "application/json")
            .method(method, "GET".equals(method) ? BodyPublishers.noBody() : body());
    switch (credential) {
      case "valid" -> builder.header("Authorization", basicAuth(USERNAME, PASSWORD));
      case "invalid" -> builder.header("Authorization", basicAuth(USERNAME, "wrong-password"));
      default -> {}
    }
    return builder.build();
  }

  private static HttpRequest.BodyPublisher body() {
    return BodyPublishers.ofString("{}");
  }

  private static String basicAuth(final String user, final String password) {
    return "Basic " + Base64.getEncoder().encodeToString((user + ":" + password).getBytes());
  }

  // The v1 routes were never physical-tenant-prefixed, so address them at the gateway root.
  private static URI rootUri(final String path) {
    final String base =
        camundaClient
            .getConfiguration()
            .getRestAddress()
            .toString()
            .replaceAll("/+$", "")
            .replaceFirst("/physical-tenants/[^/]+$", "");
    return URI.create(base + "/" + path);
  }
}

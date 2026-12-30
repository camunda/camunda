/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.optimize;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;
import dasniko.testcontainers.keycloak.KeycloakContainer;
import io.camunda.zeebe.test.testcontainers.DefaultTestContainers;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpClient.Redirect;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpResponse.BodyHandlers;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * A real Keycloak for the Optimize access ITs. One container serves the whole test JVM; the realm
 * comes from {@code optimize-it-realm.json}. It hands out bearer tokens (users with the password
 * grant, service clients with client credentials) and runs the browser authorization code flow
 * against Optimize, like {@code OidcBrowserLogin} in the Orchestration Cluster acceptance tests.
 */
public final class KeycloakTestFixture {

  public static final String PASSWORD = "password";

  /** The claim the service clients carry, so that Optimize tells a client from a user. */
  public static final String CLIENT_ID_CLAIM = "cid";

  private static final String REALM = "optimize-it";
  private static final String LOGIN_CLIENT = "optimize";
  private static final String LOGIN_SECRET = "optimize-secret";
  private static final Pattern LOGIN_FORM =
      Pattern.compile("<form[^>]*kc-form-login[^>]*action=\"([^\"]+)\"");
  private static final ObjectMapper JSON = new ObjectMapper();

  private static final KeycloakContainer KEYCLOAK =
      DefaultTestContainers.createDefaultKeycloak().withRealmImportFile("/optimize-it-realm.json");

  static {
    KEYCLOAK.start();
  }

  private KeycloakTestFixture() {}

  /** The Optimize properties that point it at this Keycloak. */
  public static Map<String, String> oidcProperties() {
    return Map.of(
        "camunda.security.authentication.oidc.issuer-uri",
        issuerUri(),
        // application-ccsm.yaml of the ITs sets these to a fake IdP, and an explicit URI wins over
        // the discovery from the issuer
        "camunda.security.authentication.oidc.authorization-uri",
        issuerUri() + "/protocol/openid-connect/auth",
        "camunda.security.authentication.oidc.token-uri",
        issuerUri() + "/protocol/openid-connect/token",
        "camunda.security.authentication.oidc.jwk-set-uri",
        issuerUri() + "/protocol/openid-connect/certs",
        "camunda.security.authentication.oidc.client-id",
        LOGIN_CLIENT,
        "camunda.security.authentication.oidc.client-secret",
        LOGIN_SECRET,
        "camunda.security.authentication.oidc.username-claim",
        "preferred_username",
        "camunda.security.authentication.oidc.client-id-claim",
        CLIENT_ID_CLAIM,
        "camunda.security.authentication.oidc.audiences",
        LOGIN_CLIENT);
  }

  /** The Optimize properties for Management Identity mode, which reads {@code camunda.identity}. */
  public static Map<String, String> identityProperties() {
    return Map.of(
        "camunda.identity.issuer",
        issuerUri(),
        "camunda.identity.issuerBackendUrl",
        issuerUri(),
        "camunda.identity.clientId",
        LOGIN_CLIENT,
        "camunda.identity.clientSecret",
        LOGIN_SECRET,
        "camunda.identity.audience",
        LOGIN_CLIENT,
        "camunda.identity.baseUrl",
        issuerUri());
  }

  /** A bearer token of a realm user. */
  public static String userToken(final String username) {
    return token(
        "grant_type=password&client_id=%s&client_secret=%s&username=%s&password=%s"
            .formatted(LOGIN_CLIENT, LOGIN_SECRET, encode(username), encode(PASSWORD)));
  }

  /** A bearer token of a service client. Its secret is its id. */
  public static String clientToken(final String clientId) {
    return token(
        "grant_type=client_credentials&client_id=%s&client_secret=%s"
            .formatted(clientId, clientId));
  }

  /** A GET with a bearer token. */
  public static HttpResponse<String> getWithBearer(
      final URI appBase, final String token, final String path) throws Exception {
    try (final var http = HttpClient.newHttpClient()) {
      return http.send(
          HttpRequest.newBuilder(appBase.resolve(path))
              .header("Accept", "application/json")
              .header("Authorization", "Bearer " + token)
              .GET()
              .build(),
          BodyHandlers.ofString());
    }
  }

  /** Logs {@code username} in to the Optimize at {@code appBase} and returns the session. */
  public static Session login(final URI appBase, final String username) throws Exception {
    final var app = new Browser();
    final var keycloak = new Browser();
    try {
      // an unauthenticated browser that opens / is sent to the login start of the app, which sends
      // it on to the IdP
      final var root = app.send(get(appBase.resolve("/")), BodyHandlers.discarding());
      assertThat(root.statusCode()).isEqualTo(302);
      final var start = app.send(get(appBase.resolve(location(root))), BodyHandlers.discarding());
      assertThat(start.statusCode()).isEqualTo(302);
      final var loginPage =
          keycloak.send(
              HttpRequest.newBuilder(URI.create(location(start))).GET(), BodyHandlers.ofString());
      final var form = LOGIN_FORM.matcher(loginPage.body());
      assertThat(form.find()).as("Keycloak login form in %s", loginPage.body()).isTrue();
      final var signIn =
          keycloak.send(
              HttpRequest.newBuilder(URI.create(form.group(1).replace("&amp;", "&")))
                  .header("Content-Type", "application/x-www-form-urlencoded")
                  .POST(
                      HttpRequest.BodyPublishers.ofString(
                          "username=" + encode(username) + "&password=" + encode(PASSWORD))),
              BodyHandlers.ofString());
      assertThat(signIn.statusCode()).isEqualTo(302);
      // the browser returns to the callback of Optimize with the session of the login start
      final var callback =
          app.send(
              HttpRequest.newBuilder(URI.create(location(signIn))).GET(),
              BodyHandlers.discarding());
      assertThat(callback.statusCode()).isEqualTo(302);
      return new Session(app, appBase);
    } catch (final Exception | AssertionError e) {
      app.close();
      throw e;
    } finally {
      keycloak.close();
    }
  }

  /** A logged-in browser session of Optimize. */
  public static final class Session implements AutoCloseable {
    private final Browser browser;
    private final URI appBase;

    private Session(final Browser browser, final URI appBase) {
      this.browser = browser;
      this.appBase = appBase;
    }

    /** A GET with the session cookies. */
    public HttpResponse<String> get(final String path) throws Exception {
      return browser.send(
          HttpRequest.newBuilder(appBase.resolve(path)).header("Accept", "application/json").GET(),
          BodyHandlers.ofString());
    }

    @Override
    public void close() {
      browser.close();
    }
  }

  private static String issuerUri() {
    return KEYCLOAK.getAuthServerUrl() + "/realms/" + REALM;
  }

  private static String token(final String form) {
    try (final var http = HttpClient.newHttpClient()) {
      final var response =
          http.send(
              HttpRequest.newBuilder(URI.create(issuerUri() + "/protocol/openid-connect/token"))
                  .header("Content-Type", "application/x-www-form-urlencoded")
                  .POST(HttpRequest.BodyPublishers.ofString(form))
                  .build(),
              BodyHandlers.ofString());
      assertThat(response.statusCode()).as("token response: %s", response.body()).isEqualTo(200);
      return JSON.readTree(response.body()).get("access_token").asText();
    } catch (final Exception e) {
      throw new IllegalStateException("Could not get a token from Keycloak", e);
    }
  }

  private static HttpRequest.Builder get(final URI uri) {
    return HttpRequest.newBuilder(uri).header("Accept", "text/html").GET();
  }

  private static String location(final HttpResponse<?> response) {
    return response.headers().firstValue("location").orElseThrow();
  }

  private static String encode(final String value) {
    return URLEncoder.encode(value, StandardCharsets.UTF_8);
  }

  /**
   * A browser stand-in that replays the cookies a server set, by name only. The JDK cookie manager
   * does not send Keycloak's login cookies back over plain HTTP.
   */
  private static final class Browser implements AutoCloseable {
    private final HttpClient client =
        HttpClient.newBuilder().followRedirects(Redirect.NEVER).build();
    private final Map<String, String> cookies = new LinkedHashMap<>();

    <T> HttpResponse<T> send(
        final HttpRequest.Builder request, final HttpResponse.BodyHandler<T> handler)
        throws Exception {
      if (!cookies.isEmpty()) {
        request.header(
            "Cookie",
            cookies.entrySet().stream()
                .map(cookie -> cookie.getKey() + "=" + cookie.getValue())
                .collect(Collectors.joining("; ")));
      }
      final var built = request.build();
      final HttpResponse<T> response;
      try {
        response = client.send(built, handler);
      } catch (final java.io.IOException e) {
        throw new java.io.IOException("Request to " + built.uri() + " failed", e);
      }
      response.headers().allValues("set-cookie").forEach(this::store);
      return response;
    }

    @Override
    public void close() {
      client.close();
    }

    private void store(final String setCookie) {
      final var attributes = setCookie.split(";");
      final var nameAndValue = attributes[0].split("=", 2);
      final var name = nameAndValue[0].trim();
      final var expired =
          nameAndValue.length < 2
              || nameAndValue[1].isBlank()
              || Arrays.stream(attributes)
                  .skip(1)
                  .anyMatch(attribute -> attribute.trim().equalsIgnoreCase("Max-Age=0"));
      if (expired) {
        cookies.remove(name);
      } else {
        cookies.put(name, nameAndValue[1].trim());
      }
    }
  }
}

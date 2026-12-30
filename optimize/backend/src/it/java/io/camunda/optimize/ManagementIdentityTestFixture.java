/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.optimize;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dasniko.testcontainers.keycloak.KeycloakContainer;
import io.camunda.identity.sdk.Identity;
import io.camunda.optimize.service.util.configuration.MiMigrationConfiguration;
import io.camunda.zeebe.test.testcontainers.DefaultTestContainers;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpResponse.BodyHandlers;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.Network;
import org.testcontainers.containers.wait.strategy.HttpWaitStrategy;
import org.testcontainers.utility.DockerImageName;

/**
 * A real Management Identity (the camunda/identity image) on its own Keycloak realm {@code
 * camunda-platform} and Postgres, seeded through the Management Identity API. It is the source of
 * the migration to Optimize's access store, and the Keycloak it runs on issues the tokens of both
 * the Management Identity mode and the access store mode of Optimize.
 *
 * <p>This is not the realm of {@link KeycloakTestFixture}: the realm here is the one Identity
 * creates and owns, with its clients, roles and token mappers.
 */
public final class ManagementIdentityTestFixture {

  public static final String PASSWORD = "password";
  public static final String ADMIN_ROLE = "Optimize Admins";
  public static final String TENANT = "tenant-a";
  public static final String MIGRATION_CLIENT = "mi-migration";

  /** The client the migration reads with: only read on the Identity API, as the chart creates. */
  public static final String READ_CLIENT = "optimize-mi-migration";

  public static final String ALICE = "alice";
  public static final String BOB = "bob";
  public static final String CAROL = "carol";
  public static final String ERIN = "erin";
  public static final String REPORTING = "reporting";
  public static final String ZEEBE_WORKER = "zeebe-worker";

  private static final String REALM = "camunda-platform";
  private static final String LOGIN_CLIENT = "optimize";
  private static final String LOGIN_SECRET = "optimize-secret";
  private static final String MIGRATION_SECRET = "mi-migration-secret";
  private static final String READ_SECRET = "optimize-mi-migration-secret";
  private static final String OPTIMIZE_AUDIENCE = "optimize-api";
  private static final ObjectMapper JSON = new ObjectMapper();
  private static final Network NETWORK = Network.newNetwork();

  @SuppressWarnings("resource")
  private static final GenericContainer<?> POSTGRES =
      new GenericContainer<>(DockerImageName.parse("postgres:16-alpine"))
          .withEnv("POSTGRES_DB", "identity")
          .withEnv("POSTGRES_USER", "identity")
          .withEnv("POSTGRES_PASSWORD", "identity")
          .withNetwork(NETWORK)
          .withNetworkAliases("postgres");

  private static final KeycloakContainer KEYCLOAK =
      DefaultTestContainers.createDefaultKeycloak()
          .withNetwork(NETWORK)
          .withNetworkAliases("keycloak");

  private static final GenericContainer<?> IDENTITY;
  private static final Map<String, String> CLIENT_SECRETS;

  static {
    POSTGRES.start();
    KEYCLOAK.start();
    IDENTITY = identity();
    IDENTITY.start();
    try {
      CLIENT_SECRETS = seed();
    } catch (final Exception e) {
      throw new IllegalStateException("Could not seed Management Identity", e);
    }
  }

  private ManagementIdentityTestFixture() {}

  /** The issuer of every token of this fixture, as the host reaches it. */
  public static String issuerUri() {
    return KEYCLOAK.getAuthServerUrl() + "/realms/" + REALM;
  }

  public static String tokenUri() {
    return issuerUri() + "/protocol/openid-connect/token";
  }

  public static String identityUrl() {
    return "http://" + IDENTITY.getHost() + ":" + IDENTITY.getMappedPort(8080);
  }

  /** Optimize's properties for its OIDC login and bearer tokens against this realm. */
  public static Map<String, String> oidcProperties() {
    return Map.of(
        "camunda.security.authentication.oidc.issuer-uri",
        issuerUri(),
        // application-ccsm.yaml of the ITs sets these to a fake IdP, and an explicit URI wins over
        // the discovery from the issuer
        "camunda.security.authentication.oidc.authorization-uri",
        issuerUri() + "/protocol/openid-connect/auth",
        "camunda.security.authentication.oidc.token-uri",
        tokenUri(),
        "camunda.security.authentication.oidc.jwk-set-uri",
        issuerUri() + "/protocol/openid-connect/certs",
        "camunda.security.authentication.oidc.client-id",
        LOGIN_CLIENT,
        "camunda.security.authentication.oidc.client-secret",
        LOGIN_SECRET,
        "camunda.security.authentication.oidc.username-claim",
        "preferred_username",
        "camunda.security.authentication.oidc.client-id-claim",
        "client_id",
        // the audience that the Management Identity mode takes from camunda.identity.audience;
        // without it the access store mode lets every client of the realm through
        "camunda.security.authentication.oidc.audiences",
        OPTIMIZE_AUDIENCE);
  }

  /** The properties of Optimize in Management Identity mode, which reads camunda.identity. */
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
        OPTIMIZE_AUDIENCE,
        "camunda.identity.baseUrl",
        identityUrl());
  }

  /** A bearer token of a realm user. */
  public static String userToken(final String username) {
    return token(
        "grant_type=password&client_id=%s&client_secret=%s&username=%s&password=%s"
            .formatted(LOGIN_CLIENT, LOGIN_SECRET, encode(username), encode(PASSWORD)));
  }

  /** A bearer token of an M2M client. */
  public static String clientToken(final String clientId) {
    final String secret =
        switch (clientId) {
          case MIGRATION_CLIENT -> MIGRATION_SECRET;
          case READ_CLIENT -> READ_SECRET;
          default -> CLIENT_SECRETS.get(clientId);
        };
    return token(
        "grant_type=client_credentials&client_id=%s&client_secret=%s"
            .formatted(clientId, encode(secret)));
  }

  /** The settings of the migration, reading with the read-only client. */
  public static MiMigrationConfiguration migrationSettings() {
    final var settings = new MiMigrationConfiguration();
    settings.setBaseUrl(identityUrl());
    settings.setTokenUrl(tokenUri());
    settings.setClientId(READ_CLIENT);
    settings.setClientSecret(READ_SECRET);
    settings.setAdminRoles(ADMIN_ROLE);
    settings.setWaitTimeout("10s");
    return settings;
  }

  /** A request with a bearer token. */
  public static HttpResponse<String> sendWithBearer(
      final URI uri, final String token, final String method, final String jsonBody)
      throws Exception {
    try (final var http = HttpClient.newHttpClient()) {
      return http.send(
          HttpRequest.newBuilder(uri)
              .header("Content-Type", "application/json")
              .header("Authorization", "Bearer " + token)
              .method(
                  method,
                  jsonBody == null
                      ? HttpRequest.BodyPublishers.noBody()
                      : HttpRequest.BodyPublishers.ofString(jsonBody))
              .build(),
          BodyHandlers.ofString());
    }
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

  private static GenericContainer<?> identity() {
    final String keycloakUrl = "http://keycloak:8080";
    return new GenericContainer<>(DockerImageName.parse("camunda/identity").withTag(identityTag()))
        .withEnv("KEYCLOAK_URL", keycloakUrl)
        .withEnv("IDENTITY_AUTH_PROVIDER_BACKEND_URL", keycloakUrl + "/realms/" + REALM)
        .withEnv("IDENTITY_AUTH_PROVIDER_ISSUER_URL", issuerUri())
        .withEnv("KEYCLOAK_SETUP_USER", "admin")
        .withEnv("KEYCLOAK_SETUP_PASSWORD", "admin")
        .withEnv("KEYCLOAK_INIT_OPTIMIZE_SECRET", LOGIN_SECRET)
        .withEnv("KEYCLOAK_INIT_OPTIMIZE_ROOT_URL", "http://localhost:8090")
        .withEnv("MULTITENANCY_ENABLED", "true")
        .withEnv("RESOURCE_PERMISSIONS_ENABLED", "false")
        .withEnv("IDENTITY_DATABASE_HOST", "postgres")
        .withEnv("IDENTITY_DATABASE_PORT", "5432")
        .withEnv("IDENTITY_DATABASE_NAME", "identity")
        .withEnv("IDENTITY_DATABASE_USERNAME", "identity")
        .withEnv("IDENTITY_DATABASE_PASSWORD", "identity")
        // the client that reads Management Identity for the migration
        .withEnv("KEYCLOAK_CLIENTS_0_NAME", MIGRATION_CLIENT)
        .withEnv("KEYCLOAK_CLIENTS_0_ID", MIGRATION_CLIENT)
        .withEnv("KEYCLOAK_CLIENTS_0_SECRET", MIGRATION_SECRET)
        .withEnv("KEYCLOAK_CLIENTS_0_TYPE", "m2m")
        .withEnv(
            "KEYCLOAK_CLIENTS_0_PERMISSIONS_0_RESOURCE_SERVER_ID",
            "camunda-identity-resource-server")
        .withEnv("KEYCLOAK_CLIENTS_0_PERMISSIONS_0_DEFINITION", "read")
        .withEnv(
            "KEYCLOAK_CLIENTS_0_PERMISSIONS_1_RESOURCE_SERVER_ID",
            "camunda-identity-resource-server")
        .withEnv("KEYCLOAK_CLIENTS_0_PERMISSIONS_1_DEFINITION", "write")
        // the client the migration reads with, configured as the chart's optimize-mi-migration
        // preset: read only
        .withEnv("KEYCLOAK_CLIENTS_1_NAME", READ_CLIENT)
        .withEnv("KEYCLOAK_CLIENTS_1_ID", READ_CLIENT)
        .withEnv("KEYCLOAK_CLIENTS_1_SECRET", READ_SECRET)
        .withEnv("KEYCLOAK_CLIENTS_1_TYPE", "m2m")
        .withEnv(
            "KEYCLOAK_CLIENTS_1_PERMISSIONS_0_RESOURCE_SERVER_ID",
            "camunda-identity-resource-server")
        .withEnv("KEYCLOAK_CLIENTS_1_PERMISSIONS_0_DEFINITION", "read")
        .withEnv("IDENTITY_RETRY_ATTEMPTS", "90")
        .withEnv("IDENTITY_RETRY_DELAY_SECONDS", "1")
        .withEnv("MANAGEMENT_ENDPOINT_HEALTH_PROBES_ENABLED", "true")
        .withEnv("MANAGEMENT_HEALTH_READINESSSTATE_ENABLED", "true")
        .withNetwork(NETWORK)
        .withNetworkAliases("identity")
        .withExposedPorts(8080, 8082)
        .waitingFor(
            new HttpWaitStrategy()
                .forPort(8082)
                .forPath("/actuator/health/readiness")
                .allowInsecure()
                .forStatusCode(200)
                .withStartupTimeout(Duration.ofMinutes(5)));
  }

  private static String identityTag() {
    final String version = Identity.class.getPackage().getImplementationVersion();
    return System.getProperty("identity.docker.image.version", version);
  }

  /** Creates the principals, roles, groups and tenants; returns the secrets of the new clients. */
  private static Map<String, String> seed() throws Exception {
    final var keycloak = new KeycloakAdmin();
    keycloak.enableDirectAccessGrants(LOGIN_CLIENT);
    final String alice = keycloak.createUser(ALICE, ALICE + "@corp.io");
    final String bob = keycloak.createUser(BOB, BOB + "@corp.io");
    final String carol = keycloak.createUser(CAROL, CAROL + "@corp.io");
    final String erin = keycloak.createUser(ERIN, null);

    final var mi = new MiApi(clientToken(MIGRATION_CLIENT));
    final String optimizeServerId = mi.optimizeResourceServerId();
    mi.post("/api/roles", Map.of("name", ADMIN_ROLE, "description", "Optimize administrators"));
    mi.post(
        "/api/roles/" + encode(ADMIN_ROLE) + "/permissions",
        Map.of("definition", "write:*", "resourceServerId", optimizeServerId));
    mi.post("/api/roles", Map.of("name", "Operate", "description", "Operate only"));
    mi.post("/api/users/" + alice + "/roles", Map.of("roleName", "Optimize"));
    mi.post("/api/users/" + bob + "/roles", Map.of("roleName", "Operate"));
    mi.post("/api/users/" + carol + "/roles", Map.of("roleName", ADMIN_ROLE));

    mi.post("/api/groups", Map.of("name", "analysts"));
    final String analysts = mi.idByName("/api/groups", "name", "analysts");
    mi.post("/api/groups/" + analysts + "/users", Map.of("userId", erin));
    mi.post("/api/groups/" + analysts + "/roles", Map.of("roleName", "Optimize"));

    mi.post("/api/clients", Map.of("name", REPORTING, "type", "M2M"));
    mi.post("/api/clients", Map.of("name", ZEEBE_WORKER, "type", "M2M"));
    final String reporting = mi.idByName("/api/clients", "clientId", REPORTING);
    final String worker = mi.idByName("/api/clients", "clientId", ZEEBE_WORKER);
    mi.post(
        "/api/clients/" + reporting + "/permissions",
        Map.of("definition", "write:*", "resourceServerId", optimizeServerId));

    mi.post("/api/tenants", Map.of("tenantId", TENANT, "name", "Tenant A"));
    mi.post("/api/tenants/" + TENANT + "/users", Map.of("userIds", List.of(alice)));
    mi.post("/api/tenants/" + TENANT + "/groups", Map.of("groupIds", List.of(analysts)));
    mi.post(
        "/api/tenants/" + TENANT + "/applications", Map.of("applicationIds", List.of(REPORTING)));

    return Map.of(
        REPORTING, mi.get("/api/clients/" + reporting).get("secret").asText(),
        ZEEBE_WORKER, mi.get("/api/clients/" + worker).get("secret").asText());
  }

  private static String token(final String form) {
    try (final var http = HttpClient.newHttpClient()) {
      final var response =
          http.send(
              HttpRequest.newBuilder(URI.create(tokenUri()))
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

  private static String encode(final String value) {
    return URLEncoder.encode(value, StandardCharsets.UTF_8).replace("+", "%20");
  }

  private static JsonNode send(final HttpRequest request) throws Exception {
    try (final var http = HttpClient.newHttpClient()) {
      final var response = http.send(request, BodyHandlers.ofString());
      assertThat(response.statusCode())
          .as("%s %s: %s", request.method(), request.uri(), response.body())
          .isBetween(200, 299);
      return response.body().isBlank() ? JSON.createObjectNode() : JSON.readTree(response.body());
    }
  }

  /** The calls of the Management Identity API that the seeding needs. */
  private static final class MiApi {
    private final String token;

    private MiApi(final String token) {
      this.token = token;
    }

    JsonNode get(final String path) throws Exception {
      return send(request(path).GET().build());
    }

    void post(final String path, final Object body) throws Exception {
      send(
          request(path)
              .header("Content-Type", "application/json")
              .POST(HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(body)))
              .build());
    }

    String idByName(final String path, final String field, final String name) throws Exception {
      for (final JsonNode entry : get(path)) {
        if (name.equals(entry.get(field).asText())) {
          return entry.get("id").asText();
        }
      }
      throw new IllegalStateException("No " + name + " in " + path);
    }

    /** The id the permission calls expect for the Optimize resource server. */
    String optimizeResourceServerId() throws Exception {
      for (final JsonNode permission : get("/api/roles/Optimize/permissions")) {
        if (OPTIMIZE_AUDIENCE.equals(permission.get("resourceServerAudience").asText())) {
          return permission.get("resourceServerId").asText();
        }
      }
      throw new IllegalStateException(
          "The Optimize role has no permission on " + OPTIMIZE_AUDIENCE);
    }

    private HttpRequest.Builder request(final String path) {
      return HttpRequest.newBuilder(URI.create(identityUrl() + path))
          .header("Accept", "application/json")
          .header("Authorization", "Bearer " + token);
    }
  }

  /** Identity has no API to create users, so they come from the Keycloak admin API. */
  private static final class KeycloakAdmin {
    private final String base = KEYCLOAK.getAuthServerUrl() + "/admin/realms/" + REALM;
    private final String token;

    private KeycloakAdmin() throws Exception {
      final var form = "grant_type=password&client_id=admin-cli&username=admin&password=admin";
      try (final var http = HttpClient.newHttpClient()) {
        final var response =
            http.send(
                HttpRequest.newBuilder(
                        URI.create(
                            KEYCLOAK.getAuthServerUrl()
                                + "/realms/master/protocol/openid-connect/token"))
                    .header("Content-Type", "application/x-www-form-urlencoded")
                    .POST(HttpRequest.BodyPublishers.ofString(form))
                    .build(),
                BodyHandlers.ofString());
        token = JSON.readTree(response.body()).get("access_token").asText();
      }
    }

    void enableDirectAccessGrants(final String clientId) throws Exception {
      final JsonNode clients = send(request("/clients?clientId=" + clientId).GET().build());
      send(
          request("/clients/" + clients.get(0).get("id").asText())
              .header("Content-Type", "application/json")
              .PUT(HttpRequest.BodyPublishers.ofString("{\"directAccessGrantsEnabled\":true}"))
              .build());
    }

    String createUser(final String username, final String email) throws Exception {
      final ObjectNode user = JSON.createObjectNode();
      user.put("username", username);
      user.put("firstName", username);
      user.put("lastName", "Test");
      if (email != null) {
        user.put("email", email);
        user.put("emailVerified", true);
      }
      user.put("enabled", true);
      user.putArray("credentials")
          .addObject()
          .put("type", "password")
          .put("value", PASSWORD)
          .put("temporary", false);
      send(
          request("/users")
              .header("Content-Type", "application/json")
              .POST(HttpRequest.BodyPublishers.ofString(user.toString()))
              .build());
      return send(request("/users?exact=true&username=" + username).GET().build())
          .get(0)
          .get("id")
          .asText();
    }

    private HttpRequest.Builder request(final String path) {
      return HttpRequest.newBuilder(URI.create(base + path))
          .header("Accept", "application/json")
          .header("Authorization", "Bearer " + token);
    }
  }
}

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
import io.camunda.identity.sdk.Identity;
import io.camunda.optimize.service.util.configuration.MiMigrationConfiguration;
import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse.BodyHandlers;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.Network;
import org.testcontainers.containers.wait.strategy.HttpWaitStrategy;
import org.testcontainers.utility.DockerImageName;

/**
 * A real Management Identity in OIDC mode on a real Microsoft Entra ID tenant, with mapping rules
 * as its only source of access, as an Entra install of 8.10 has it.
 *
 * <p>The tenant is set up by {@code scripts/entra-setup.sh} of identity-migration-scenarios, which
 * writes the env file this fixture reads. The file holds secrets, so its path comes from the system
 * property {@code entra.env.file} or the variable {@code ENTRA_ENV_FILE}; without it, the tests
 * that use this fixture are skipped (see {@link #configured()}).
 */
public final class EntraManagementIdentityTestFixture {

  public static final String ADMIN_ROLE = "Optimize Admins";
  public static final String OPTIMIZE_ROLE = "Optimize";
  public static final String TENANT = "tenant-a";

  public static final String ALICE = "alice";
  public static final String BOB = "bob";
  public static final String CAROL = "carol";
  public static final String DAVE = "dave";
  public static final String ERIN = "erin";
  public static final String FRANK = "frank";
  public static final String CI_PIPELINE = "ci-pipeline";
  public static final String OTHER_CLIENT = "other-client";

  private static final String READ_ROLE = "Migration Reader";
  private static final String ENV_FILE_PROPERTY = "entra.env.file";
  private static final String ENV_FILE_VARIABLE = "ENTRA_ENV_FILE";
  private static final ObjectMapper JSON = new ObjectMapper();

  private static Map<String, String> env;
  private static Network network;
  private static GenericContainer<?> postgres;
  private static GenericContainer<?> identity;

  private EntraManagementIdentityTestFixture() {}

  /** Whether an Entra tenant is configured; tests use it in {@code @EnabledIf}. */
  public static boolean configured() {
    final Path file = envFile();
    return file != null && Files.isReadable(file);
  }

  /** Reads the env file, for tests that need tokens but not Management Identity. */
  public static synchronized void loadEnv() {
    if (env == null) {
      env = readEnv();
    }
  }

  /** Starts Management Identity and seeds it, once per JVM. */
  public static synchronized void start() {
    if (identity != null) {
      return;
    }
    loadEnv();
    network = Network.newNetwork();
    postgres =
        new GenericContainer<>(DockerImageName.parse("postgres:16-alpine"))
            .withEnv("POSTGRES_DB", "identity")
            .withEnv("POSTGRES_USER", "identity")
            .withEnv("POSTGRES_PASSWORD", "identity")
            .withNetwork(network)
            .withNetworkAliases("postgres");
    postgres.start();
    identity = identity();
    identity.start();
    try {
      seed();
    } catch (final Exception e) {
      throw new IllegalStateException("Could not seed Management Identity", e);
    }
  }

  public static String issuerUri() {
    return "https://login.microsoftonline.com/" + env("ENTRA_TENANT_ID") + "/v2.0";
  }

  public static String tokenUri() {
    return "https://login.microsoftonline.com/" + env("ENTRA_TENANT_ID") + "/oauth2/v2.0/token";
  }

  public static String identityUrl() {
    return "http://" + identity.getHost() + ":" + identity.getMappedPort(8080);
  }

  public static String optimizeAudience() {
    return env("OPTIMIZE_API_AUDIENCE");
  }

  /** The id of the app a user signs in through, the {@code azp} of every user token here. */
  public static String optimizeClientId() {
    return env("OPTIMIZE_CLIENT_ID");
  }

  public static String clientId(final String client) {
    return switch (client) {
      case CI_PIPELINE -> env("CI_PIPELINE_CLIENT_ID");
      case OTHER_CLIENT -> env("OTHER_CLIENT_CLIENT_ID");
      default -> throw new IllegalArgumentException(client);
    };
  }

  public static String upn(final String user) {
    return env("ENTRA_USER_" + user.toUpperCase() + "_UPN");
  }

  public static String optimizeUsersGroup() {
    return env("ENTRA_GROUP_OPTIMIZE_USERS");
  }

  /**
   * Optimize's properties for its OIDC login and bearer tokens, with the claims the docs recommend
   * for Entra: a user token also carries {@code azp}, so without prefer-username-claim every user
   * would be taken for a client (finding 18).
   */
  public static Map<String, String> oidcProperties() {
    final String prefix = "camunda.security.authentication.oidc.";
    final String tenant = "https://login.microsoftonline.com/" + env("ENTRA_TENANT_ID");
    final Map<String, String> properties = new HashMap<>();
    properties.put(prefix + "issuer-uri", issuerUri());
    properties.put(prefix + "authorization-uri", tenant + "/oauth2/v2.0/authorize");
    properties.put(prefix + "token-uri", tokenUri());
    properties.put(prefix + "jwk-set-uri", tenant + "/discovery/v2.0/keys");
    properties.put(prefix + "client-id", optimizeClientId());
    properties.put(prefix + "client-secret", env("OPTIMIZE_CLIENT_SECRET"));
    properties.put(prefix + "username-claim", "preferred_username");
    properties.put(prefix + "client-id-claim", "azp");
    properties.put(prefix + "prefer-username-claim", "true");
    properties.put(prefix + "audiences", optimizeAudience());
    return properties;
  }

  /** The properties of Optimize in Management Identity mode on Entra. */
  public static Map<String, String> identityProperties() {
    return Map.of(
        "camunda.identity.type",
        "MICROSOFT",
        "camunda.identity.issuer",
        issuerUri(),
        "camunda.identity.issuerBackendUrl",
        issuerUri(),
        "camunda.identity.clientId",
        optimizeClientId(),
        "camunda.identity.clientSecret",
        env("OPTIMIZE_CLIENT_SECRET"),
        "camunda.identity.audience",
        optimizeAudience(),
        "camunda.identity.baseUrl",
        identityUrl());
  }

  /** A user's token for Optimize, as a sign-in through the Optimize app gets it. */
  public static String userToken(final String user) {
    final String key = "ENTRA_USER_" + user.toUpperCase();
    return token(
        Map.of(
            "grant_type", "password",
            "client_id", optimizeClientId(),
            "client_secret", env("OPTIMIZE_CLIENT_SECRET"),
            "username", env(key + "_UPN"),
            "password", env(key + "_PASSWORD"),
            "scope", "api://" + optimizeClientId() + "/access"));
  }

  /** A client's token for Optimize. */
  public static String clientToken(final String client) {
    final String key = client.toUpperCase().replace('-', '_');
    return clientToken(
        env(key + "_CLIENT_ID"),
        env(key + "_CLIENT_SECRET"),
        "api://" + optimizeClientId() + "/.default");
  }

  /** A client's token for another resource, e.g. the Web Modeler API. */
  public static String clientToken(final String client, final String scope) {
    final String key = client.toUpperCase().replace('-', '_');
    return clientToken(env(key + "_CLIENT_ID"), env(key + "_CLIENT_SECRET"), scope);
  }

  /**
   * A client's token from the v1 endpoint. Entra issues the version the resource app asks for in
   * its manifest ({@code requestedAccessTokenVersion}), whatever the endpoint, so this is only a v1
   * token when the Optimize app is left at the default of a new app registration.
   */
  public static String v1ClientToken(final String client) {
    final String key = client.toUpperCase().replace('-', '_');
    return token(
        "https://login.microsoftonline.com/" + env("ENTRA_TENANT_ID") + "/oauth2/token",
        Map.of(
            "grant_type",
            "client_credentials",
            "client_id",
            env(key + "_CLIENT_ID"),
            "client_secret",
            env(key + "_CLIENT_SECRET"),
            "resource",
            "api://" + optimizeClientId()));
  }

  public static String webModelerAudience() {
    return env("WEBMODELER_API_AUDIENCE");
  }

  /** The token of the client the migration reads Management Identity with. */
  public static String migrationClientToken() {
    return clientToken(
        env("MIGRATION_CLIENT_ID"), env("MIGRATION_CLIENT_SECRET"), migrationScope());
  }

  /** The settings of the migration, reading with a client that may only read. */
  public static MiMigrationConfiguration migrationSettings() {
    final var settings = new MiMigrationConfiguration();
    settings.setBaseUrl(identityUrl());
    settings.setTokenUrl(tokenUri());
    settings.setClientId(env("MIGRATION_CLIENT_ID"));
    settings.setClientSecret(env("MIGRATION_CLIENT_SECRET"));
    settings.setScope(migrationScope());
    settings.setOptimizeAudience(optimizeAudience());
    settings.setAdminRoles(ADMIN_ROLE);
    settings.setWaitTimeout("10s");
    return settings;
  }

  private static String migrationScope() {
    return "api://" + env("MI_CLIENT_ID") + "/.default";
  }

  private static GenericContainer<?> identity() {
    return new GenericContainer<>(DockerImageName.parse("camunda/identity").withTag(identityTag()))
        .withEnv("SPRING_PROFILES_ACTIVE", "oidc")
        .withEnv("IDENTITY_AUTH_PROVIDER_TYPE", "MICROSOFT")
        .withEnv("IDENTITY_AUTH_PROVIDER_ISSUER_URL", issuerUri())
        .withEnv("IDENTITY_AUTH_PROVIDER_BACKEND_URL", issuerUri())
        .withEnv("IDENTITY_CLIENT_ID", env("MI_CLIENT_ID"))
        .withEnv("IDENTITY_CLIENT_SECRET", env("MI_CLIENT_SECRET"))
        .withEnv("IDENTITY_AUDIENCE", env("MI_AUDIENCE"))
        .withEnv("CAMUNDA_IDENTITY_TYPE", "MICROSOFT")
        .withEnv("CAMUNDA_IDENTITY_AUDIENCE", env("MI_AUDIENCE"))
        .withEnv("CAMUNDA_IDENTITY_CLIENTID", env("MI_CLIENT_ID"))
        .withEnv("CAMUNDA_IDENTITY_CLIENTSECRET", env("MI_CLIENT_SECRET"))
        .withEnv("CAMUNDA_OPTIMIZE_AUDIENCE", optimizeAudience())
        .withEnv("CAMUNDA_WEBMODELER_AUDIENCE", env("WEBMODELER_API_AUDIENCE"))
        .withEnv("CAMUNDA_WEBMODELER_PUBLIC_AUDIENCE", env("WEBMODELER_PUBLIC_API_AUDIENCE"))
        .withEnv("MULTITENANCY_ENABLED", "true")
        .withEnv("RESOURCE_PERMISSIONS_ENABLED", "false")
        .withEnv("IDENTITY_DATABASE_HOST", "postgres")
        .withEnv("IDENTITY_DATABASE_PORT", "5432")
        .withEnv("IDENTITY_DATABASE_NAME", "identity")
        .withEnv("IDENTITY_DATABASE_USERNAME", "identity")
        .withEnv("IDENTITY_DATABASE_PASSWORD", "identity")
        // the client that seeds the rules below; in OIDC mode only a rule grants access
        .withEnv("IDENTITY_MAPPING_RULES_0_NAME", "seeder")
        .withEnv("IDENTITY_MAPPING_RULES_0_CLAIM_NAME", "azp")
        .withEnv("IDENTITY_MAPPING_RULES_0_CLAIM_VALUE", env("SEEDER_CLIENT_ID"))
        .withEnv("IDENTITY_MAPPING_RULES_0_OPERATOR", "EQUALS")
        .withEnv("IDENTITY_MAPPING_RULES_0_RULE_TYPE", "ROLE")
        .withEnv("IDENTITY_MAPPING_RULES_0_APPLIED_ROLE_NAMES_0", "ManagementIdentity")
        .withEnv("MANAGEMENT_ENDPOINT_HEALTH_PROBES_ENABLED", "true")
        .withEnv("MANAGEMENT_HEALTH_READINESSSTATE_ENABLED", "true")
        .withNetwork(network)
        .withNetworkAliases("identity")
        .withExposedPorts(8080, 8082)
        .waitingFor(
            new HttpWaitStrategy()
                .forPort(8082)
                .forPath("/actuator/health/readiness")
                .forStatusCode(200)
                .withStartupTimeout(Duration.ofMinutes(5)));
  }

  private static String identityTag() {
    final String version = Identity.class.getPackage().getImplementationVersion();
    return System.getProperty("identity.docker.image.version", version);
  }

  /**
   * The rules of an Entra install: by group, by object id, by user name, by client. MI never
   * matches the EQUALS rules on the groups list claim, only the CONTAINS one, and frank's groups
   * overflow his token.
   */
  private static void seed() throws Exception {
    final var mi =
        new MiApi(
            clientToken(env("SEEDER_CLIENT_ID"), env("SEEDER_CLIENT_SECRET"), migrationScope()));
    mi.post("/api/roles", Map.of("name", ADMIN_ROLE, "description", "Optimize administrators"));
    mi.post(
        "/api/roles/" + encode(ADMIN_ROLE) + "/permissions",
        Map.of(
            "definition", "write:*", "resourceServerId", mi.resourceServerId(optimizeAudience())));
    mi.post("/api/roles", Map.of("name", READ_ROLE, "description", "Reads Identity"));
    mi.post(
        "/api/roles/" + encode(READ_ROLE) + "/permissions",
        Map.of("definition", "read", "resourceServerId", mi.resourceServerId(env("MI_AUDIENCE"))));
    mi.post("/api/tenants", Map.of("tenantId", TENANT, "name", "Tenant A"));

    mi.rule("optimize-users", "groups", optimizeUsersGroup(), "EQUALS", OPTIMIZE_ROLE, null);
    mi.rule("optimize-users-tenant", "groups", optimizeUsersGroup(), "EQUALS", null, TENANT);
    mi.rule("bob", "oid", env("ENTRA_USER_BOB_OID"), "EQUALS", OPTIMIZE_ROLE, null);
    mi.rule("carol", "preferred_username", upn(CAROL), "EQUALS", ADMIN_ROLE, null);
    mi.rule("devops", "groups", env("ENTRA_GROUP_DEVOPS"), "CONTAINS", OPTIMIZE_ROLE, null);
    mi.rule("ci-pipeline", "azp", clientId(CI_PIPELINE), "EQUALS", OPTIMIZE_ROLE, null);
    mi.rule("ci-pipeline-tenant", "azp", clientId(CI_PIPELINE), "EQUALS", null, TENANT);
    mi.rule("migration", "azp", env("MIGRATION_CLIENT_ID"), "EQUALS", READ_ROLE, null);
  }

  private static String clientToken(
      final String clientId, final String secret, final String scope) {
    return token(
        Map.of(
            "grant_type", "client_credentials",
            "client_id", clientId,
            "client_secret", secret,
            "scope", scope));
  }

  private static String token(final Map<String, String> form) {
    return token(tokenUri(), form);
  }

  private static String token(final String tokenUri, final Map<String, String> form) {
    final String body =
        String.join(
            "&",
            form.entrySet().stream().map(e -> e.getKey() + "=" + encode(e.getValue())).toList());
    try (final var http = HttpClient.newHttpClient()) {
      final var response =
          http.send(
              HttpRequest.newBuilder(URI.create(tokenUri))
                  .header("Content-Type", "application/x-www-form-urlencoded")
                  .POST(HttpRequest.BodyPublishers.ofString(body))
                  .build(),
              BodyHandlers.ofString());
      final JsonNode json = JSON.readTree(response.body());
      // the error, never the request: it carries a secret
      assertThat(response.statusCode())
          .as("token response: %s", json.path("error_description").asText())
          .isEqualTo(200);
      return json.get("access_token").asText();
    } catch (final IOException | InterruptedException e) {
      throw new IllegalStateException("Could not get a token from Entra", e);
    }
  }

  private static String env(final String key) {
    final String value = env.get(key);
    if (value == null || value.isBlank()) {
      throw new IllegalStateException(key + " is not set in " + envFile());
    }
    return value;
  }

  private static Path envFile() {
    final String path = System.getProperty(ENV_FILE_PROPERTY, System.getenv(ENV_FILE_VARIABLE));
    return path == null || path.isBlank() ? null : Path.of(path);
  }

  private static Map<String, String> readEnv() {
    final Map<String, String> values = new HashMap<>();
    try {
      for (final String line : Files.readAllLines(envFile())) {
        final String trimmed = line.strip();
        final int equals = trimmed.indexOf('=');
        if (trimmed.startsWith("#") || equals < 1) {
          continue;
        }
        values.put(trimmed.substring(0, equals), unquote(trimmed.substring(equals + 1)));
      }
    } catch (final IOException e) {
      throw new IllegalStateException("Could not read " + envFile(), e);
    }
    return values;
  }

  private static String unquote(final String value) {
    final boolean quoted =
        value.length() > 1
            && (value.startsWith("\"") && value.endsWith("\"")
                || value.startsWith("'") && value.endsWith("'"));
    return quoted ? value.substring(1, value.length() - 1) : value;
  }

  private static String encode(final String value) {
    return URLEncoder.encode(value, StandardCharsets.UTF_8).replace("+", "%20");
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

    void rule(
        final String name,
        final String claimName,
        final String claimValue,
        final String operator,
        final String role,
        final String tenant)
        throws Exception {
      final Map<String, Object> body = new HashMap<>();
      body.put("name", name);
      body.put("claimName", claimName);
      body.put("claimValue", claimValue);
      body.put("operator", operator);
      body.put("type", role != null ? "ROLE" : "TENANT");
      body.put("appliedRoleNames", role != null ? List.of(role) : List.of());
      body.put("appliedTenantIds", tenant != null ? List.of(tenant) : List.of());
      post("/api/mapping-rules", body);
    }

    /** The id the permission calls expect for the resource server of an audience. */
    String resourceServerId(final String audience) throws Exception {
      for (final JsonNode role : get("/api/roles")) {
        for (final JsonNode permission :
            get("/api/roles/" + encode(role.get("name").asText()) + "/permissions")) {
          if (audience.equals(permission.path("resourceServerAudience").asText())) {
            return permission.get("resourceServerId").asText();
          }
        }
      }
      throw new IllegalStateException("No role has a permission on " + audience);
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

    private HttpRequest.Builder request(final String path) {
      return HttpRequest.newBuilder(URI.create(identityUrl() + path))
          .header("Accept", "application/json")
          .header("Authorization", "Bearer " + token);
    }
  }
}

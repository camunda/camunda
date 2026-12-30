/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.optimize.service.security.migration.mi;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.camunda.optimize.service.security.migration.mi.Mi.Client;
import io.camunda.optimize.service.security.migration.mi.Mi.ClientWithPermissions;
import io.camunda.optimize.service.security.migration.mi.Mi.Group;
import io.camunda.optimize.service.security.migration.mi.Mi.GroupWithRolesAndUsers;
import io.camunda.optimize.service.security.migration.mi.Mi.MappingRule;
import io.camunda.optimize.service.security.migration.mi.Mi.Mode;
import io.camunda.optimize.service.security.migration.mi.Mi.Role;
import io.camunda.optimize.service.security.migration.mi.Mi.RoleWithPermissions;
import io.camunda.optimize.service.security.migration.mi.Mi.Snapshot;
import io.camunda.optimize.service.security.migration.mi.Mi.Tenant;
import io.camunda.optimize.service.security.migration.mi.Mi.TenantWithMembers;
import io.camunda.optimize.service.security.migration.mi.Mi.User;
import io.camunda.optimize.service.security.migration.mi.Mi.UserWithRoles;
import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * Reads Management Identity through its REST API with a client-credentials token, as the 8.8
 * Identity Migration App does. Not through the Identity SDK, which only answers per-token questions
 * and cannot list roles, users, groups or tenant assignments. It needs its own client with read
 * access to the Identity API.
 *
 * <p>The setup is detected: {@code /api/mapping-rules} answers only with an external IdP (OIDC),
 * and is a 404 with Keycloak.
 */
public class ManagementIdentityClient implements SnapshotSource {

  static final String ROLES = "/api/roles";
  static final String ROLE_PERMISSIONS = "/api/roles/%s/permissions";
  static final String USERS = "/api/users?page=%d&resultSize=%d";
  static final String USER_ROLES = "/api/users/%s/roles";
  static final String GROUPS = "/api/groups?page=%d&resultSize=%d";
  static final String GROUP_ROLES = "/api/groups/%s/roles";
  static final String GROUP_USERS = "/api/groups/%s/users";
  static final String CLIENTS = "/api/clients";
  static final String CLIENT_PERMISSIONS = "/api/clients/%s/permissions";
  static final String MAPPING_RULES = "/api/mapping-rules";
  static final String TENANTS = "/api/tenants";
  static final String TENANT_USERS = "/api/tenants/%s/users";
  static final String TENANT_GROUPS = "/api/tenants/%s/groups";
  static final String TENANT_APPLICATIONS = "/api/tenants/%s/applications";

  private final URI baseUrl;
  private final URI tokenUrl;
  private final String clientId;
  private final String clientSecret;
  private final String audience;
  private final String scope;
  private final int pageSize;
  private final HttpClient http;
  private final ObjectMapper json =
      new ObjectMapper().configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);

  public ManagementIdentityClient(
      final URI baseUrl,
      final URI tokenUrl,
      final String clientId,
      final String clientSecret,
      final String audience,
      final String scope,
      final int pageSize) {
    this.baseUrl = baseUrl;
    this.tokenUrl = tokenUrl;
    this.clientId = clientId;
    this.clientSecret = clientSecret;
    this.audience = audience;
    this.scope = scope;
    this.pageSize = pageSize;
    http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
  }

  @Override
  public Snapshot read() throws MiUnavailableException {
    return new Session(fetchToken()).readSnapshot();
  }

  private String fetchToken() throws MiUnavailableException {
    String form =
        "grant_type=client_credentials&client_id=%s&client_secret=%s"
            .formatted(enc(clientId), enc(clientSecret));
    if (audience != null && !audience.isBlank()) {
      form += "&audience=" + enc(audience);
    }
    if (scope != null && !scope.isBlank()) {
      form += "&scope=" + enc(scope);
    }
    final HttpResponse<String> response =
        send(
            HttpRequest.newBuilder(tokenUrl)
                .timeout(Duration.ofSeconds(10))
                .header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString(form))
                .build());
    if (response.statusCode() != 200) {
      throw new MiUnavailableException(
          "Token endpoint answered " + response.statusCode() + " for the migration client");
    }
    final String token;
    try {
      token = json.readTree(response.body()).path("access_token").asText(null);
    } catch (final IOException e) {
      throw new MiUnavailableException("Unreadable token response", e);
    }
    if (token == null) {
      throw new MiUnavailableException("Token response has no access_token");
    }
    return token;
  }

  /** One read of Management Identity, authorized by one token. */
  private HttpResponse<String> send(final HttpRequest request) throws MiUnavailableException {
    try {
      return http.send(request, HttpResponse.BodyHandlers.ofString());
    } catch (final IOException e) {
      throw new MiUnavailableException("Management Identity is unreachable: " + e.getMessage(), e);
    } catch (final InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new MiUnavailableException("Interrupted while reading Management Identity", e);
    }
  }

  private static String enc(final String value) {
    return URLEncoder.encode(value, StandardCharsets.UTF_8).replace("+", "%20");
  }

  private final class Session {

    private final String token;

    private Session(final String token) {
      this.token = token;
    }

    Snapshot readSnapshot() throws MiUnavailableException {
      final List<RoleWithPermissions> roles = readRoles();
      final Optional<List<MappingRule>> mappingRules =
          getIfFound(MAPPING_RULES, new TypeReference<>() {});
      final Mode mode = mappingRules.isPresent() ? Mode.OIDC : Mode.KEYCLOAK;
      if (mode == Mode.OIDC) {
        return new Snapshot(
            mode, roles, List.of(), List.of(), List.of(), mappingRules.get(), readTenants(false));
      }
      return new Snapshot(
          mode, roles, readUsers(), readGroups(), readClients(), List.of(), readTenants(true));
    }

    private List<RoleWithPermissions> readRoles() throws MiUnavailableException {
      final List<RoleWithPermissions> roles = new ArrayList<>();
      for (final Role role : get(ROLES, new TypeReference<List<Role>>() {})) {
        roles.add(
            new RoleWithPermissions(
                role, get(ROLE_PERMISSIONS.formatted(enc(role.name())), new TypeReference<>() {})));
      }
      return roles;
    }

    private List<UserWithRoles> readUsers() throws MiUnavailableException {
      final List<UserWithRoles> users = new ArrayList<>();
      for (final User user : pages(USERS, new TypeReference<List<User>>() {})) {
        users.add(
            new UserWithRoles(
                user, get(USER_ROLES.formatted(enc(user.id())), new TypeReference<>() {})));
      }
      return users;
    }

    private List<GroupWithRolesAndUsers> readGroups() throws MiUnavailableException {
      final List<GroupWithRolesAndUsers> groups = new ArrayList<>();
      for (final Group group : pages(GROUPS, new TypeReference<List<Group>>() {})) {
        final String id = enc(group.id());
        groups.add(
            new GroupWithRolesAndUsers(
                group,
                get(GROUP_ROLES.formatted(id), new TypeReference<>() {}),
                get(GROUP_USERS.formatted(id), new TypeReference<>() {})));
      }
      return groups;
    }

    private List<ClientWithPermissions> readClients() throws MiUnavailableException {
      final List<ClientWithPermissions> clients = new ArrayList<>();
      for (final Client client : get(CLIENTS, new TypeReference<List<Client>>() {})) {
        clients.add(
            new ClientWithPermissions(
                client,
                get(CLIENT_PERMISSIONS.formatted(enc(client.id())), new TypeReference<>() {})));
      }
      return clients;
    }

    /** Only Keycloak mode lists tenant members; with an external IdP they come from tokens. */
    private List<TenantWithMembers> readTenants(final boolean withMembers)
        throws MiUnavailableException {
      final List<TenantWithMembers> tenants = new ArrayList<>();
      for (final Tenant tenant : get(TENANTS, new TypeReference<List<Tenant>>() {})) {
        if (!withMembers) {
          tenants.add(new TenantWithMembers(tenant, List.of(), List.of(), List.of()));
          continue;
        }
        final String id = enc(tenant.tenantId());
        tenants.add(
            new TenantWithMembers(
                tenant,
                get(TENANT_USERS.formatted(id), new TypeReference<>() {}),
                get(TENANT_GROUPS.formatted(id), new TypeReference<>() {}),
                get(TENANT_APPLICATIONS.formatted(id), new TypeReference<>() {})));
      }
      return tenants;
    }

    private <T> List<T> pages(final String pathTemplate, final TypeReference<List<T>> type)
        throws MiUnavailableException {
      final List<T> all = new ArrayList<>();
      for (int page = 0; ; page++) {
        final List<T> batch = get(pathTemplate.formatted(page, pageSize), type);
        all.addAll(batch);
        if (batch.size() < pageSize) {
          return all;
        }
      }
    }

    private <T> T get(final String path, final TypeReference<T> type)
        throws MiUnavailableException {
      return getIfFound(path, type)
          .orElseThrow(
              () -> new MiUnavailableException("Management Identity answered 404 for GET " + path));
    }

    private <T> Optional<T> getIfFound(final String path, final TypeReference<T> type)
        throws MiUnavailableException {
      final HttpResponse<String> response =
          send(
              HttpRequest.newBuilder(baseUrl.resolve(path))
                  .timeout(Duration.ofSeconds(10))
                  .header("Authorization", "Bearer " + token)
                  .header("Accept", "application/json")
                  .GET()
                  .build());
      if (response.statusCode() == 404) {
        return Optional.empty();
      }
      if (response.statusCode() != 200) {
        throw new MiUnavailableException(
            "Management Identity answered " + response.statusCode() + " for GET " + path);
      }
      try {
        return Optional.of(json.readValue(response.body(), type));
      } catch (final IOException e) {
        throw new MiUnavailableException("Unreadable answer for GET " + path, e);
      }
    }
  }
}

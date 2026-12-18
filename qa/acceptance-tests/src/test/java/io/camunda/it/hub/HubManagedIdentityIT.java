/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.it.hub;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

import com.github.tomakehurst.wiremock.junit5.WireMockExtension;
import io.camunda.client.CamundaClient;
import io.camunda.client.api.command.FinalCommandStep;
import io.camunda.client.api.command.ProblemException;
import io.camunda.client.api.search.enums.OwnerType;
import io.camunda.client.api.search.enums.PermissionType;
import io.camunda.client.api.search.enums.ResourceType;
import io.camunda.configuration.data.SecondaryStorage.SecondaryStorageType;
import io.camunda.fanout.client.wiremock.FanoutStubs;
import io.camunda.fanout.protocol.FanoutProtocol;
import io.camunda.fanout.protocol.model.ApplyReportV1;
import io.camunda.fanout.protocol.model.ApplyResult;
import io.camunda.fanout.protocol.model.CloudEvent;
import io.camunda.fanout.protocol.model.PolicyChangeSetKind;
import io.camunda.fanout.protocol.model.PolicyChangeSetV1;
import io.camunda.fanout.protocol.model.PolicyDeletions;
import io.camunda.fanout.protocol.model.PolicyRole;
import io.camunda.fanout.protocol.model.PolicyUpserts;
import io.camunda.zeebe.protocol.Protocol;
import io.camunda.zeebe.qa.util.cluster.TestStandaloneBroker;
import io.camunda.zeebe.qa.util.junit.ZeebeIntegration;
import io.camunda.zeebe.qa.util.junit.ZeebeIntegration.TestZeebe;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpRequest.BodyPublishers;
import java.net.http.HttpResponse.BodyHandlers;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * A hub-managed physical tenant takes its identity data only from Hub. Every change through the
 * identity APIs is rejected as forbidden and changes nothing, while a policy update from Hub still
 * applies. The engine tests cover the exact rejection of each command; this test shows the
 * rejection reaches an API client. A WireMock server stands in for Hub.
 */
@ZeebeIntegration
final class HubManagedIdentityIT {

  @RegisterExtension static final WireMockExtension HUB = WireMockExtension.newInstance().build();

  private static final String TARGET =
      "physical-tenant:hub-managed-identity-it:" + UUID.randomUUID();
  private static final String NOT_FROM_HUB = "to be part of a policy update from Hub";
  private static final String USER_FROM_IDENTITY_PROVIDER = "come from its identity provider";
  private static final Duration TIMEOUT = Duration.ofSeconds(30);

  // authorizations are off, so only the Hub check can forbid a change
  @TestZeebe(autoStart = false, purgeAfterEach = false)
  private static final TestStandaloneBroker BROKER =
      new TestStandaloneBroker().withAuthorizationsDisabled();

  private static CamundaClient client;

  @BeforeAll
  static void startBroker() {
    HUB.stubFor(FanoutStubs.noEvent());
    HUB.stubFor(FanoutStubs.acceptReports());
    BROKER
        .withSecondaryStorageType(SecondaryStorageType.rdbms)
        .withDataConfig(
            data -> {
              final var rdbms = data.getSecondaryStorage().getRdbms();
              rdbms.setUrl(
                  "jdbc:h2:mem:hub-managed-identity-"
                      + UUID.randomUUID()
                      + ";DB_CLOSE_DELAY=-1;MODE=PostgreSQL");
              rdbms.setUsername("sa");
              rdbms.setPassword("");
            })
        .withProperty("camunda.hub.base-url", HUB.baseUrl())
        .withProperty("camunda.hub.managed", true)
        .withProperty("camunda.hub.target", TARGET)
        // the first poll may come before the stubs exist; retry soon after it fails
        .withProperty("camunda.hub.fanout.backoff", "200ms")
        .start()
        .awaitCompleteTopology();
    client = BROKER.newClientBuilder().build();
  }

  @AfterAll
  static void closeClient() {
    if (client != null) {
      client.close();
    }
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("identityChanges")
  void shouldRejectAnIdentityChange(
      final String change, final Function<CamundaClient, FinalCommandStep<?>> request) {
    assertForbidden(request, NOT_FROM_HUB);
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("userChanges")
  void shouldRejectAUserChange(
      final String change, final Function<CamundaClient, FinalCommandStep<?>> request) {
    assertForbidden(request, USER_FROM_IDENTITY_PROVIDER);
  }

  @Test
  void shouldRejectTheInitialAdminUser() throws Exception {
    // when
    final var response =
        HttpClient.newHttpClient()
            .send(
                HttpRequest.newBuilder()
                    .uri(BROKER.restAddress().resolve("/v2/setup/user"))
                    .header("Content-Type", "application/json")
                    .POST(
                        BodyPublishers.ofString(
                            """
                            {"username": "%s", "password": "password", "name": "Admin",
                             "email": "admin@example.com"}"""
                                .formatted(id("admin"))))
                    .build(),
                BodyHandlers.ofString());

    // then
    assertThat(response.statusCode()).as(response.body()).isEqualTo(403);
    assertThat(response.body()).contains(USER_FROM_IDENTITY_PROVIDER);
  }

  @Test
  void shouldApplyAPolicyUpdateButNotARejectedChange() {
    // given a role that the identity APIs could not create
    final var rejectedRoleId = id("role");
    assertForbidden(
        c -> c.newCreateRoleCommand().roleId(rejectedRoleId).name("Rejected"), NOT_FROM_HUB);

    // when Hub's feed holds a change set that creates a role
    final var roleId = id("role");
    HUB.stubFor(
        FanoutStubs.event(
            TARGET,
            0,
            new CloudEvent(
                FanoutProtocol.SPEC_VERSION,
                "event-" + UUID.randomUUID(),
                TARGET,
                FanoutProtocol.POLICY_CHANGE_SET_V1,
                "1",
                null,
                null,
                new PolicyChangeSetV1(
                    "policy-" + UUID.randomUUID(),
                    "Policy",
                    null,
                    0L,
                    1L,
                    PolicyChangeSetKind.DELTA,
                    new PolicyUpserts(
                        List.of(),
                        List.of(new PolicyRole(roleId, "Sales clerk", null)),
                        List.of(),
                        List.of(),
                        List.of(),
                        List.of()),
                    new PolicyDeletions(
                        List.of(), List.of(), List.of(), List.of(), List.of(), List.of())))));

    // then the role of the policy can be found, and the rejected one was never created; the
    // exporter writes in order, so the rejected role would be found by then
    await()
        .atMost(TIMEOUT)
        .untilAsserted(
            () ->
                assertThat(FanoutStubs.reports(HUB, TARGET))
                    .extracting(ApplyReportV1::result)
                    .containsExactly(ApplyResult.APPLIED));
    await()
        .atMost(TIMEOUT)
        .ignoreExceptionsInstanceOf(ProblemException.class)
        .untilAsserted(
            () ->
                assertThat(client.newRoleGetRequest(roleId).send().join().getRoleId())
                    .isEqualTo(roleId));
    assertThatThrownBy(() -> client.newRoleGetRequest(rejectedRoleId).send().join())
        .isInstanceOfSatisfying(
            ProblemException.class,
            problem -> assertThat(problem.details().getStatus()).isEqualTo(404));
  }

  private static void assertForbidden(
      final Function<CamundaClient, FinalCommandStep<?>> request, final String reason) {
    assertThatThrownBy(() -> request.apply(client).send().join())
        .isInstanceOfSatisfying(
            ProblemException.class,
            problem -> {
              assertThat(problem.details().getStatus())
                  .as(problem.details().getDetail())
                  .isEqualTo(403);
              assertThat(problem.details().getDetail()).contains(reason);
            });
  }

  private static Stream<Arguments> identityChanges() {
    // the Hub check comes before any lookup, so none of the entities has to exist
    final long authorizationKey = Protocol.encodePartitionId(Protocol.DEPLOYMENT_PARTITION, 1);
    return Stream.of(
        change("create tenant", c -> c.newCreateTenantCommand().tenantId(tenantId()).name("T")),
        change("update tenant", c -> c.newUpdateTenantCommand(tenantId()).name("T")),
        change("delete tenant", c -> c.newDeleteTenantCommand(tenantId())),
        change(
            "assign mapping rule to tenant",
            c ->
                c.newAssignMappingRuleToTenantCommand()
                    .mappingRuleId(id("rule"))
                    .tenantId(tenantId())),
        change("create role", c -> c.newCreateRoleCommand().roleId(id("role")).name("R")),
        change("update role", c -> c.newUpdateRoleCommand(id("role")).name("R").description("D")),
        change("delete role", c -> c.newDeleteRoleCommand(id("role"))),
        change(
            "assign role to mapping rule",
            c ->
                c.newAssignRoleToMappingRuleCommand().roleId(id("role")).mappingRuleId(id("rule"))),
        change(
            "unassign role from mapping rule",
            c ->
                c.newUnassignRoleFromMappingRuleCommand()
                    .roleId(id("role"))
                    .mappingRuleId(id("rule"))),
        change("create group", c -> c.newCreateGroupCommand().groupId(id("group")).name("G")),
        change(
            "update group", c -> c.newUpdateGroupCommand(id("group")).name("G").description("D")),
        change("delete group", c -> c.newDeleteGroupCommand(id("group"))),
        change(
            "assign mapping rule to group",
            c ->
                c.newAssignMappingRuleToGroupCommand()
                    .mappingRuleId(id("rule"))
                    .groupId(id("group"))),
        change(
            "create mapping rule",
            c ->
                c.newCreateMappingRuleCommand()
                    .mappingRuleId(id("rule"))
                    .name("M")
                    .claimName("department")
                    .claimValue("sales")),
        change(
            "update mapping rule",
            c ->
                c.newUpdateMappingRuleCommand(id("rule"))
                    .name("M")
                    .claimName("department")
                    .claimValue("sales")),
        change("delete mapping rule", c -> c.newDeleteMappingRuleCommand(id("rule"))),
        change(
            "create authorization",
            c ->
                c.newCreateAuthorizationCommand()
                    .ownerId(id("role"))
                    .ownerType(OwnerType.ROLE)
                    .resourceId("order-process")
                    .resourceType(ResourceType.PROCESS_DEFINITION)
                    .permissionTypes(PermissionType.READ_PROCESS_DEFINITION)),
        change(
            "update authorization",
            c ->
                c.newUpdateAuthorizationCommand(authorizationKey)
                    .ownerId(id("role"))
                    .ownerType(OwnerType.ROLE)
                    .resourceId("order-process")
                    .resourceType(ResourceType.PROCESS_DEFINITION)
                    .permissionTypes(PermissionType.READ_PROCESS_DEFINITION)),
        change("delete authorization", c -> c.newDeleteAuthorizationCommand(authorizationKey)));
  }

  private static Stream<Arguments> userChanges() {
    return Stream.of(
        change(
            "create user",
            c ->
                c.newCreateUserCommand()
                    .username(id("user"))
                    .password("password")
                    .name("U")
                    .email("user@example.com")),
        change("update user", c -> c.newUpdateUserCommand(id("user")).name("U")),
        change("delete user", c -> c.newDeleteUserCommand(id("user"))));
  }

  private static Arguments change(
      final String name, final Function<CamundaClient, FinalCommandStep<?>> request) {
    return Arguments.of(name, request);
  }

  /** A tenant ID within the limit of 31 characters. */
  private static String tenantId() {
    return "tenant-" + UUID.randomUUID().toString().substring(0, 8);
  }

  private static String id(final String kind) {
    return kind + "-" + UUID.randomUUID();
  }
}

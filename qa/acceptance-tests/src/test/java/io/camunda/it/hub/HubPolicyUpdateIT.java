/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.it.hub;

import static io.camunda.spring.utils.DatabaseTypeUtils.UNIFIED_CONFIG_PROPERTY_CAMUNDA_DATABASE_TYPE;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;
import static org.awaitility.Awaitility.await;

import com.github.tomakehurst.wiremock.client.MappingBuilder;
import com.github.tomakehurst.wiremock.junit5.WireMockExtension;
import io.camunda.fanout.client.wiremock.FanoutStubs;
import io.camunda.fanout.protocol.FanoutProtocol;
import io.camunda.fanout.protocol.model.ApplyReportV1;
import io.camunda.fanout.protocol.model.ApplyResult;
import io.camunda.fanout.protocol.model.CloudEvent;
import io.camunda.fanout.protocol.model.PolicyChangeSetKind;
import io.camunda.fanout.protocol.model.PolicyChangeSetV1;
import io.camunda.fanout.protocol.model.PolicyDeletions;
import io.camunda.fanout.protocol.model.PolicyGroup;
import io.camunda.fanout.protocol.model.PolicyMembership;
import io.camunda.fanout.protocol.model.PolicyRole;
import io.camunda.fanout.protocol.model.PolicyUpserts;
import io.camunda.zeebe.qa.util.cluster.TestStandaloneBroker;
import io.camunda.zeebe.qa.util.junit.ZeebeIntegration;
import io.camunda.zeebe.qa.util.junit.ZeebeIntegration.TestZeebe;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

/**
 * A hub-managed physical tenant reads the policy change sets from the feed of Hub over HTTP,
 * applies them on partition 1 and reports each outcome back to Hub. A WireMock server stands in for
 * Hub, with the stubs of the fan-out library.
 */
@ZeebeIntegration
final class HubPolicyUpdateIT {

  private static final Duration REPORT_TIMEOUT = Duration.ofSeconds(30);

  @RegisterExtension static final WireMockExtension HUB = WireMockExtension.newInstance().build();

  // each test reads its own feed, so a report of one test never counts for another; the protocol
  // wants a target of the form <kind>:<segment>[:<segment>...]
  private final String target = "physical-tenant:hub-policy-it:" + UUID.randomUUID();

  @TestZeebe
  private final TestStandaloneBroker broker =
      new TestStandaloneBroker()
          .withUnauthenticatedAccess()
          .withProperty(UNIFIED_CONFIG_PROPERTY_CAMUNDA_DATABASE_TYPE, "none")
          .withProperty("camunda.hub.base-url", HUB.baseUrl())
          .withProperty("camunda.hub.managed", true)
          .withProperty("camunda.hub.target", target)
          // the first poll may come before the stubs exist; retry soon after it fails
          .withProperty("camunda.hub.fanout.backoff", "200ms");

  @BeforeEach
  void stubHub() {
    HUB.stubFor(FanoutStubs.noEvent());
    HUB.stubFor(FanoutStubs.acceptReports());
  }

  @Test
  void shouldReportTwoPolicyUpdatesAsApplied() {
    // given
    final var policyId = "policy-" + UUID.randomUUID();
    final var group = new PolicyGroup("group-" + UUID.randomUUID(), "Group", null);
    final var role = new PolicyRole("role-" + UUID.randomUUID(), "Role", null);
    final var groupInRole = new PolicyMembership("ROLE", role.roleId(), "GROUP", group.groupId());

    // when Hub's feed holds two change sets of one policy, the second referring to the first
    HUB.stubFor(feedEvent(1, delta(policyId, 1, groups(group))));
    HUB.stubFor(feedEvent(2, delta(policyId, 2, roles(role, groupInRole))));

    // then
    await()
        .atMost(REPORT_TIMEOUT)
        .untilAsserted(
            () ->
                assertThat(FanoutStubs.reports(HUB, target))
                    .extracting(ApplyReportV1::seq, ApplyReportV1::result)
                    .containsExactly(
                        tuple(1L, ApplyResult.APPLIED), tuple(2L, ApplyResult.APPLIED)));
  }

  @Test
  void shouldReportAPolicyUpdateWithAnUnknownMemberTypeAsRejected() {
    // given
    final var policyId = "policy-" + UUID.randomUUID();
    final var role = new PolicyRole("role-" + UUID.randomUUID(), "Role", null);
    final var unknownMember = new PolicyMembership("ROLE", role.roleId(), "ROBOT", "robot-1");

    // when the first change set names a member type the broker does not know
    HUB.stubFor(feedEvent(1, delta(policyId, 1, roles(role, unknownMember))));
    HUB.stubFor(feedEvent(2, delta(policyId, 2, roles(role))));

    // then it is rejected with a reason, and the next change set still applies
    await()
        .atMost(REPORT_TIMEOUT)
        .untilAsserted(
            () -> {
              final var reports = FanoutStubs.reports(HUB, target);
              assertThat(reports)
                  .extracting(ApplyReportV1::seq, ApplyReportV1::result)
                  .containsExactly(tuple(1L, ApplyResult.REJECTED), tuple(2L, ApplyResult.APPLIED));
              assertThat(reports.getFirst().reason()).contains("ROBOT");
            });
  }

  @Test
  void shouldReportAPolicyUpdateWithAMembershipToAMissingGroupAsRejected() {
    // given
    final var policyId = "policy-" + UUID.randomUUID();
    final var missingGroupId = "group-" + UUID.randomUUID();
    final var userInMissingGroup =
        new PolicyMembership("GROUP", missingGroupId, "USER", "user-" + UUID.randomUUID());
    final var group = new PolicyGroup("group-" + UUID.randomUUID(), "Group", null);

    // when the first change set adds a member to a group that does not exist
    HUB.stubFor(feedEvent(1, delta(policyId, 1, memberships(userInMissingGroup))));
    HUB.stubFor(feedEvent(2, delta(policyId, 2, groups(group))));

    // then the broker rejects it, as it would reject it again, and the next change set applies
    await()
        .atMost(REPORT_TIMEOUT)
        .untilAsserted(
            () -> {
              final var reports = FanoutStubs.reports(HUB, target);
              assertThat(reports)
                  .extracting(ApplyReportV1::seq, ApplyReportV1::result)
                  .containsExactly(tuple(1L, ApplyResult.REJECTED), tuple(2L, ApplyResult.APPLIED));
              assertThat(reports.getFirst().reason()).contains("NOT_FOUND", missingGroupId);
            });
  }

  /** The change set as the event with the sequence in the feed of this test's target. */
  private MappingBuilder feedEvent(final long seq, final PolicyChangeSetV1 changeSet) {
    // the client takes an event only if its source is the target it reads the feed of
    final var event =
        new CloudEvent(
            FanoutProtocol.SPEC_VERSION,
            "event-" + UUID.randomUUID(),
            target,
            FanoutProtocol.POLICY_CHANGE_SET_V1,
            Long.toString(seq),
            null,
            null,
            changeSet);
    return FanoutStubs.event(target, seq - 1, event);
  }

  private static PolicyChangeSetV1 delta(
      final String policyId, final long policyVersion, final PolicyUpserts upserts) {
    return new PolicyChangeSetV1(
        policyId,
        "Policy",
        null,
        policyVersion - 1,
        policyVersion,
        PolicyChangeSetKind.DELTA,
        upserts,
        new PolicyDeletions(List.of(), List.of(), List.of(), List.of(), List.of(), List.of()));
  }

  private static PolicyUpserts groups(final PolicyGroup group) {
    return new PolicyUpserts(List.of(), List.of(), List.of(group), List.of(), List.of(), List.of());
  }

  private static PolicyUpserts memberships(final PolicyMembership... memberships) {
    return new PolicyUpserts(
        List.of(), List.of(), List.of(), List.of(), List.of(memberships), List.of());
  }

  private static PolicyUpserts roles(final PolicyRole role, final PolicyMembership... memberships) {
    return new PolicyUpserts(
        List.of(), List.of(role), List.of(), List.of(), List.of(memberships), List.of());
  }
}

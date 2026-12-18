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
import io.camunda.fanout.protocol.model.PolicyAuthorization;
import io.camunda.fanout.protocol.model.PolicyAuthorizationKey;
import io.camunda.fanout.protocol.model.PolicyChangeSetKind;
import io.camunda.fanout.protocol.model.PolicyChangeSetV1;
import io.camunda.fanout.protocol.model.PolicyDeletions;
import io.camunda.fanout.protocol.model.PolicyGroup;
import io.camunda.fanout.protocol.model.PolicyMappingRule;
import io.camunda.fanout.protocol.model.PolicyMembership;
import io.camunda.fanout.protocol.model.PolicyRole;
import io.camunda.fanout.protocol.model.PolicyTenant;
import io.camunda.fanout.protocol.model.PolicyUpserts;
import io.camunda.zeebe.protocol.record.Record;
import io.camunda.zeebe.protocol.record.ValueType;
import io.camunda.zeebe.protocol.record.intent.PolicyUpdateIntent;
import io.camunda.zeebe.qa.util.cluster.TestStandaloneBroker;
import io.camunda.zeebe.qa.util.junit.ZeebeIntegration;
import io.camunda.zeebe.qa.util.junit.ZeebeIntegration.TestZeebe;
import io.camunda.zeebe.test.util.record.RecordingExporter;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import org.assertj.core.groups.Tuple;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

/**
 * A hub-managed physical tenant reads the policy change sets from the feed of Hub over HTTP on
 * partition 1, applies each one as a policy update, and reports to Hub whether it applied or
 * rejected it. A WireMock server stands in for Hub, with the stubs of the fan-out library.
 */
@ZeebeIntegration
final class PolicyUpdateIT {

  @RegisterExtension static final WireMockExtension HUB = WireMockExtension.newInstance().build();

  private static final Duration REPORT_TIMEOUT = Duration.ofSeconds(30);

  // each test reads its own feed, so a report of one test never counts for another; the protocol
  // wants a target of the form <kind>:<segment>[:<segment>...]
  private final String target = "physical-tenant:policy-update-it:" + UUID.randomUUID();
  private final String policyId = "policy-" + UUID.randomUUID();

  @TestZeebe
  private final TestStandaloneBroker broker =
      new TestStandaloneBroker()
          .withUnauthenticatedAccess()
          .withProperty(UNIFIED_CONFIG_PROPERTY_CAMUNDA_DATABASE_TYPE, "none")
          .withRecordingExporter(true)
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
  void shouldReportThePolicyChangeSetsOfTheFeedInOrder() {
    // when Hub's feed holds two change sets
    HUB.stubFor(feedEvent(1, delta(0, 1, upserts(), deletions())));
    HUB.stubFor(feedEvent(2, delta(1, 2, upserts(), deletions())));

    // then
    awaitReports(tuple(1L, ApplyResult.APPLIED), tuple(2L, ApplyResult.APPLIED));
  }

  @Test
  void shouldApplyAChangeSetThatCreatesEveryKindOfEntity() {
    // given
    final var tenantId = id("tenant");
    final var roleId = id("role");
    final var groupId = id("group");
    final var ruleId = id("rule");

    // when Hub's feed holds a change set that creates a policy from scratch
    HUB.stubFor(
        feedEvent(
            1,
            delta(
                0,
                1,
                new PolicyUpserts(
                    List.of(new PolicyTenant(tenantId, "Sales", null)),
                    List.of(new PolicyRole(roleId, "Sales clerk", null)),
                    List.of(new PolicyGroup(groupId, "Sales team", null)),
                    List.of(new PolicyMappingRule(ruleId, "Sales", "department", "sales")),
                    List.of(
                        new PolicyMembership("TENANT", tenantId, "MAPPING_RULE", ruleId),
                        new PolicyMembership("ROLE", roleId, "MAPPING_RULE", ruleId),
                        new PolicyMembership("GROUP", groupId, "MAPPING_RULE", ruleId)),
                    List.of(
                        new PolicyAuthorization(
                            processDefinitionOfRole(roleId),
                            List.of("READ_PROCESS_DEFINITION", "CREATE_PROCESS_INSTANCE")))),
                deletions())));

    // then
    awaitReports(tuple(1L, ApplyResult.APPLIED));
  }

  @Test
  void shouldApplyAChangeSetThatRemovesWhatAnEarlierOneCreated() {
    // given an earlier change set that created a role with a member and an authorization
    final var roleId = id("role");
    final var ruleId = id("rule");
    final var membership = new PolicyMembership("ROLE", roleId, "MAPPING_RULE", ruleId);
    final var authorization = processDefinitionOfRole(roleId);
    HUB.stubFor(
        feedEvent(
            1,
            delta(
                0,
                1,
                new PolicyUpserts(
                    List.of(),
                    List.of(new PolicyRole(roleId, "Sales clerk", null)),
                    List.of(),
                    List.of(new PolicyMappingRule(ruleId, "Sales", "department", "sales")),
                    List.of(membership),
                    List.of(
                        new PolicyAuthorization(
                            authorization, List.of("READ_PROCESS_DEFINITION")))),
                deletions())));

    // when the next change set removes all of it again
    HUB.stubFor(
        feedEvent(
            2,
            delta(
                1,
                2,
                upserts(),
                new PolicyDeletions(
                    List.of(),
                    List.of(roleId),
                    List.of(),
                    List.of(ruleId),
                    List.of(membership),
                    List.of(authorization)))));

    // then
    awaitReports(tuple(1L, ApplyResult.APPLIED), tuple(2L, ApplyResult.APPLIED));
  }

  @Test
  void shouldRejectAChangeSetWhoseMemberCannotBeAddedAndContinueWithTheNext() {
    // given
    final var missingRoleId = id("role");
    final var tenantId = id("tenant");

    // when the first change set adds a member to a role that does not exist
    HUB.stubFor(
        feedEvent(
            1,
            delta(
                0,
                1,
                new PolicyUpserts(
                    List.of(),
                    List.of(),
                    List.of(),
                    List.of(),
                    List.of(
                        new PolicyMembership("ROLE", missingRoleId, "MAPPING_RULE", id("rule"))),
                    List.of()),
                deletions())));
    HUB.stubFor(
        feedEvent(
            2,
            delta(
                0,
                1,
                new PolicyUpserts(
                    List.of(new PolicyTenant(tenantId, "Sales", null)),
                    List.of(),
                    List.of(),
                    List.of(),
                    List.of(),
                    List.of()),
                deletions())));

    // then the engine rejects it with the reason of the identity command, and applies the next
    awaitReports(tuple(1L, ApplyResult.REJECTED), tuple(2L, ApplyResult.APPLIED));
    assertThat(FanoutStubs.reports(HUB, target).getFirst().reason())
        .contains("ROLE.ADD_ENTITY", missingRoleId);
  }

  @Test
  void shouldRejectASnapshotChangeSet() {
    // when
    HUB.stubFor(
        feedEvent(
            1,
            new PolicyChangeSetV1(
                policyId,
                "Policy",
                null,
                0L,
                1L,
                PolicyChangeSetKind.SNAPSHOT,
                upserts(),
                deletions())));

    // then the engine applies only deltas so far
    awaitReports(tuple(1L, ApplyResult.REJECTED));
    assertThat(FanoutStubs.reports(HUB, target).getFirst().reason())
        .contains(policyId, "to be a DELTA");
  }

  @Test
  void shouldRejectAChangeSetThatNamesAnUnknownType() {
    // when
    HUB.stubFor(
        feedEvent(
            1,
            delta(
                0,
                1,
                new PolicyUpserts(
                    List.of(),
                    List.of(),
                    List.of(),
                    List.of(),
                    List.of(new PolicyMembership("ROLE", id("role"), "ROBOT", id("robot"))),
                    List.of()),
                deletions())));

    // then
    awaitReports(tuple(1L, ApplyResult.REJECTED));
    assertThat(FanoutStubs.reports(HUB, target).getFirst().reason())
        .contains("only supported types", "ROBOT");
  }

  @Test
  void shouldNotSetUpIdentityOnAHubManagedTenant() {
    // given a fresh start that records everything from the first record on, as the extension
    // clears the recorded records only after the broker started
    broker.stop();
    RecordingExporter.reset();
    broker.start().awaitCompleteTopology();

    // when the engine applies a change set
    HUB.stubFor(feedEvent(1, delta(0, 1, upserts(), deletions())));
    RecordingExporter.policyUpdateRecords(PolicyUpdateIntent.VERSION_COMMITTED)
        .filter(update -> update.getValue().getPolicyId().equals(policyId))
        .getFirst();

    // then no identity setup ran before it; the records are exported in order
    assertThat(RecordingExporter.getRecords())
        .extracting(Record::getValueType)
        .doesNotContain(ValueType.IDENTITY_SETUP);
  }

  /** Waits until Hub received exactly these reports, as (sequence, result), in this order. */
  private void awaitReports(final Tuple... reports) {
    await()
        .atMost(REPORT_TIMEOUT)
        .untilAsserted(
            () ->
                assertThat(FanoutStubs.reports(HUB, target))
                    .extracting(ApplyReportV1::seq, ApplyReportV1::result)
                    .containsExactly(reports));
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

  /** A delta of this test's policy from the base version to the version. */
  private PolicyChangeSetV1 delta(
      final long baseVersion,
      final long version,
      final PolicyUpserts upserts,
      final PolicyDeletions deletions) {
    return new PolicyChangeSetV1(
        policyId,
        "Policy",
        null,
        baseVersion,
        version,
        PolicyChangeSetKind.DELTA,
        upserts,
        deletions);
  }

  private static PolicyAuthorizationKey processDefinitionOfRole(final String roleId) {
    return new PolicyAuthorizationKey(
        "ROLE", roleId, "PROCESS_DEFINITION", "ID", "order-process", null);
  }

  private static PolicyUpserts upserts() {
    return new PolicyUpserts(List.of(), List.of(), List.of(), List.of(), List.of(), List.of());
  }

  private static PolicyDeletions deletions() {
    return new PolicyDeletions(List.of(), List.of(), List.of(), List.of(), List.of(), List.of());
  }

  private static String id(final String kind) {
    return kind + "-" + UUID.randomUUID();
  }
}

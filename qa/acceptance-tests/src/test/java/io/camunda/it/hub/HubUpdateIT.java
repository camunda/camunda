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
 * A hub-managed physical tenant reads the policy change sets from the feed of Hub over HTTP on
 * partition 1, and reports each one back to Hub. A WireMock server stands in for Hub, with the
 * stubs of the fan-out library.
 */
@ZeebeIntegration
final class HubUpdateIT {

  @RegisterExtension static final WireMockExtension HUB = WireMockExtension.newInstance().build();

  private static final Duration REPORT_TIMEOUT = Duration.ofSeconds(30);

  // each test reads its own feed, so a report of one test never counts for another; the protocol
  // wants a target of the form <kind>:<segment>[:<segment>...]
  private final String target = "physical-tenant:hub-update-it:" + UUID.randomUUID();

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
  void shouldReportThePolicyChangeSetsOfTheFeedInOrder() {
    // when Hub's feed holds two change sets
    HUB.stubFor(feedEvent(1, emptyDelta()));
    HUB.stubFor(feedEvent(2, emptyDelta()));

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

  private static PolicyChangeSetV1 emptyDelta() {
    return new PolicyChangeSetV1(
        "policy-" + UUID.randomUUID(),
        "Policy",
        null,
        0L,
        1L,
        PolicyChangeSetKind.DELTA,
        new PolicyUpserts(List.of(), List.of(), List.of(), List.of(), List.of(), List.of()),
        new PolicyDeletions(List.of(), List.of(), List.of(), List.of(), List.of(), List.of()));
  }
}

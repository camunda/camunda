/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.processing.policy.hub;

import io.camunda.fanout.client.FanoutConfig;
import io.camunda.fanout.client.FanoutInbox;
import io.camunda.fanout.client.inmemory.InMemoryFanoutFactory;
import io.camunda.fanout.client.inmemory.InMemoryFeed;
import io.camunda.fanout.protocol.FanoutProtocol;
import io.camunda.fanout.protocol.model.ApplyReportV1;
import io.camunda.fanout.protocol.model.CloudEvent;
import io.camunda.fanout.protocol.model.LifecycleState;
import io.camunda.fanout.protocol.model.ManagementStatusV1;
import io.camunda.fanout.protocol.model.PolicyChangeSetV1;
import io.camunda.zeebe.engine.util.EngineRule;
import java.net.URI;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/** Hub for the tests: the in-memory feed of the fan-out client for the target of the engine. */
final class InMemoryHub {

  private static final String TARGET = "physical-tenant";

  private final InMemoryFanoutFactory factory =
      new InMemoryFanoutFactory(
          new FanoutConfig(
              URI.create("https://hub.example.com"),
              Duration.ofSeconds(30),
              Duration.ofSeconds(5),
              Set.of(FanoutProtocol.POLICY_CHANGE_SET_V1, FanoutProtocol.MANAGEMENT_STATUS_V1)));

  /** Configures the engine as a physical tenant that this Hub manages. */
  static EngineRule managedBy(final InMemoryHub hub, final EngineRule engine) {
    return engine
        .withHubFanoutFactory(hub.factory)
        .withEngineConfig(config -> config.setHubManaged(true).setHubTarget(TARGET));
  }

  /** A new inbox on the feed of this Hub, not started yet; the caller closes it. */
  FanoutInbox inbox() {
    return factory.inbox(TARGET);
  }

  /** Adds a policy change set with the sequence to the end of the feed. */
  void send(final long seqNo, final PolicyChangeSetV1 changeSet) {
    offer(FanoutProtocol.POLICY_CHANGE_SET_V1, seqNo, changeSet);
  }

  /** Adds a management status with the sequence to the end of the feed. */
  void sendStatus(final long seqNo) {
    offer(
        FanoutProtocol.MANAGEMENT_STATUS_V1,
        seqNo,
        new ManagementStatusV1(LifecycleState.MANAGED, null));
  }

  /** The reports, in the order the inboxes sent them, including those sent at the start. */
  List<ApplyReportV1> reports() {
    return feed().reports();
  }

  /** The report of the sequence, if one was sent. */
  Optional<ApplyReportV1> report(final long seqNo) {
    return reports().stream().filter(report -> report.seq() == seqNo).findFirst();
  }

  List<Long> acknowledged() {
    return feed().acknowledged();
  }

  private void offer(final String type, final long seqNo, final Object data) {
    feed()
        .offer(
            new CloudEvent(
                FanoutProtocol.SPEC_VERSION,
                "event-" + seqNo,
                "urn:hub",
                type,
                Long.toString(seqNo),
                null,
                null,
                data));
  }

  private InMemoryFeed feed() {
    return factory.feed(TARGET);
  }
}

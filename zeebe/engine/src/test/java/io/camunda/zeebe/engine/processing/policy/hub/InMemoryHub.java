/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.processing.policy.hub;

import io.camunda.fanout.client.FanoutConfig;
import io.camunda.fanout.client.FanoutFactory;
import io.camunda.fanout.client.FanoutInbox;
import io.camunda.fanout.client.FeedDelivery;
import io.camunda.fanout.client.inmemory.InMemoryFanoutFactory;
import io.camunda.fanout.client.inmemory.InMemoryFeed;
import io.camunda.fanout.client.port.ClientState;
import io.camunda.fanout.protocol.FanoutProtocol;
import io.camunda.fanout.protocol.model.ApplyReportV1;
import io.camunda.fanout.protocol.model.ApplyResult;
import io.camunda.fanout.protocol.model.CloudEvent;
import io.camunda.fanout.protocol.model.LifecycleState;
import io.camunda.fanout.protocol.model.ManagementStatusV1;
import io.camunda.fanout.protocol.model.PolicyChangeSetV1;
import io.camunda.zeebe.engine.util.EngineRule;
import java.net.URI;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import org.jspecify.annotations.Nullable;

/**
 * Hub for the tests: the in-memory feed of the fan-out client, which records the reports, and every
 * inbox that the engine opens, with the state it started from.
 */
final class InMemoryHub implements FanoutFactory {

  static final String TARGET = "physical-tenant";

  /** Every inbox opened so far, in order. */
  final List<RecordingInbox> inboxes = new CopyOnWriteArrayList<>();

  private final InMemoryFanoutFactory factory =
      new InMemoryFanoutFactory(
          new FanoutConfig(
              URI.create("https://hub.example.com"),
              Duration.ofSeconds(30),
              Duration.ofSeconds(5),
              Set.of(FanoutProtocol.POLICY_CHANGE_SET_V1, FanoutProtocol.MANAGEMENT_STATUS_V1)));

  /** Configures the engine as a physical tenant that this Hub manages under {@link #TARGET}. */
  static EngineRule managedBy(final InMemoryHub hub, final EngineRule engine) {
    return engine
        .withHubFanoutFactory(hub)
        .withEngineConfig(config -> config.setHubManaged(true).setHubTarget(TARGET));
  }

  @Override
  public FanoutInbox inbox(final String target) {
    final var inbox = new RecordingInbox(factory.inbox(target));
    inboxes.add(inbox);
    return inbox;
  }

  /** Adds a policy change set with the sequence to the end of the feed. */
  void send(final long seqNo, final PolicyChangeSetV1 changeSet) {
    feed(FanoutProtocol.POLICY_CHANGE_SET_V1, seqNo, changeSet);
  }

  /** Adds a management status with the sequence to the end of the feed. */
  void sendStatus(final long seqNo) {
    feed(
        FanoutProtocol.MANAGEMENT_STATUS_V1,
        seqNo,
        new ManagementStatusV1(LifecycleState.MANAGED, null));
  }

  /** The reports, in the order the inboxes sent them, including those sent at the start. */
  List<ApplyReportV1> reports() {
    return inMemoryFeed().reports();
  }

  /** The sequences that were reported as applied, each once. */
  List<Long> applied() {
    return reports().stream()
        .filter(report -> report.result() == ApplyResult.APPLIED)
        .map(ApplyReportV1::seq)
        .distinct()
        .toList();
  }

  /** The reason of each sequence that was reported as rejected. */
  Map<Long, String> rejected() {
    final var rejected = new LinkedHashMap<Long, String>();
    reports().stream()
        .filter(report -> report.result() == ApplyResult.REJECTED)
        .forEach(report -> rejected.put(report.seq(), report.reason()));
    return rejected;
  }

  /** The report of the sequence, if one was sent. */
  Optional<ApplyReportV1> report(final long seqNo) {
    return reports().stream().filter(report -> report.seq() == seqNo).findFirst();
  }

  List<Long> acknowledged() {
    return inMemoryFeed().acknowledged();
  }

  private void feed(final String type, final long seqNo, final Object data) {
    inMemoryFeed()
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

  private InMemoryFeed inMemoryFeed() {
    return factory.feed(TARGET);
  }

  /** An inbox that remembers where it started, and whether it is closed. */
  static final class RecordingInbox implements FanoutInbox {

    private final FanoutInbox inbox;
    private volatile @Nullable ClientState started;
    private volatile boolean closed;

    private RecordingInbox(final FanoutInbox inbox) {
      this.inbox = inbox;
    }

    /** The state it started from; {@code null} if it did not start yet. */
    @Nullable ClientState started() {
      return started;
    }

    boolean isClosed() {
      return closed;
    }

    @Override
    public void start(final ClientState initial) {
      inbox.start(initial);
      started = initial;
    }

    @Override
    public Optional<FeedDelivery> peek() {
      return inbox.peek();
    }

    @Override
    public void close() {
      closed = true;
      inbox.close();
    }
  }
}

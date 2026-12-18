/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.processing.hub;

import io.camunda.fanout.client.FanoutConfig;
import io.camunda.fanout.client.FanoutFactory;
import io.camunda.fanout.client.FanoutInbox;
import io.camunda.fanout.client.FeedDelivery;
import io.camunda.fanout.client.FeedEvent;
import io.camunda.fanout.client.inmemory.InMemoryFanoutFactory;
import io.camunda.fanout.client.inmemory.InMemoryFeed;
import io.camunda.fanout.client.port.ClientState;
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
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/** Hub for the tests: the in-memory feed of the fan-out client for the target of the engine. */
public final class InMemoryHub {

  private static final String TARGET = "physical-tenant";

  private final InMemoryFanoutFactory factory =
      new InMemoryFanoutFactory(
          new FanoutConfig(
              URI.create("https://hub.example.com"),
              Duration.ofSeconds(30),
              Duration.ofSeconds(5),
              Set.of(FanoutProtocol.POLICY_CHANGE_SET_V1, FanoutProtocol.MANAGEMENT_STATUS_V1)));

  private final List<ClientState> starts = new CopyOnWriteArrayList<>();
  private final AtomicBoolean failNextStart = new AtomicBoolean();
  private final AtomicInteger failedStarts = new AtomicInteger();
  private final AtomicBoolean failNextRespond = new AtomicBoolean();
  private final AtomicInteger failedResponds = new AtomicInteger();
  private final FanoutFactory inboxes = target -> new RecordingInbox(factory.inbox(target));

  /** Configures the engine as a physical tenant that this Hub manages. */
  public static EngineRule managedBy(final InMemoryHub hub, final EngineRule engine) {
    return engine
        .withHubFanoutFactory(hub.inboxes)
        .withEngineConfig(config -> config.setHubManaged(true).setHubTarget(TARGET));
  }

  /** A new inbox on the feed of this Hub, not started yet; the caller closes it. */
  public FanoutInbox inbox() {
    return inboxes.inbox(TARGET);
  }

  /** Where each inbox started the feed, in the order the inboxes started; not the failed starts. */
  public List<ClientState> starts() {
    return List.copyOf(starts);
  }

  /** How many inboxes failed to start, as {@link #failNextStart()} made them. */
  public int failedStarts() {
    return failedStarts.get();
  }

  /** Lets the next inbox fail to start, as when Hub cannot be reached. */
  public void failNextStart() {
    failNextStart.set(true);
  }

  /** How many answers failed, as {@link #failNextRespond()} made them. */
  public int failedResponds() {
    return failedResponds.get();
  }

  /** Lets the next answer to a delivery fail; the inbox keeps the delivery, as it is unanswered. */
  public void failNextRespond() {
    failNextRespond.set(true);
  }

  /** Adds a policy change set with the sequence to the end of the feed. */
  public void send(final long seqNo, final PolicyChangeSetV1 changeSet) {
    offer(FanoutProtocol.POLICY_CHANGE_SET_V1, seqNo, changeSet);
  }

  /** Adds a management status with the sequence to the end of the feed. */
  public void sendStatus(final long seqNo) {
    offer(
        FanoutProtocol.MANAGEMENT_STATUS_V1,
        seqNo,
        new ManagementStatusV1(LifecycleState.MANAGED, null));
  }

  /** The reports, in the order the inboxes sent them, including those sent at the start. */
  public List<ApplyReportV1> reports() {
    return feed().reports();
  }

  /** The report of the sequence, if one was sent. */
  public Optional<ApplyReportV1> report(final long seqNo) {
    return reports().stream().filter(report -> report.seq() == seqNo).findFirst();
  }

  public List<Long> acknowledged() {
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

  /** An inbox of the in-memory feed that records where it starts, or fails to start once. */
  private final class RecordingInbox implements FanoutInbox {

    private final FanoutInbox delegate;

    private RecordingInbox(final FanoutInbox delegate) {
      this.delegate = delegate;
    }

    @Override
    public void start(final ClientState initial) {
      if (failNextStart.getAndSet(false)) {
        failedStarts.incrementAndGet();
        throw new IllegalStateException("Hub cannot be reached");
      }
      starts.add(initial);
      delegate.start(initial);
    }

    @Override
    public Optional<FeedDelivery> peek() {
      return delegate.peek().map(RecordingDelivery::new);
    }

    @Override
    public void close() {
      delegate.close();
    }
  }

  private final class RecordingDelivery implements FeedDelivery {

    private final FeedDelivery delegate;

    private RecordingDelivery(final FeedDelivery delegate) {
      this.delegate = delegate;
    }

    @Override
    public FeedEvent<?> event() {
      return delegate.event();
    }

    @Override
    public void respond(final ApplyReportV1 report) {
      if (failNextRespond.getAndSet(false)) {
        failedResponds.incrementAndGet();
        throw new IllegalStateException("Hub cannot be reached");
      }
      delegate.respond(report);
    }

    @Override
    public void acknowledge() {
      delegate.acknowledge();
    }
  }
}

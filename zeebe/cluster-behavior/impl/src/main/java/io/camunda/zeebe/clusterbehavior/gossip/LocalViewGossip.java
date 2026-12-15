/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.clusterbehavior.gossip;

import io.camunda.zeebe.cluster.gossip.ClusterGossiper;
import io.camunda.zeebe.cluster.gossip.Subscription;
import io.camunda.zeebe.clusterbehavior.ClusterBehavior;
import io.camunda.zeebe.clusterbehavior.localview.LocalViewTracker;
import io.camunda.zeebe.clusterbehavior.tracker.EnabledBehaviorListener;
import io.camunda.zeebe.scheduler.Actor;
import java.util.Objects;
import org.jspecify.annotations.Nullable;

/**
 * Shares the local view of a broker with the other members of the cluster, under {@link
 * ClusterBehaviorGossipKeys#VIEW}, and lets the view grow from the views that the other members
 * share.
 *
 * <p>It publishes the view when its actor starts, and again each time the view grows. It never
 * publishes the empty view: that view can't be greater than the view of a peer, and would only add
 * bytes to every gossip message of a new cluster.
 *
 * <p>It gives every view it receives to {@link LocalViewTracker#update}, which takes a view only if
 * it is greater than the local view. This includes the view that this broker published itself,
 * which is never greater, so the tracker ignores it. When the view of a member is gone, because the
 * member left the cluster or restarted, or because its view could not be decoded, the local view
 * stays as it is.
 *
 * <p>It publishes and receives on its own actor, one view at a time. It starts to do so only once
 * the actor of the tracker has started, see {@link LocalViewTracker#started()}: before that, the
 * view of the tracker is empty, and the tracker drops the views it receives. So the two actors can
 * be submitted in any order, and the start of this actor completes only after the start of the
 * tracker. Once the actor has closed, nothing is published or received anymore. The view published
 * last stays visible to the other members until this broker leaves the cluster or restarts.
 */
public final class LocalViewGossip extends Actor {

  private final ClusterGossiper gossiper;
  private final LocalViewTracker tracker;
  private final EnabledBehaviorListener listener = ignored -> actor.run(this::publish);
  private @Nullable Subscription subscription;

  /**
   * @param gossiper the gossiper of this broker
   * @param tracker the tracker that holds the local view of this broker
   */
  public LocalViewGossip(final ClusterGossiper gossiper, final LocalViewTracker tracker) {
    this.gossiper = Objects.requireNonNull(gossiper, "gossiper");
    this.tracker = Objects.requireNonNull(tracker, "tracker");
  }

  @Override
  protected void onActorStarting() {
    actor.runOnCompletionBlockingCurrentPhase(tracker.started(), (ignored, error) -> share());
  }

  @Override
  protected void onActorClosing() {
    if (subscription != null) {
      subscription.close();
    }
    tracker.removeListener(listener);
  }

  private void share() {
    // add the listener first, so that a view that grows in between is published too
    tracker.addListener(listener);
    try {
      publish();
      // subscribe only now: until the actor is submitted, it drops the callbacks that the gossiper
      // hands it, and the gossiper would then wait for them forever and hand it no later change
      subscription =
          gossiper.subscribe(
              ClusterBehaviorGossipKeys.VIEW,
              actor,
              (member, view) -> view.ifPresent(tracker::update));
    } catch (final RuntimeException e) {
      // a failed start runs neither onActorClosing nor onActorFailed, so nothing else would remove
      // the listener
      tracker.removeListener(listener);
      throw e;
    }
  }

  private void publish() {
    // read the view again rather than use the listener's argument: the start may already have
    // published a newer view than the one the listener was called with
    final var view = tracker.enabled();
    if (!view.equals(ClusterBehavior.empty())) {
      gossiper.put(ClusterBehaviorGossipKeys.VIEW, view);
    }
  }
}

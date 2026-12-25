/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.clusterbehavior.localview;

import io.camunda.zeebe.clusterbehavior.ClusterBehavior;
import io.camunda.zeebe.clusterbehavior.ClusterBehavior.Comparison;
import io.camunda.zeebe.clusterbehavior.tracker.ClusterBehaviorTracker;
import io.camunda.zeebe.clusterbehavior.tracker.EnabledBehaviorListener;
import io.camunda.zeebe.scheduler.Actor;
import io.camunda.zeebe.scheduler.future.ActorFuture;
import io.camunda.zeebe.scheduler.future.CompletableActorFuture;
import io.camunda.zeebe.util.ExponentialBackoffRetryDelay;
import io.camunda.zeebe.util.RetryDelayStrategy;
import java.io.IOException;
import java.time.Duration;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArraySet;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The tracker of a broker. It keeps the broker's local view of the enabled capabilities in a {@link
 * LocalViewFile}, so that the view survives a restart. Thread-safe.
 *
 * <p>The tracker reads the view from the file when its actor starts, not when it is created, so
 * that the read runs on the actor's thread like every write. Until then the view is empty, so wait
 * for {@link #started()} before reading {@link #enabled()}. If the file cannot be read, the view
 * starts empty and the file stays as it is: the tracker does not write the empty view over it, only
 * a set that is greater.
 *
 * <p>The view grows through {@link #update}. The tracker applies updates one at a time on its own
 * actor, in the order they arrive, and calls the listeners there. An update that a listener sends
 * waits behind the updates that arrived before it. Submit the actor as I/O-bound, since it reads
 * the file when it starts and writes to it each time the view grows. An update that arrives before
 * the actor starts, or after it closes, is dropped, so start the tracker before anything sends it
 * updates. {@link #closeAsync()} still applies the updates sent before it.
 */
public final class LocalViewTracker extends Actor implements ClusterBehaviorTracker {

  static final Duration MIN_RETRY_DELAY = Duration.ofSeconds(1);
  static final Duration MAX_RETRY_DELAY = Duration.ofMinutes(1);

  private static final Logger LOG = LoggerFactory.getLogger(LocalViewTracker.class);

  private final ClusterBehavior supported;
  private final LocalViewFile file;
  private final Set<EnabledBehaviorListener> listeners = new CopyOnWriteArraySet<>();
  private final RetryDelayStrategy retryDelay =
      new ExponentialBackoffRetryDelay(MAX_RETRY_DELAY, MIN_RETRY_DELAY);
  private final CompletableActorFuture<@Nullable Void> started = new CompletableActorFuture<>();
  private volatile ClusterBehavior enabled = ClusterBehavior.empty();
  // set exactly while a retry waits
  private @Nullable ClusterBehavior notWritten;
  // the token of the timer set for the waiting retry: a timer that finds another token, or none,
  // does nothing when it fires
  private @Nullable Object retryToken;

  /**
   * Does not read the file yet: the tracker reads it when its actor starts.
   *
   * @param supported the capabilities that this binary supports
   * @param file the file that holds the local view
   */
  public LocalViewTracker(final ClusterBehavior supported, final LocalViewFile file) {
    this.supported = Objects.requireNonNull(supported, "supported");
    this.file = Objects.requireNonNull(file, "file");
  }

  @Override
  protected void onActorStarting() {
    enabled = file.read();
  }

  @Override
  protected void onActorStarted() {
    started.complete(null);
  }

  /**
   * Completes once the actor of the tracker has started, so once the view has been read from the
   * file and updates are applied. It never completes exceptionally, and does not complete at all if
   * the actor never starts.
   */
  public ActorFuture<@Nullable Void> started() {
    // an actor that waits for a future that is already done leaves a callback on it for good, so
    // give it a new one: otherwise the tracker would keep every such actor from being collected
    return started.isDone() ? CompletableActorFuture.completed(null) : started;
  }

  @Override
  public ClusterBehavior supported() {
    return supported;
  }

  @Override
  public ClusterBehavior enabled() {
    return enabled;
  }

  @Override
  public void addListener(final EnabledBehaviorListener listener) {
    listeners.add(listener);
  }

  @Override
  public void removeListener(final EnabledBehaviorListener listener) {
    listeners.remove(listener);
  }

  /**
   * Gives the tracker an enabled set that the broker received, for example through gossip. Returns
   * at once and never throws: the tracker applies the set later, on its own actor.
   *
   * <p>The view takes the set only if it is {@link Comparison#GREATER} than the view, together with
   * its behavior version. A set with the same capabilities and a newer behavior version is also
   * {@link Comparison#GREATER}, for example after a patch upgrade. The tracker then writes the set
   * to disk, shows it in {@link #enabled()}, and calls the listeners, in this order. If writing
   * fails, the tracker logs an error and keeps the view it had, without calling the listeners.
   *
   * <p>After a failed write, the tracker tries again later, waiting longer after each failure (from
   * {@link #MIN_RETRY_DELAY} up to {@link #MAX_RETRY_DELAY}), until the write succeeds or the actor
   * closes. If more sets fail in the meantime, it tries again only with the greatest of them. It
   * logs an error for a failed set that is {@link Comparison#INCOMPARABLE} with the set that waits,
   * and keeps the set that waits. If writing another set succeeds in the meantime, it tries again
   * at once, and the next failure waits the shortest delay again. It does not try again with a set
   * that is too large for the file, since that would fail again.
   *
   * <p>The tracker ignores a set that is {@link Comparison#LOWER} or {@link Comparison#EQUAL}. It
   * logs an error for a set that is {@link Comparison#INCOMPARABLE}, and keeps the view.
   *
   * @param received the enabled set that the broker received
   */
  public void update(final ClusterBehavior received) {
    // not run: called from the actor itself, as a listener does, run puts each job first in line,
    // so two updates from a listener would be applied in reverse order
    actor.submit(() -> apply(received));
  }

  private void apply(final ClusterBehavior received) {
    final var current = enabled;
    switch (ClusterBehavior.compare(received, current)) {
      case GREATER -> grow(received);
      case INCOMPARABLE ->
          LOG.error(
              "Expected the received enabled set {} to contain the local view {}, but each has a"
                  + " capability that the other lacks. Keeping the local view.",
              received,
              current);
      default -> {
        // a LOWER or EQUAL set adds nothing to the view
      }
    }
  }

  private void grow(final ClusterBehavior grown) {
    try {
      file.write(grown);
    } catch (final IOException e) {
      LOG.error(
          "Expected to write the grown enabled set {} to disk, but writing failed. Keeping the"
              + " local view {}, and trying again later.",
          grown,
          enabled,
          e);
      retryLater(grown);
      return;
    } catch (final IllegalArgumentException e) {
      LOG.error(
          "Expected to write the grown enabled set {} to disk, but writing failed. Keeping the"
              + " local view {}.",
          grown,
          enabled,
          e);
      return;
    }

    retryDelay.reset();
    enabled = grown;
    for (final var listener : listeners) {
      try {
        listener.onEnabledGrown(grown);
      } catch (final Exception e) {
        LOG.error(
            "Expected listener {} to handle the grown enabled set {}, but it threw an exception."
                + " Calling the other listeners anyway.",
            listener,
            grown,
            e);
      }
    }

    // after the listeners, so that they get the sets in the order that the view takes them
    retryNow();
  }

  /**
   * Sets a timer to try writing the failed set again. If a retry already waits, the failed set
   * replaces the waiting one only if it is greater, so that one retry waits at a time. If neither
   * set contains the other, it logs an error, since the failed set is not tried again.
   *
   * <p>A retry can run before its timer: once writing another set succeeds, {@link #retryNow()}
   * runs it at once. So the timer runs its retry only if no retry ran since the timer was set.
   * Cancelling the timer would not be enough: it may have fired already, with its job waiting
   * behind the write that succeeded.
   */
  private void retryLater(final ClusterBehavior failed) {
    if (notWritten == null) {
      notWritten = failed;
      final var token = new Object();
      retryToken = token;
      actor.schedule(
          retryDelay.nextDelay(),
          () -> {
            if (retryToken == token) {
              retry();
            }
          });
    } else {
      switch (ClusterBehavior.compare(failed, notWritten)) {
        case GREATER -> notWritten = failed;
        case INCOMPARABLE ->
            LOG.error(
                "Expected one of the enabled sets {} and {}, which both failed to be written, to"
                    + " contain the other, but each has a capability that the other lacks. Trying"
                    + " again only with {}.",
                failed,
                notWritten,
                notWritten);
        default -> {
          // a LOWER or EQUAL set adds nothing to the waiting one
        }
      }
    }
  }

  // writing works again, so a waiting retry does not need to wait for its timer
  private void retryNow() {
    if (notWritten != null) {
      retry();
    }
  }

  private void retry() {
    final var failed = Objects.requireNonNull(notWritten, "notWritten");
    notWritten = null;
    retryToken = null;
    // the view may have grown since, in which case apply ignores the set
    apply(failed);
  }
}

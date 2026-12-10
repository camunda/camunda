/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.clusterbehavior.localview;

import io.camunda.zeebe.clusterbehavior.ClusterBehavior;
import io.camunda.zeebe.clusterbehavior.tracker.ClusterBehaviorTracker;
import io.camunda.zeebe.clusterbehavior.tracker.EnabledBehaviorListener;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArraySet;

/**
 * The tracker of a broker. It keeps the broker's local view of the enabled capabilities in a {@link
 * LocalViewFile}, so that the view survives a restart. Thread-safe.
 */
public final class LocalViewTracker implements ClusterBehaviorTracker {

  private final ClusterBehavior supported;
  private final Set<EnabledBehaviorListener> listeners = new CopyOnWriteArraySet<>();
  private final ClusterBehavior enabled;

  /**
   * Reads the local view from the file. If the file cannot be read, the view starts empty and the
   * file stays as it is: the tracker does not write the empty view over it.
   *
   * @param supported the capabilities that this binary supports
   * @param file the file that holds the local view
   */
  public LocalViewTracker(final ClusterBehavior supported, final LocalViewFile file) {
    this.supported = Objects.requireNonNull(supported, "supported");
    enabled = file.read();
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
}

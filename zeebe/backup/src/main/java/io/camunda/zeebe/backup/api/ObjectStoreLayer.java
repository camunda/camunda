/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.backup.api;

import java.util.Objects;

/**
 * Decorates an {@link ObjectStore} with cross-cutting behavior such as concurrency limiting,
 * metrics, or tracing, while preserving the {@link ObjectStore} contract.
 *
 * <p>Layers compose like functions: {@code inner.andThen(outer).wrap(store)} is equivalent to
 * {@code outer.wrap(inner.wrap(store))}, so calls pass through {@code outer} first. Extend {@link
 * ForwardingObjectStore} to implement a layer that only overrides the operations it decorates.
 *
 * <p><strong>Recommended layer order:</strong> place {@link
 * io.camunda.zeebe.backup.metrics.MeteredObjectStore} (and {@link
 * io.camunda.zeebe.backup.common.TracingObjectStore}) <em>inside</em> {@link
 * io.camunda.zeebe.backup.common.ConcurrencyLimitingObjectStore}:
 *
 * <pre>{@code
 * meteredLayer
 *     .andThen(TracingObjectStore.layer(openTelemetry))
 *     .andThen(ConcurrencyLimitingObjectStore.layer(permits))
 *     .wrap(rawStore);
 * }</pre>
 *
 * <p>This way metrics measure raw store latency and actual in-flight backend transfers after the
 * concurrency guard rather than time spent queued waiting for a permit. When obtaining a store from
 * {@link BackupStore}, pass the metrics/tracing layer to {@link
 * BackupStore#objectStore(ObjectStoreLayer)} so it is placed inside any store-owned concurrency
 * limiter.
 */
@FunctionalInterface
public interface ObjectStoreLayer {

  /** Returns a store that decorates {@code delegate}. */
  ObjectStore wrap(ObjectStore delegate);

  /** Returns a layer that applies this layer first and then wraps the result with {@code outer}. */
  default ObjectStoreLayer andThen(final ObjectStoreLayer outer) {
    Objects.requireNonNull(outer, "outer");
    return delegate -> outer.wrap(wrap(delegate));
  }
}

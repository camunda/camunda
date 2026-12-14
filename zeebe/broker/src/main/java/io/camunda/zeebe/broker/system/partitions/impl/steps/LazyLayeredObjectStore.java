/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.broker.system.partitions.impl.steps;

import io.camunda.zeebe.backup.api.ObjectStore;
import io.camunda.zeebe.backup.api.StoredObject;
import io.camunda.zeebe.broker.backup.upload.ObjectStoreUnsupportedException;
import io.camunda.zeebe.broker.system.partitions.impl.steps.LogUploadPartitionTransitionStep.LayeredObjectStore;
import java.io.InputStream;
import java.nio.file.Path;
import java.util.Collection;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Supplier;
import org.jspecify.annotations.Nullable;

/**
 * Opens the partition's {@link LayeredObjectStore} on first use instead of during the leader
 * transition. Opening can touch the backend (e.g. creating the streaming directory of a filesystem
 * store), so it runs on the upload worker, where a failure only fails that upload and is retried
 * with the upload's outage backoff, instead of failing the transition to leader.
 *
 * <p>A failed open is retried on the next use. A store that does not expose an object store is only
 * asked once: that and every later use fail with the same {@link ObjectStoreUnsupportedException},
 * which tells the upload service to stop its periodic uploads. {@link #close()} closes the opened
 * store's meters, never the store shared by the physical tenant.
 */
final class LazyLayeredObjectStore implements ObjectStore, AutoCloseable {

  private final int partitionId;
  private final Supplier<LayeredObjectStore> opener;
  private final Object lock = new Object();

  private @Nullable LayeredObjectStore opened;
  private @Nullable ObjectStoreUnsupportedException unsupported;
  private boolean closed;

  LazyLayeredObjectStore(final int partitionId, final Supplier<LayeredObjectStore> opener) {
    this.partitionId = partitionId;
    this.opener = Objects.requireNonNull(opener, "opener");
  }

  @Override
  public void put(final String key, final byte[] content) {
    store().put(key, content);
  }

  @Override
  public void putFile(final String key, final Path file) {
    store().putFile(key, file);
  }

  @Override
  public void putStagedFile(final String key, final Path file) {
    store().putStagedFile(key, file);
  }

  @Override
  public Optional<byte[]> get(final String key) {
    return store().get(key);
  }

  @Override
  public boolean getToFile(final String key, final Path target) {
    return store().getToFile(key, target);
  }

  @Override
  public Optional<InputStream> openStream(final String key) {
    return store().openStream(key);
  }

  @Override
  public Optional<byte[]> getRange(final String key, final long offset, final int length) {
    return store().getRange(key, offset, length);
  }

  @Override
  public Optional<InputStream> openRange(final String key, final long offset, final long length) {
    return store().openRange(key, offset, length);
  }

  @Override
  public Optional<StoredObject> head(final String key) {
    return store().head(key);
  }

  @Override
  public List<StoredObject> list(
      final String prefix, final @Nullable String startAfter, final int limit) {
    return store().list(prefix, startAfter, limit);
  }

  @Override
  public void delete(final String key) {
    store().delete(key);
  }

  @Override
  public void delete(final Collection<String> keys) {
    store().delete(keys);
  }

  @Override
  public void deletePrefix(final String prefix) {
    store().deletePrefix(prefix);
  }

  @Override
  public void awaitReplication(final Collection<String> keys) {
    store().awaitReplication(keys);
  }

  /** Closes the opened store's meters, if it was opened; later uses fail. */
  @Override
  public void close() {
    final LayeredObjectStore toClose;
    synchronized (lock) {
      closed = true;
      toClose = opened;
      opened = null;
    }
    if (toClose != null) {
      toClose.metrics().close();
    }
  }

  private ObjectStore store() {
    synchronized (lock) {
      if (closed) {
        throw new IllegalStateException(
            "Log upload object store of partition " + partitionId + " is closed");
      }
      if (unsupported != null) {
        throw unsupported;
      }
      if (opened == null) {
        opened = open();
      }
      return opened.store();
    }
  }

  private LayeredObjectStore open() {
    try {
      return opener.get();
    } catch (final UnsupportedOperationException e) {
      final var objectStoreUnsupported = new ObjectStoreUnsupportedException(partitionId, e);
      unsupported = objectStoreUnsupported;
      throw objectStoreUnsupported;
    }
  }
}

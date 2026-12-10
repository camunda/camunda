/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.backup.api;

import java.io.InputStream;
import java.nio.file.Path;
import java.util.Collection;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import org.jspecify.annotations.Nullable;

/**
 * Base class for {@link ObjectStoreLayer} implementations that forwards every operation, including
 * those with default implementations, to {@link #delegate}. Subclasses override only the operations
 * they decorate, so the delegate's own optimized implementations stay in use.
 */
public abstract class ForwardingObjectStore implements ObjectStore {

  protected final ObjectStore delegate;

  protected ForwardingObjectStore(final ObjectStore delegate) {
    this.delegate = Objects.requireNonNull(delegate, "delegate");
  }

  /** Returns the underlying {@link ObjectStore} wrapped by this decorator. */
  public final ObjectStore delegate() {
    return delegate;
  }

  @Override
  public void put(final String key, final byte[] content) {
    delegate.put(key, content);
  }

  @Override
  public void putFile(final String key, final Path file) {
    delegate.putFile(key, file);
  }

  @Override
  public void putStagedFile(final String key, final Path file) {
    delegate.putStagedFile(key, file);
  }

  @Override
  public Optional<byte[]> get(final String key) {
    return delegate.get(key);
  }

  @Override
  public boolean getToFile(final String key, final Path target) {
    return delegate.getToFile(key, target);
  }

  @Override
  public Optional<InputStream> openStream(final String key) {
    return delegate.openStream(key);
  }

  @Override
  public Optional<byte[]> getRange(final String key, final long offset, final int length) {
    return delegate.getRange(key, offset, length);
  }

  @Override
  public Optional<InputStream> openRange(final String key, final long offset, final long length) {
    return delegate.openRange(key, offset, length);
  }

  @Override
  public Optional<StoredObject> head(final String key) {
    return delegate.head(key);
  }

  @Override
  public List<StoredObject> list(
      final String prefix, final @Nullable String startAfter, final int limit) {
    return delegate.list(prefix, startAfter, limit);
  }

  @Override
  public void delete(final String key) {
    delegate.delete(key);
  }

  @Override
  public void deletePrefix(final String prefix) {
    delegate.deletePrefix(prefix);
  }

  @Override
  public void awaitReplication(final Collection<String> keys) {
    delegate.awaitReplication(keys);
  }
}

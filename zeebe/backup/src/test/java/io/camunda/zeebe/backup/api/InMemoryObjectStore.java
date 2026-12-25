/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.backup.api;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ConcurrentSkipListMap;
import org.jspecify.annotations.Nullable;

/**
 * Thread-safe in-memory {@link ObjectStore} for unit and property tests across backup, restore, and
 * maintenance modules. Uses an injectable {@link Clock} so time-dependent tests (such as grace
 * periods) can advance {@link StoredObject#lastModified()} deterministically.
 */
public final class InMemoryObjectStore implements ObjectStore {

  private final ConcurrentSkipListMap<String, Entry> entries =
      new ConcurrentSkipListMap<>(ObjectStore::compareKeysUtf8);
  private final Clock clock;

  public InMemoryObjectStore() {
    this(Clock.systemUTC());
  }

  public InMemoryObjectStore(final Clock clock) {
    this.clock = Objects.requireNonNull(clock, "clock");
  }

  @Override
  public void put(final String key, final byte[] content) {
    ObjectStore.validateKey(key);
    Objects.requireNonNull(content, "content");
    entries.put(key, new Entry(content.clone(), clock.instant()));
  }

  @Override
  public void putFile(final String key, final Path file) {
    ObjectStore.validateKey(key);
    Objects.requireNonNull(file, "file");
    try {
      entries.put(key, new Entry(Files.readAllBytes(file), clock.instant()));
    } catch (final IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  @Override
  public Optional<byte[]> get(final String key) {
    ObjectStore.validateKey(key);
    final var entry = entries.get(key);
    return entry == null ? Optional.empty() : Optional.of(entry.content.clone());
  }

  @Override
  public Optional<InputStream> openStream(final String key) {
    ObjectStore.validateKey(key);
    final var entry = entries.get(key);
    return entry == null ? Optional.empty() : Optional.of(new ByteArrayInputStream(entry.content));
  }

  @Override
  public Optional<byte[]> getRange(final String key, final long offset, final int length) {
    ObjectStore.validateKey(key);
    ObjectStore.validateRange(offset, length);
    final var entry = entries.get(key);
    if (entry == null) {
      return Optional.empty();
    }
    if (offset >= entry.content.length) {
      return Optional.of(new byte[0]);
    }
    final var from = (int) offset;
    final var to = (int) Math.min((long) entry.content.length, offset + length);
    return Optional.of(Arrays.copyOfRange(entry.content, from, to));
  }

  @Override
  public Optional<InputStream> openRange(final String key, final long offset, final long length) {
    ObjectStore.validateKey(key);
    ObjectStore.validateRange(offset, length);
    final var entry = entries.get(key);
    if (entry == null) {
      return Optional.empty();
    }
    if (offset >= entry.content.length) {
      return Optional.of(InputStream.nullInputStream());
    }
    final var from = (int) offset;
    final var available = (int) Math.min(entry.content.length - offset, length);
    return Optional.of(new ByteArrayInputStream(entry.content, from, available));
  }

  @Override
  public Optional<StoredObject> head(final String key) {
    ObjectStore.validateKey(key);
    final var entry = entries.get(key);
    return entry == null
        ? Optional.empty()
        : Optional.of(new StoredObject(key, entry.content.length, entry.lastModified));
  }

  @Override
  public List<StoredObject> list(
      final String prefix, final @Nullable String startAfter, final int limit) {
    ObjectStore.validatePrefix(prefix);
    ObjectStore.validateStartAfter(startAfter);
    ObjectStore.validateLimit(limit);

    final var map =
        startAfter == null
            ? (prefix.isEmpty() ? entries : entries.tailMap(prefix, true))
            : (ObjectStore.compareKeysUtf8(prefix, startAfter) > 0
                ? entries.tailMap(prefix, true)
                : entries.tailMap(startAfter, false));
    final var result = new ArrayList<StoredObject>();
    for (final var mapEntry : map.entrySet()) {
      final var key = mapEntry.getKey();
      if (!prefix.isEmpty() && !key.startsWith(prefix)) {
        break;
      }
      final var value = mapEntry.getValue();
      result.add(new StoredObject(key, value.content.length, value.lastModified));
      if (result.size() == limit) {
        break;
      }
    }
    return result;
  }

  @Override
  public void delete(final String key) {
    ObjectStore.validateKey(key);
    entries.remove(key);
  }

  @Override
  public void delete(final Collection<String> keys) {
    ObjectStore.validateKeys(keys);
    keys.forEach(entries::remove);
  }

  @Override
  public void deletePrefix(final String prefix) {
    ObjectStore.validateDeletePrefix(prefix);
    final var toDelete = new ArrayList<String>();
    for (final var key : entries.tailMap(prefix, true).keySet()) {
      if (!key.startsWith(prefix)) {
        break;
      }
      toDelete.add(key);
    }
    toDelete.forEach(entries::remove);
  }

  /** Returns the current number of stored objects. */
  public int size() {
    return entries.size();
  }

  /** Removes all stored objects. */
  public void clear() {
    entries.clear();
  }

  private record Entry(byte[] content, Instant lastModified) {}
}

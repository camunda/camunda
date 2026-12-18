/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.db.writebehind;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Tags;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.NavigableMap;
import java.util.concurrent.ConcurrentSkipListMap;
import java.util.concurrent.locks.StampedLock;
import java.util.function.BiFunction;
import org.agrona.collections.Long2ObjectHashMap;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Committed state of one write-behind DB, shared by all its transaction contexts.
 *
 * <p>A commit publishes the transaction's versions to the active batch and queues the transaction.
 * One writer thread seals the active batch, so that commits go to a new one, and writes the sealed
 * batch to the storage as one atomic batch. So the storage always holds every transaction up to
 * some sequence and none after it, and a checkpoint at any moment is transaction-consistent.
 *
 * <p>The batches hold exactly the versions that the storage doesn't have yet. The read cache holds
 * flushed values only: the writer moves a sealed batch to it once the storage holds the batch, and
 * a read from the storage adds what it reads. So the cache never holds a value that is newer than
 * the storage.
 *
 * <p>{@link #publishLock} makes three things atomic: publishing a transaction, sealing the active
 * batch, and taking a read view (a storage cursor plus the batches). Nothing that holds it blocks
 * on anything else.
 *
 * <p>A column family can have a {@link KeyIndex}: its committed keys, held in memory, which answer
 * lookups of absent keys without the storage. A commit applies its keys to the index under the same
 * lock, and records its sequence there first. A reader reads {@link #committedSeq} before it looks
 * at an index, and doesn't trust an index that a later commit wrote to: that commit may be half
 * published, and the reader doesn't see its versions.
 *
 * @param <K> the key type
 * @param <V> the value as the store holds it, see {@link Backend}
 * @param <T> the caller's value objects, which reads fill in
 */
public final class WriteBehindStore<K extends Comparable<K>, V, T> implements AutoCloseable {

  /** Loads or refills of an index in a row that commits can make obsolete before it is given up. */
  static final int MAX_DISCARDED_LOADS = 3;

  private static final Logger LOG = LoggerFactory.getLogger("io.camunda.zeebe.db.writebehind");

  private final Backend<K, V, T> backend;
  private final WriteBehindConfiguration config;
  // the unflushed commits: commits go to the active batch, the writer seals it to flush it
  private volatile Batches<K, V> batches =
      new Batches<>(new ConcurrentSkipListMap<K, Version<V>>(), null);

  // odd while the writer flushes a sealed batch: a value that a reader loaded from the storage
  // during that time may be older than the one that the writer caches
  private volatile long flushEpoch;
  private final @Nullable Cache<K, Version<V>> cache;
  private final StampedLock publishLock = new StampedLock();

  private final AsyncFlusher<K, V> flusher;

  private final WriteBehindMetrics metrics = new WriteBehindMetrics();

  // guarded by publishLock's write side: only a commit uses it
  private final VersionPublisher<K, V> publisher = new VersionPublisher<>();

  // guarded by publishLock's write side
  private long lastSeq;

  // written under publishLock's write side, read without it to fail fast
  private volatile boolean closed;

  private volatile long committedSeq;

  // filled in the constructor and never changed after, so it is read without a lock
  private final Long2ObjectHashMap<KeyIndex<K>> keyIndexes = new Long2ObjectHashMap<>();

  /** A store whose writer thread has no name that tells it apart from those of other stores. */
  public WriteBehindStore(final Backend<K, V, T> backend, final WriteBehindConfiguration config) {
    this(backend, config, "store");
  }

  /**
   * @param name tells the writer thread of this store apart from those of other stores, for example
   *     by the partition that the store belongs to
   */
  public WriteBehindStore(
      final Backend<K, V, T> backend, final WriteBehindConfiguration config, final String name) {
    this.backend = backend;
    this.config = config;
    for (final Map.Entry<Long, KeyIndexPolicy> entry : config.keyIndexPolicies().entrySet()) {
      final long columnFamily = entry.getKey();
      keyIndexes.put(columnFamily, new KeyIndex<>(columnFamily, entry.getValue()));
    }
    cache =
        config.cacheMaxBytes() > 0
            ? Caffeine.newBuilder()
                .maximumWeight(config.cacheMaxBytes())
                .<K, Version<V>>weigher((key, version) -> backend.weigh(key, version.value()))
                .build()
            : null;
    flusher =
        new AsyncFlusher<>(
            backend,
            config,
            metrics,
            name,
            this::ensureUsable,
            this::sealBatch,
            this::releaseBatch);
    flusher.start();
  }

  /**
   * Publishes a transaction and queues it for the writer, as {@link #commit(Comparable[], Object[],
   * boolean[])} without knowing of any key that it had no value before.
   */
  public void commit(final K[] keys, final @Nullable V[] values) {
    commit(keys, values, null);
  }

  /**
   * Publishes a transaction and queues it for the writer. Waits first while too many bytes are
   * unflushed. A transaction above the limit on its own still commits once the queue is empty.
   *
   * @param values the new value per key, or null for a delete; the store takes ownership and nobody
   *     may change them afterwards
   * @param absentBefore per key, whether the caller knows that the key has no committed value
   *     before this transaction; null if it knows of none. The writer then doesn't look up a delete
   *     of the key in the storage, so a wrong {@code true} leaves a deleted value in the storage.
   */
  public void commit(
      final K[] keys, final @Nullable V[] values, final boolean @Nullable [] absentBefore) {
    ensureUsable();
    flusher.awaitCapacity();

    @SuppressWarnings("unchecked")
    final Version<V>[] versions = new Version[keys.length];
    final long stamp = publishLock.writeLock();
    try {
      ensureUsable();
      final long seq = ++lastSeq;
      final var active = batches.active();
      long bytes = 0;
      // the keys are sorted, so the keys of a column family are consecutive
      long group = 0;
      WriteBehindMetrics.ColumnFamilyCounters counters = null;
      for (int i = 0; i < keys.length; i++) {
        final var key = keys[i];
        final var value = values[i];
        if (counters == null || backend.groupOf(key) != group) {
          group = backend.groupOf(key);
          counters = metrics.of(group);
        }
        (value == null ? counters.committedDeletes : counters.committedPuts).increment();
        bytes += backend.weigh(key, value);
        // one traversal of the batch for a key that it holds already, instead of a get and a put
        publisher.prepare(value, seq, absentBefore != null && absentBefore[i]);
        versions[i] = active.compute(key, publisher);
      }
      updateKeyIndexes(keys, values, seq);
      flusher.enqueue(seq, keys, versions, bytes);
      committedSeq = seq;
    } finally {
      publishLock.unlockWrite(stamp);
    }
  }

  /**
   * Reads the latest committed value, or null if there is none. A value read from the storage is
   * cached.
   *
   * <p>The result is shared with the store: callers must copy it before handing it out.
   */
  public @Nullable V get(final K key) {
    ensureUsable();
    final long seq = committedSeq;
    final var inMemory = lookupInMemory(key, seq);
    if (inMemory != null) {
      return inMemory.value();
    }
    if (absentFromKeyIndex(key, seq)) {
      return null;
    }
    return readStorage(key);
  }

  /** The sequence of the last commit that readers see whole. */
  long committedSeq() {
    return committedSeq;
  }

  /**
   * The unflushed version of a key as of the commit with sequence {@code seq}, or else the cached
   * one; null if the store has neither.
   *
   * <p>A commit puts its versions into the active batch one by one and sets {@link #committedSeq}
   * after the last one. So callers read the sequence first, and a version of a later commit, which
   * may be half published, is skipped for the one it replaced. The cache only holds flushed values,
   * which are whole commits.
   */
  @Nullable Version<V> lookupInMemory(final K key, final long seq) {
    final var unflushed = batches.getAsOf(key, seq);
    if (unflushed != null) {
      metrics.of(backend.groupOf(key)).dirtyHits.increment();
      return unflushed;
    }
    final var cached = cache == null ? null : cache.getIfPresent(key);
    if (cached != null) {
      metrics.of(backend.groupOf(key)).cacheHits.increment();
    }
    return cached;
  }

  /**
   * Reads the latest committed value from the storage, or returns null if there is none. A value
   * read from the storage is cached; a missing one is not, as a cached absence of short-lived state
   * would only fill the cache.
   */
  @Nullable V readStorage(final K key) {
    // A batch only leaves the store after the storage holds it and the cache has it, so a key that
    // isn't in a batch has its latest flushed value in the storage. A value that is loaded while
    // the writer flushes may be older than the one it caches, so it isn't cached then.
    final long epoch = flushEpoch;
    final var value = backend.get(key);
    countStorageGet(key, value != null);
    if (value != null && cache != null && (epoch & 1) == 0 && flushEpoch == epoch) {
      cacheLoaded(cache, key, new Version<>(value, 0), epoch);
    }
    return value;
  }

  /**
   * Caches a value that a read loaded from the storage during {@code epoch}, unless a flush started
   * since. A flush may start right after the epoch check, and cache a newer value or evict a
   * deleted key; a plain put would then overwrite that value or bring the key back. So the loaded
   * value only goes into an empty slot, and leaves again if a flush started meanwhile; anything the
   * flush put in its place stays.
   */
  private void cacheLoaded(
      final Cache<K, Version<V>> cache, final K key, final Version<V> loaded, final long epoch) {
    final var map = cache.asMap();
    if (map.putIfAbsent(key, loaded) == null && flushEpoch != epoch) {
      map.remove(key, loaded);
    }
  }

  /** Whether the key has a committed value. Doesn't decode or cache what it reads. */
  boolean exists(final K key) {
    ensureUsable();
    final long seq = committedSeq;
    final var inMemory = lookupInMemory(key, seq);
    if (inMemory != null) {
      return !inMemory.isTombstone();
    }
    if (absentFromKeyIndex(key, seq)) {
      return false;
    }
    final var found = backend.exists(key);
    countStorageGet(key, found);
    return found;
  }

  private void countStorageGet(final K key, final boolean found) {
    final var counters = metrics.of(backend.groupOf(key));
    counters.storageGets.increment();
    if (found) {
      counters.storageGetsFound.increment();
    }
  }

  /**
   * Whether the key index of the key's column family shows that the key has no committed value as
   * of the commit with sequence {@code seq}, which the caller read before it missed the unflushed
   * versions. Loads the index first if it isn't loaded, as a column family that is only read by key
   * would otherwise never load.
   *
   * <p>No answer if a later commit wrote to the column family: its keys may be in the index while
   * its versions are hidden from the caller. No answer either if the key is in the index, which
   * holds no values, or outside the window, or if the key set changed meanwhile.
   */
  private boolean absentFromKeyIndex(final K key, final long seq) {
    if (keyIndexes.isEmpty()) {
      return false;
    }
    final long columnFamily = backend.groupOf(key);
    final var index = keyIndexes.get(columnFamily);
    if (index == null) {
      return false;
    }
    if (index.state() == KeyIndex.State.UNLOADED) {
      loadKeyIndex(index);
    }
    final long version = index.version();
    final var bound = index.bound();
    final boolean absent =
        index.isStableAsOf(version, seq)
            && index.covers(bound, key)
            && !index.keys().contains(key)
            && index.version() == version;
    if (absent) {
      metrics.of(columnFamily).keyIndexAbsent.increment();
    }
    return absent;
  }

  /**
   * Call it before a scan of a column family: loads its key index if it has one that isn't loaded
   * yet, or refills a window that deletes drained. Costs one map lookup when there is nothing to
   * do.
   */
  void prepareKeyIndex(final long columnFamily) {
    final var index = keyIndexes.get(columnFamily);
    if (index == null) {
      return;
    }
    if (index.state() == KeyIndex.State.UNLOADED) {
      loadKeyIndex(index);
    } else if (index.needsRefill(config.keyIndexMaxKeys())) {
      refillKeyIndex(index);
    }
  }

  /**
   * Extends the window of a drained index by a chunk of keys beyond the bound, on the calling
   * thread. A chunk is a quarter of the index, so a scan isn't held up for long.
   */
  private void refillKeyIndex(final KeyIndex<K> index) {
    final var bound = index.bound();
    if (bound == null) {
      return;
    }
    final long group = index.group();
    // away from the covered end: forward for a window of the lowest keys, else backward
    final boolean forward = index.policy().keepsLowest();
    final var more = new ArrayList<K>();
    final @Nullable K next;
    final var view = openView(backend.groupRange(group));
    try (final var source = new ViewSource<>(backend, view)) {
      if (forward) {
        source.seek(bound);
      } else {
        source.seekForPrev(bound);
      }
      next = collect(source, group, config.keyIndexMaxKeys() / 4, more);
    }

    final long stamp = publishLock.writeLock();
    try {
      if (index.state() != KeyIndex.State.LOADED || !bound.equals(index.bound())) {
        // another thread extended or disabled it first
        return;
      }
      if (index.lastCommitSeq() > view.viewSeq()) {
        metrics.keyIndexDiscardedRefills.increment();
        if (index.recordDiscardedLoad() >= MAX_DISCARDED_LOADS) {
          disableKeyIndex(index, "commits made " + MAX_DISCARDED_LOADS + " refills obsolete");
        }
      } else {
        index.extend(more, next);
        metrics.keyIndexRefills.increment();
      }
    } finally {
      publishLock.unlockWrite(stamp);
    }
  }

  /**
   * Reads the keys of the index's column family from a view, then installs them, unless a commit
   * wrote to the column family after the view was taken; the next read tries again. A column family
   * with more keys than an index may hold keeps the window at the end its policy names, or gives up
   * the index if its policy is {@link KeyIndexPolicy#DISABLE}.
   */
  private void loadKeyIndex(final KeyIndex<K> index) {
    final long group = index.group();
    final int maxKeys = config.keyIndexMaxKeys();
    final boolean keepLowest = index.policy() != KeyIndexPolicy.KEEP_HIGHEST;
    final var loaded = new ArrayList<K>();
    final @Nullable K next;
    final var view = openView(backend.groupRange(group));
    try (final var source = new ViewSource<>(backend, view)) {
      if (keepLowest) {
        source.seek(backend.groupRange(group).from());
      } else {
        source.seekForPrev(backend.groupLastSeekKey(group));
      }
      next = collect(source, group, maxKeys, loaded);
    }

    final long stamp = publishLock.writeLock();
    try {
      if (index.state() != KeyIndex.State.UNLOADED) {
        return;
      }
      if (next != null && index.policy() == KeyIndexPolicy.DISABLE) {
        disableKeyIndex(index, "it has more than " + maxKeys + " keys");
      } else if (index.lastCommitSeq() > view.viewSeq()) {
        metrics.keyIndexDiscardedLoads.increment();
        if (index.recordDiscardedLoad() >= MAX_DISCARDED_LOADS) {
          disableKeyIndex(index, "commits made " + MAX_DISCARDED_LOADS + " loads obsolete");
        }
      } else {
        index.install(loaded, next);
        metrics.keyIndexLoads.increment();
      }
    } finally {
      publishLock.unlockWrite(stamp);
    }
  }

  /**
   * Collects up to {@code max} keys of the group from the source's position in its direction.
   * Returns the first key it didn't collect, or null if the group ended first.
   */
  private @Nullable K collect(
      final ViewSource<K, V, T> source, final long group, final int max, final List<K> into) {
    while (source.isValid() && backend.groupOf(source.key()) == group) {
      if (into.size() >= max) {
        return source.key();
      }
      into.add(source.key());
      source.advance();
    }
    return null;
  }

  /** The key index of a column family, or null if it has none. */
  @Nullable KeyIndex<K> keyIndex(final long columnFamily) {
    return keyIndexes.get(columnFamily);
  }

  /** Under the write lock: applies a commit's keys to the indexes of their column families. */
  private void updateKeyIndexes(final K[] keys, final @Nullable V[] values, final long seq) {
    if (keyIndexes.isEmpty()) {
      return;
    }
    final int maxKeys = config.keyIndexMaxKeys();
    // the keys are sorted, so the keys of a column family are consecutive
    int from = 0;
    while (from < keys.length) {
      final long columnFamily = backend.groupOf(keys[from]);
      int to = from + 1;
      while (to < keys.length && backend.groupOf(keys[to]) == columnFamily) {
        to++;
      }
      final var index = keyIndexes.get(columnFamily);
      if (index != null) {
        index.recordCommit(seq);
        if (index.state() == KeyIndex.State.LOADED) {
          index.apply(keys, values, from, to, maxKeys);
          if (index.size() > maxKeys) {
            disableKeyIndex(index, "it has more than " + maxKeys + " keys");
          }
        }
      }
      from = to;
    }
  }

  private void disableKeyIndex(final KeyIndex<K> index, final String reason) {
    index.disable();
    metrics.keyIndexDisables.increment();
    LOG.info(
        "Disabled the key index of column family {} until the next restart, because {}",
        index.group(),
        reason);
  }

  /**
   * Takes a point-in-time view of the committed state for the keys of a range: a storage cursor and
   * the unflushed versions of the same instant, taken together. The view reads the unflushed
   * versions from the batches when it is used, so opening it copies nothing.
   */
  View<K, V, T> openView(final KeyRange<K> range) {
    ensureUsable();
    final var from = range.from();
    final var to = range.to();
    final long stamp = publishLock.readLock();
    try {
      // the batches first: what is flushed after this is in the batches we hold, what was flushed
      // before is in the storage that the cursor reads
      final var current = batches;
      final var storageCursor = backend.newCursor();
      metrics.iteratorsOpened.increment();
      metrics.of(backend.groupOf(from)).iterators.increment();
      final var sealed = current.sealed();
      final var dirtyRange =
          new DirtyRange<>(
              inRange(current.active(), from, to),
              sealed == null ? null : inRange(sealed, from, to),
              lastSeq);
      return new View<>(storageCursor, dirtyRange, lastSeq);
    } finally {
      publishLock.unlockRead(stamp);
    }
  }

  private static <K extends Comparable<K>, V> NavigableMap<K, Version<V>> inRange(
      final NavigableMap<K, Version<V>> batch, final K from, final @Nullable K to) {
    return to == null ? batch.tailMap(from, true) : batch.subMap(from, true, to, false);
  }

  /**
   * Registers the store's meters in the registry, tagged with {@code storeName} so that several
   * stores can share a registry. Call it again to pick up column families that were first used
   * since; meters that exist are kept.
   */
  public void exportMetrics(final MeterRegistry registry, final String storeName) {
    metrics.export(registry, storeName);
    final var tags = Tags.of("store", storeName);
    Gauge.builder("zeebe.writebehind.pending.bytes", flusher, AsyncFlusher::pendingBytes)
        .baseUnit("bytes")
        .tags(tags)
        .register(registry);
    Gauge.builder(
            "zeebe.writebehind.pending.transactions",
            this,
            store -> store.committedSeq - store.flusher.flushedSeq())
        .tags(tags)
        .register(registry);
    Gauge.builder(
            "zeebe.writebehind.pending.age",
            flusher,
            f -> f.oldestUnflushedAgeNanos() / 1_000_000_000d)
        .baseUnit("seconds")
        .tags(tags)
        .register(registry);
    if (cache != null) {
      Gauge.builder("zeebe.writebehind.cache.entries", cache, Cache::estimatedSize)
          .tags(tags)
          .register(registry);
    }
  }

  Backend<K, V, T> backend() {
    return backend;
  }

  WriteBehindMetrics metrics() {
    return metrics;
  }

  /**
   * Waits until the storage holds every transaction committed before this call. Fails if the writer
   * fails or the flush takes longer than the configured timeout.
   */
  public void awaitFlushed() {
    // under the lock that commits hold to publish: a commit that is half published is visible to
    // readers already, so it must be part of the target; with the lock, no commit is half published
    final long target;
    final long stamp = publishLock.readLock();
    try {
      target = committedSeq;
    } finally {
      publishLock.unlockRead(stamp);
    }
    flusher.awaitFlushed(target);
  }

  /** Throws if the writer failed or the store is closed, so that callers fail fast. */
  void ensureUsable() {
    final var cause = flusher.failure();
    if (cause != null) {
      throw new IllegalStateException(
          "Expected the write-behind writer to keep the storage up to date, but it failed", cause);
    }
    if (closed) {
      throw new IllegalStateException(
          "Expected the write-behind store to be open, but it is closed");
    }
  }

  /** Stops accepting commits, lets the writer flush what is queued, and stops it. */
  @Override
  public void close() {
    final long stamp = publishLock.writeLock();
    try {
      if (closed) {
        return;
      }
      closed = true;
      flusher.requestStop();
    } finally {
      publishLock.unlockWrite(stamp);
    }
    flusher.awaitStopped();
  }

  /**
   * Called by the writer: seals the active batch, so that commits go to a new one. {@code drain}
   * takes the queued transactions of the sealed batch, under the lock that commits hold to publish,
   * so that the batch and the queue hold the same commits.
   */
  private NavigableMap<K, Version<V>> sealBatch(final Runnable drain) {
    final long stamp = publishLock.writeLock();
    try {
      final var current = batches;
      drain.run();
      flushEpoch++;
      batches = new Batches<>(new ConcurrentSkipListMap<>(), current.active());
      return current.active();
    } finally {
      publishLock.unlockWrite(stamp);
    }
  }

  /**
   * Called by the writer after the storage holds the sealed batch: moves its values to the cache,
   * then drops the batch. A reader finds a value in the batch or in the cache, never in neither.
   * The cache only gets flushed values, so it never holds one that is newer than the storage.
   */
  private void releaseBatch(final NavigableMap<K, Version<V>> sealed) {
    if (cache != null) {
      // without the history that the versions of the batch keep for readers of older commits; a
      // deleted key is evicted, as a cached tombstone of short-lived state would only fill the
      // cache, and a read of the key finds nothing in the storage
      sealed.forEach(
          (key, version) -> {
            if (version.isTombstone()) {
              cache.invalidate(key);
            } else {
              cache.put(key, new Version<>(version.value(), version.seq()));
            }
          });
    }
    batches = new Batches<>(batches.active(), null);
    flushEpoch++;
  }

  /**
   * Builds the next version of a key on top of the one that the batch holds, for {@link
   * ConcurrentSkipListMap#compute}. Reused by every commit, so that a commit doesn't allocate a
   * function per key; only used under the publish write lock.
   */
  private static final class VersionPublisher<K, V>
      implements BiFunction<K, @Nullable Version<V>, Version<V>> {

    private @Nullable V value;
    private long seq;
    private boolean absentBefore;

    void prepare(final @Nullable V value, final long seq, final boolean absentBefore) {
      this.value = value;
      this.seq = seq;
      this.absentBefore = absentBefore;
    }

    @Override
    public Version<V> apply(final K key, final @Nullable Version<V> previous) {
      // the chain keeps what the batch knew before its oldest version
      final boolean absent = previous == null ? absentBefore : previous.absentBefore();
      return new Version<>(value, seq, previous, absent);
    }
  }

  /** The unflushed commits: the active batch, and the sealed one that the writer is flushing. */
  private record Batches<K extends Comparable<K>, V>(
      NavigableMap<K, Version<V>> active, @Nullable NavigableMap<K, Version<V>> sealed) {

    /**
     * The latest version of the key up to the commit with the given sequence: from the active
     * batch, or else from the sealed one. Null if neither has one, then the cache or the storage
     * has the latest value up to that commit.
     */
    @Nullable Version<V> getAsOf(final K key, final long seq) {
      final var active = this.active.get(key);
      final var fromActive = active == null ? null : active.asOf(seq);
      if (fromActive != null || sealed == null) {
        return fromActive;
      }
      final var fromSealed = sealed.get(key);
      return fromSealed == null ? null : fromSealed.asOf(seq);
    }
  }

  /**
   * A storage cursor plus the unflushed versions of the same instant, restricted to a range.
   *
   * @param viewSeq the sequence of the last commit that the view includes
   */
  record View<K extends Comparable<K>, V, T>(
      Backend.Cursor<K, T> storageCursor, DirtyRange<K, V> dirty, long viewSeq) {}
}

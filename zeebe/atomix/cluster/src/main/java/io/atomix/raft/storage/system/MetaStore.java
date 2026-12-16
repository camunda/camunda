/*
 * Copyright 2015-present Open Networking Foundation
 * Copyright © 2020 camunda services GmbH (info@camunda.com)
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License
 */
package io.atomix.raft.storage.system;

import static com.google.common.base.MoreObjects.toStringHelper;

import com.google.common.base.Preconditions;
import io.atomix.cluster.MemberId;
import io.atomix.raft.metrics.MetaStoreMetrics;
import io.atomix.raft.storage.RaftStorage;
import io.atomix.raft.storage.StorageException;
import io.atomix.raft.storage.serializer.MetaEncoder;
import io.atomix.raft.storage.serializer.MetaStoreSerializer;
import io.camunda.zeebe.journal.JournalMetaStore;
import io.camunda.zeebe.journal.fs.PosixFs;
import io.camunda.zeebe.util.VisibleForTesting;
import io.micrometer.core.instrument.MeterRegistry;
import java.io.File;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.StandardOpenOption;
import java.util.OptionalLong;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Manages persistence of server configurations.
 *
 * <p>The server metastore is responsible for persisting server configurations. Each server persists
 * their current {@link #loadTerm() term} and last {@link #loadVote() vote} as is dictated by the
 * Raft consensus algorithm. Additionally, the metastore is responsible for storing the last know
 * server {@link Configuration}, including cluster membership.
 */
public class MetaStore implements JournalMetaStore, AutoCloseable {

  private final Logger log = LoggerFactory.getLogger(getClass());
  private final FileChannel configurationChannel;
  private final File confFile;
  private final MetaStoreSerializer serializer = new MetaStoreSerializer();
  private final FileChannel metaFileChannel;
  private final MetaStoreMetrics metrics;

  // volatile to avoid synchronizing on the whole meta store when reading this single value
  private volatile long lastFlushedIndex;
  private volatile long commitIndex;
  // kept here so that reading it does not reload the buffer, which holds the pending commit index
  private volatile OptionalLong incarnation = OptionalLong.empty();
  private volatile boolean writesDiscarded;

  public MetaStore(final RaftStorage storage, final MeterRegistry meterRegistry)
      throws IOException {
    this(storage, meterRegistry, new PosixFs());
  }

  @VisibleForTesting
  MetaStore(final RaftStorage storage, final MeterRegistry meterRegistry, final PosixFs posixFs)
      throws IOException {
    if (!(storage.directory().isDirectory() || storage.directory().mkdirs())) {
      throw new IllegalArgumentException(
          String.format("Can't create storage directory [%s].", storage.directory()));
    }

    metrics = new MetaStoreMetrics(String.valueOf(storage.partitionId()), meterRegistry);

    // Note that for raft safety, irrespective of the storage level, <term, vote> metadata is always
    // persisted on disk.
    final File metaFile = new File(storage.directory(), String.format("%s.meta", storage.prefix()));
    MetaStoreRecord record = null;
    final var initFromFile = metaFile.exists();
    if (!initFromFile) {
      Files.write(
          metaFile.toPath(),
          new byte[32], // write zeros to prevent reading junk values
          StandardOpenOption.CREATE_NEW,
          StandardOpenOption.WRITE,
          StandardOpenOption.SYNC);

      // initialize the lastFlushedIndex to its null value; otherwise it will read it as 0 since
      // all bytes in the empty file are now 0
      lastFlushedIndex = MetaEncoder.lastFlushedIndexNullValue();
      commitIndex = MetaEncoder.commitIndexNullValue();
      record = new MetaStoreRecord(0, lastFlushedIndex, commitIndex, "", incarnation, 0);
    }

    // After a failed write, the page cache may hold data that never reached the disk, and a restart
    // on the same node would read it. Drop it before reading the files, so that they are read from
    // disk, like on another node. Best effort, see PosixFs#dropPageCache.
    if (initFromFile) {
      posixFs.dropPageCache(metaFile.toPath());
    }
    metaFileChannel =
        FileChannel.open(
            metaFile.toPath(),
            StandardOpenOption.READ,
            StandardOpenOption.WRITE,
            StandardOpenOption.DSYNC);

    // Read existing meta info if the file was present
    if (initFromFile) {
      readMetaFromFile();
      record = serializer.readRecord();
      lastFlushedIndex = record.lastFlushedIndex();
      commitIndex = record.commitIndex();
      incarnation = record.incarnation();
    }
    // rewrite meta file with current schema
    initializeMetaBuffer(record);

    confFile = new File(storage.directory(), String.format("%s.conf", storage.prefix()));

    if (confFile.exists()) {
      posixFs.dropPageCache(confFile.toPath());
    } else {
      Files.write(
          confFile.toPath(),
          new byte[32], // write zeros to prevent reading junk values
          StandardOpenOption.CREATE_NEW,
          StandardOpenOption.WRITE,
          StandardOpenOption.SYNC);
    }
    configurationChannel =
        FileChannel.open(confFile.toPath(), StandardOpenOption.READ, StandardOpenOption.WRITE);
  }

  /**
   * Stores the current server term.
   *
   * @param term The current server term.
   */
  public synchronized void storeTerm(final long term) {
    log.trace("Store term {}", term);
    serializer.writeTerm(term);
    writeToFile(serializer.metaByteBuffer(), metaFileChannel, false);
  }

  /**
   * Loads the stored server term.
   *
   * @return The stored server term.
   */
  public synchronized long loadTerm() {
    readMetaFromFile();
    return serializer.readTerm();
  }

  /** Removes the last vote, which a server does when it moves to a new term. */
  public synchronized void clearVote() {
    storeVote(null, 0);
  }

  /**
   * Stores the last voted server and its incarnation. A vote is for one life of the member: another
   * incarnation of it is another candidate.
   *
   * @param vote The server vote.
   * @param incarnation The incarnation of the server that has the vote.
   */
  public synchronized void storeVote(final MemberId vote, final long incarnation) {
    log.trace("Store vote {} of incarnation {}", vote, incarnation);
    final String id = vote == null ? null : vote.id();
    serializer.writeVotedFor(id, incarnation);
    writeToFile(serializer.metaByteBuffer(), metaFileChannel, false);
  }

  /**
   * Loads the incarnation of the server that has the last vote. It is 0 without a vote and for a
   * vote of a version that did not store it.
   */
  public synchronized long loadVoteIncarnation() {
    readMetaFromFile();
    return serializer.readVotedForIncarnation();
  }

  /**
   * Loads the last vote for the server.
   *
   * @return The last vote for the server.
   */
  public synchronized MemberId loadVote() {
    readMetaFromFile();
    final String id = serializer.readVotedFor();
    return id.isEmpty() ? null : MemberId.from(id);
  }

  /**
   * Stores the incarnation of this server: which life of its member the data in this directory
   * belongs to. It is stored once, before the server takes part in Raft, and it is never changed:
   * it is lost only together with the term and the vote, when the data is deleted.
   *
   * @throws IllegalStateException if another incarnation is already stored
   */
  public synchronized void storeIncarnation(final long incarnation) {
    final var stored = this.incarnation;
    if (stored.isPresent()) {
      Preconditions.checkState(
          stored.getAsLong() == incarnation,
          "Cannot store incarnation %s, incarnation %s is already stored",
          incarnation,
          stored.getAsLong());
      return;
    }
    log.debug("Store incarnation {}", incarnation);
    serializer.writeIncarnation(incarnation);
    writeToFile(serializer.metaByteBuffer(), metaFileChannel, true);
    this.incarnation = OptionalLong.of(incarnation);
  }

  /**
   * Loads the incarnation of this server. It is empty for a new directory and for one written by a
   * version that did not store it.
   */
  public OptionalLong loadIncarnation() {
    return incarnation;
  }

  @Override
  public synchronized void storeLastFlushedIndex(final long index) {
    if (index == lastFlushedIndex) {
      log.trace("Skip storing same last flushed index {}", index);
      return;
    }

    log.trace("Store last flushed index {} and commitIndex {}", index, commitIndex);
    try (final var ignored = metrics.observeLastFlushedIndexUpdate()) {
      serializer.writeLastFlushedIndex(index);
      writeToFile(serializer.metaByteBuffer(), metaFileChannel, false);
      lastFlushedIndex = index;
    }
  }

  @Override
  public long loadLastFlushedIndex() {
    return lastFlushedIndex;
  }

  @Override
  public void resetLastFlushedIndex() {
    storeLastFlushedIndex(MetaEncoder.lastFlushedIndexNullValue());
  }

  @Override
  public boolean hasLastFlushedIndex() {
    return lastFlushedIndex != MetaEncoder.lastFlushedIndexNullValue();
  }

  public void storeCommitIndex(final long index) {
    Preconditions.checkArgument(index >= 0, "commit index must be >= 0");
    if (index == commitIndex) {
      log.trace("Skip storing same last flushed commit index {}", index);
      return;
    }
    commitIndex = index;
    // the commitIndex is only stored in the ByteBuffer, it will be flushed when "lastFlushedIndex"
    // is updated.
    serializer.writeCommitIndex(index);
  }

  public boolean hasCommitIndex() {
    return commitIndex != MetaEncoder.commitIndexNullValue();
  }

  /**
   * @return the currentCommitIndex or -1 if not present. Check with {@link
   *     MetaStore#hasCommitIndex()} if it is initialized.
   */
  public long commitIndex() {
    return commitIndex;
  }

  /**
   * Stores the current cluster configuration.
   *
   * @param configuration The current cluster configuration.
   */
  public synchronized void storeConfiguration(final Configuration configuration) {
    log.trace("Store configuration {}", configuration);
    final var buffer = serializer.writeConfiguration(configuration);
    writeToFile(buffer, configurationChannel, true);
  }

  /**
   * Loads the current cluster configuration.
   *
   * @return The current cluster configuration.
   */
  public synchronized Configuration loadConfiguration() {
    try {
      configurationChannel.position(0);
      final ByteBuffer buffer = ByteBuffer.allocate((int) confFile.length());
      configurationChannel.read(buffer);
      buffer.position(0);
      return serializer.readConfiguration(buffer);
    } catch (final IOException e) {
      throw new StorageException(e);
    }
  }

  /**
   * Makes this store write nothing to its files any more, not even when it is closed. For a store
   * of a directory that another server writes: what this store holds is older than what that server
   * has stored since, and must not overwrite it.
   */
  public synchronized void discardWrites() {
    writesDiscarded = true;
  }

  @Override
  public synchronized void close() {
    try {
      // write to disk what's present in the buffer, as it may have not yet been written.
      try {
        writeToFile(serializer.metaByteBuffer(), metaFileChannel, true);
      } catch (final Exception e) {
        log.warn("Failed to write to metaStore before closing", e);
      }
      metaFileChannel.close();
      configurationChannel.close();
    } catch (final IOException e) {
      log.warn("Failed to close metastore", e);
    }
  }

  @Override
  public String toString() {
    return toStringHelper(this).toString();
  }

  /**
   * Overwrite the file with contents with the current schema
   *
   * @param record with the information to overwrite
   */
  private void initializeMetaBuffer(final MetaStoreRecord record) {
    serializer.writeRecord(record);
    writeToFile(serializer.metaByteBuffer(), metaFileChannel, true);
  }

  /** Load the Meta file into metaBuffer */
  private void readMetaFromFile() {
    try {
      metaFileChannel.read(serializer.metaByteBuffer(), 0);
    } catch (final IOException e) {
      throw new StorageException(e);
    }
  }

  private void writeToFile(final ByteBuffer buffer, final FileChannel file, final boolean force) {
    if (writesDiscarded) {
      return;
    }
    try {
      buffer.position(0);
      file.write(buffer, 0);
      if (force) {
        file.force(true);
      }
    } catch (final IOException e) {
      throw new StorageException(e);
    }
  }
}

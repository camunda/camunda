/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.atomix.raft;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.atomix.cluster.MemberId;
import io.atomix.raft.storage.RaftStorage;
import io.atomix.raft.storage.log.RaftLogFlusher;
import io.atomix.raft.storage.system.MetaStore;
import io.camunda.zeebe.journal.CorruptedJournalException;
import io.camunda.zeebe.journal.JournalMetaStore;
import io.camunda.zeebe.journal.file.SegmentedJournal;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.io.IOException;
import org.awaitility.Awaitility;
import org.junit.Rule;
import org.junit.Test;

/**
 * Regression tests for https://github.com/camunda/camunda/issues/69499: a journal that lost
 * committed entries loads as a shorter log than the persisted commit index, and startup only
 * clamped the commit index to the truncated log, silently. The journal's own restart check cannot
 * detect the loss, because it compares against a persisted {@code lastFlushedIndex}, which is only
 * written when the journal closes cleanly or when a flushing strategy flushes: after a crash of a
 * journal with the default noop flusher, it was never persisted. The tests here simulate that crash
 * by clearing the persisted {@code lastFlushedIndex} after the shutdown.
 */
public class RaftStartupCommitIndexConsistencyTest {

  private static final SimpleMeterRegistry METRICS = new SimpleMeterRegistry();

  /** The number of entries appended before the follower's log is damaged. */
  private static final int ENTRY_COUNT = 20;

  @Rule
  public RaftRule raftRule =
      RaftRule.withBootstrappedNodes(
          3,
          new RaftRule.Configurator() {
            @Override
            public void configure(final MemberId id, final RaftServer.Builder builder) {
              // the noop flusher is the production default: it never persists a lastFlushedIndex
              // while the server runs
              final var storage = builder.storage;
              builder.withStorage(
                  RaftStorage.builder(builder.meterRegistry)
                      .withDirectory(storage.directory())
                      .withSnapshotStore(storage.getPersistedSnapshotStore())
                      .withFlusherFactory(RaftLogFlusher.Factory::noop)
                      .build());
            }
          });

  @Test
  public void shouldFailStartupWhenCommittedEntriesWereLostFromTheLog() throws Exception {
    // given - a follower with committed entries in its journal
    final var follower = raftRule.getFollower().orElseThrow();
    final var commitIndex = raftRule.appendEntries(ENTRY_COUNT);
    final String followerId = follower.name();
    awaitFollowerCommit(follower, commitIndex);
    raftRule.shutdownServer(follower);

    // the journal loses its last committed entries, as when they read back as zeros, and the
    // process crashed before: no lastFlushedIndex was persisted for the journal to notice the
    // loss against, so the remaining log is one the journal accepts without error
    final long lostEntries = 3;
    truncateLogTo(followerId, commitIndex - lostEntries);
    clearLastFlushedIndex(followerId);

    // when - the follower restarts
    // then - startup fails instead of silently clamping the commit index to the truncated log
    assertThatThrownBy(() -> raftRule.joinCluster(followerId))
        .describedAs(
            "The log cannot contain the committed entries the persisted commit index claims, so"
                + " the journal must be reported as corrupted")
        .isInstanceOf(CorruptedJournalException.class);
  }

  @Test
  public void shouldNotFailStartupWhenTheLogWasResetToTheCommitIndex() throws Exception {
    // given - a follower whose log ends one entry below the persisted commit index, like after
    // resetLogOnReceivingSnapshot reset the log to the commit index and the follower crashed
    // before the leader appended anything to the empty log: this is the legitimate boundary of
    // the check, because RaftLog#reset may be called with the commit index itself
    final var follower = raftRule.getFollower().orElseThrow();
    final var commitIndex = raftRule.appendEntries(ENTRY_COUNT);
    final String followerId = follower.name();
    awaitFollowerCommit(follower, commitIndex);
    raftRule.shutdownServer(follower);

    truncateLogTo(followerId, commitIndex - 1);
    clearLastFlushedIndex(followerId);

    // when/then - the follower restarts and joins the cluster again
    raftRule.joinCluster(followerId);
    Awaitility.await("restarted follower has caught up with the leader again")
        .until(
            () -> raftRule.getServer(followerId).getContext().getCommitIndex(),
            index -> index >= commitIndex);
  }

  private void awaitFollowerCommit(final RaftServer follower, final long commitIndex) {
    Awaitility.await("follower has committed all appended entries")
        .until(() -> follower.getContext().getCommitIndex(), index -> index >= commitIndex);
  }

  /**
   * Truncates the member's journal so that it ends at the given index, by opening it once with an
   * in-memory meta store. This leaves behind the on-disk state of a journal whose committed tail
   * entries are unreadable, without touching the Raft metadata.
   */
  private void truncateLogTo(final String memberId, final long lastIndex) {
    try (final var journal =
        SegmentedJournal.builder(METRICS)
            .withName("atomix")
            .withDirectory(raftRule.getMemberDirectory(memberId))
            .withFreeDiskSpace(100)
            .withMetaStore(new JournalMetaStore.InMemory())
            .build()) {
      assertThat(journal.getLastIndex()).isGreaterThanOrEqualTo(lastIndex);
      journal.deleteAfter(lastIndex);
    }
  }

  /**
   * Clears the persisted {@code lastFlushedIndex} of the member, simulating a crash before the
   * journal ever persisted it: the journal's own restart check cannot fire anymore, so only the
   * comparison of the commit index against the log can detect the loss.
   */
  private void clearLastFlushedIndex(final String memberId) throws IOException {
    final var storage =
        RaftStorage.builder(METRICS).withDirectory(raftRule.getMemberDirectory(memberId)).build();
    try (final var metaStore = new MetaStore(storage, METRICS)) {
      assertThat(metaStore.hasLastFlushedIndex())
          .describedAs("the clean shutdown must have persisted a lastFlushedIndex to clear")
          .isTrue();
      metaStore.resetLastFlushedIndex();
    }
  }
}

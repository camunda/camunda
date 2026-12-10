/*
 * Copyright © 2020 camunda services GmbH (info@camunda.com)
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package io.atomix.raft.storage.log;

import static org.assertj.core.api.Assertions.assertThat;

import io.atomix.raft.storage.log.entry.RaftLogEntry;
import io.atomix.raft.storage.log.entry.SerializedApplicationEntry;
import io.camunda.zeebe.journal.JournalMetaStore.InMemory;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.io.File;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.AutoClose;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class RaftLogCommittedReaderTest {

  private RaftLog raftlog;
  private RaftLogReader committedReader;

  @AutoClose private final MeterRegistry meterRegistry = new SimpleMeterRegistry();

  private final ByteBuffer data =
      ByteBuffer.allocate(Integer.BYTES).order(ByteOrder.LITTLE_ENDIAN).putInt(123456);

  @BeforeEach
  void setup(@TempDir final File directory) {
    raftlog =
        RaftLog.builder(meterRegistry)
            .withDirectory(directory)
            .withName("test")
            .withMetaStore(new InMemory())
            .build();
    committedReader = raftlog.openCommittedReader();
  }

  @AfterEach
  void tearDown() {
    committedReader.close();
    raftlog.close();
  }

  @Test
  void shouldReadOnlyCommittedEntries() {
    // given
    appendEntries(3);

    // when
    raftlog.setCommitIndex(2);

    // then
    assertThat(committedReader.hasNext()).isTrue();
    assertThat(committedReader.next().index()).isEqualTo(1);

    assertThat(committedReader.hasNext()).isTrue();
    assertThat(committedReader.next().index()).isEqualTo(2);

    assertThat(committedReader.hasNext()).isFalse();
  }

  @Test
  void shouldSeekToIndex() {
    // given
    appendEntries(10);
    raftlog.setCommitIndex(10);

    // when
    final var nextIndex = committedReader.seek(5);

    // then
    assertThat(nextIndex).isEqualTo(5);
    assertThat(committedReader.hasNext()).isTrue();
    assertThat(committedReader.next().index()).isEqualTo(5);
  }

  @Test
  void shouldNotSeekBeyondCommittedIndex() {
    // given
    appendEntries(10);
    raftlog.setCommitIndex(4);

    // when
    final var nextIndex = committedReader.seek(5);

    // then
    assertThat(nextIndex).isEqualTo(5);
    assertThat(committedReader.hasNext()).isFalse();
  }

  @Test
  void shouldSeekToLastCommittedIndex() {
    // given
    appendEntries(10);
    raftlog.setCommitIndex(5);

    // when
    final var nextIndex = committedReader.seekToLast();

    // then
    assertThat(nextIndex).isEqualTo(5);
    assertThat(committedReader.hasNext()).isTrue();
    assertThat(committedReader.next().index()).isEqualTo(5);
  }

  @Test
  void shouldSeekToAsqnWithInCommittedIndex() {
    // given
    appendEntries(10);
    raftlog.setCommitIndex(4);

    // when
    final var nextIndex = committedReader.seekToAsqn(5);

    // then
    assertThat(nextIndex).isEqualTo(4);
    assertThat(committedReader.hasNext()).isTrue();
    assertThat(committedReader.next().getPersistedRaftRecord().asqn()).isEqualTo(4);
  }

  @Test
  void shouldSeekToLastAsqnWithInCommittedIndex() {
    // given
    appendEntries(10);
    raftlog.setCommitIndex(4);

    // when
    final var nextIndex = committedReader.seekToAsqn(Long.MAX_VALUE);

    // then
    assertThat(nextIndex).isEqualTo(4);
    assertThat(committedReader.hasNext()).isTrue();
    assertThat(committedReader.next().getPersistedRaftRecord().asqn()).isEqualTo(4);
  }

  @Test
  void shouldPreserveFullTailBytesUntilEndForPassiveReplicationLag() {
    // given - 10 entries appended, only first 4 committed
    appendEntries(10);
    raftlog.setCommitIndex(4);
    committedReader.reset();
    final long uncommittedAtStart;
    try (final var uncommitted = raftlog.openUncommittedReader()) {
      uncommitted.reset();
      uncommittedAtStart = uncommitted.bytesUntilEnd();
    }

    // when
    final long fullTailAtStart = committedReader.bytesUntilEnd();
    appendEntries(11, 5);
    final long fullTailAfterAppend = committedReader.bytesUntilEnd();
    for (int i = 0; i < 4; i++) {
      committedReader.next();
    }

    // then - bytesUntilEnd() still covers uncommitted tail for PASSIVE-member lag accounting
    assertThat(fullTailAtStart).isEqualTo(uncommittedAtStart);
    assertThat(fullTailAfterAppend).isGreaterThan(fullTailAtStart);
    assertThat(committedReader.hasNext()).isFalse();
    assertThat(committedReader.bytesUntilEnd()).isGreaterThan(0L);
  }

  @Test
  void shouldExcludeUncommittedTailFromCommittedBytesUntilEnd() {
    // given - 10 entries appended, only first 4 committed
    appendEntries(10);
    raftlog.setCommitIndex(4);
    committedReader.reset();
    final long fullTailAtStart = committedReader.bytesUntilEnd();

    // when - measure before & after appending uncommitted entries, then drain committed entries
    final long committedAtStart = committedReader.committedBytesUntilEnd();
    appendEntries(11, 5);
    final long committedAfterUncommittedAppend = committedReader.committedBytesUntilEnd();
    for (int i = 0; i < 4; i++) {
      committedReader.next();
    }

    // then - immune to concurrent uncommitted appends and drops to zero once committed entries end
    assertThat(committedAtStart).isGreaterThan(0L).isLessThan(fullTailAtStart);
    assertThat(committedAfterUncommittedAppend).isEqualTo(committedAtStart);
    assertThat(committedReader.committedBytesUntilEnd()).isZero();
  }

  private void appendEntries(final int count) {
    appendEntries(1, count);
  }

  private void appendEntries(final int startPosition, final int count) {
    for (int i = 0; i < count; i++) {
      final int pos = startPosition + i;
      final var applicationEntry = new SerializedApplicationEntry(pos, pos, data);
      final var entry = new RaftLogEntry(1, applicationEntry);
      raftlog.append(entry);
    }
  }
}

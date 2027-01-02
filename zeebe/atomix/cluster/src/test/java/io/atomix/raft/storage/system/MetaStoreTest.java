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
package io.atomix.raft.storage.system;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Named.named;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

import io.atomix.cluster.MemberId;
import io.atomix.raft.cluster.RaftMember;
import io.atomix.raft.cluster.RaftMember.Type;
import io.atomix.raft.cluster.impl.DefaultRaftMember;
import io.atomix.raft.storage.RaftStorage;
import io.camunda.zeebe.journal.fs.PosixFs;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.AutoClose;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

class MetaStoreTest {
  @TempDir Path temporaryFolder;
  @AutoClose MeterRegistry meterRegistry = new SimpleMeterRegistry();
  private MetaStore metaStore;
  private RaftStorage storage;

  @BeforeEach
  public void setup() throws IOException {
    storage = RaftStorage.builder(meterRegistry).withDirectory(temporaryFolder.toFile()).build();
    metaStore = new MetaStore(storage, meterRegistry);
  }

  @AfterEach
  public void tearDown() {
    metaStore.close();
  }

  @Test
  void shouldDropPageCacheOfExistingFilesBeforeReadingThem() throws IOException {
    // given - the files exist from a previous start
    metaStore.close();
    final var posixFs = mock(PosixFs.class);

    // when
    metaStore = new MetaStore(storage, meterRegistry, posixFs);

    // then
    verify(posixFs).dropPageCache(temporaryFolder.resolve(storage.prefix() + ".meta"));
    verify(posixFs).dropPageCache(temporaryFolder.resolve(storage.prefix() + ".conf"));
  }

  @Test
  void shouldNotDropPageCacheOfNewFiles() throws IOException {
    // given
    final var newStorage =
        RaftStorage.builder(meterRegistry)
            .withDirectory(temporaryFolder.resolve("new").toFile())
            .build();
    final var posixFs = mock(PosixFs.class);

    // when
    try (final var newMetaStore = new MetaStore(newStorage, meterRegistry, posixFs)) {

      // then
      verifyNoInteractions(posixFs);
    }
  }

  @Nested
  final class MetadataTest {

    @Test
    void shouldStoreAndLoadTerm() {
      // when
      metaStore.storeTerm(2L);

      // then
      assertThat(metaStore.loadTerm()).isEqualTo(2L);
    }

    @Test
    void shouldStoreAndLoadVote() {
      // when
      metaStore.storeVote(new MemberId("id"), 0);

      // then
      assertThat(metaStore.loadVote().id()).isEqualTo("id");
    }

    @Test
    void shouldLoadExistingTerm() throws IOException {
      // given
      metaStore.storeTerm(2L);

      // when
      metaStore.close();
      metaStore = new MetaStore(storage, meterRegistry);

      // then
      assertThat(metaStore.loadTerm()).isEqualTo(2L);
    }

    @Test
    void shouldLoadExistingVote() throws IOException {
      // given
      metaStore.storeVote(new MemberId("id"), 0);

      // when
      metaStore.close();
      metaStore = new MetaStore(storage, meterRegistry);

      // then
      assertThat(metaStore.loadVote().id()).isEqualTo("id");
    }

    @Test
    void shouldLoadEmptyMeta() {
      // when -then
      assertThat(metaStore.loadVote()).isNull();

      // when - then
      assertThat(metaStore.loadTerm()).isEqualTo(0);
    }

    @Test
    void shouldLoadEmptyVoteWhenTermExists() {
      // given
      metaStore.storeTerm(1);

      // when - then
      assertThat(metaStore.loadVote()).isNull();
    }

    @Test
    void shouldLoadLatestValuesAfterRestart() throws IOException {
      //  given
      metaStore.storeTerm(2L);
      metaStore.storeCommitIndex(1L);
      metaStore.storeVote(MemberId.from("1"), 0);
      metaStore.storeTerm(3L);
      metaStore.storeCommitIndex(2L);
      // different length than previous value
      metaStore.storeVote(MemberId.from("11029830219830192831"), 0);

      // when
      metaStore.close();
      metaStore = new MetaStore(storage, meterRegistry);

      // then
      assertThat(metaStore.loadTerm()).isEqualTo(3L);
      assertThat(metaStore.commitIndex()).isEqualTo(2L);
      assertThat(metaStore.loadVote().id()).isEqualTo("11029830219830192831");
    }

    @Test
    void shouldStoreAndLoadLastFlushedIndex() {
      // given
      metaStore.storeLastFlushedIndex(5L);

      // when/then
      assertThat(metaStore.loadLastFlushedIndex()).isEqualTo(5L);
    }

    @Test
    void shouldStoreAndLoadLastFlushedIndexAfterRestart() throws IOException {
      // given
      metaStore.storeLastFlushedIndex(5L);

      // when
      metaStore.close();
      metaStore = new MetaStore(storage, meterRegistry);

      // then
      assertThat(metaStore.loadLastFlushedIndex()).isEqualTo(5L);
    }

    @Test
    void shouldRestoreTheCachedIndexWhenAnUncertainWriteReachedDisk() throws IOException {
      // given - simulate a failed advance that reached disk but did not update the cache
      metaStore.storeLastFlushedIndex(5L);
      try (final var disk = new MetaStore(storage, meterRegistry)) {
        disk.storeLastFlushedIndex(7L);
      }

      // when - truncation rewrites the safe prefix
      metaStore.storeLastFlushedIndex(5L);

      // then - reopen without closing the original store, which would rewrite its buffer
      try (final var reopened = new MetaStore(storage, meterRegistry)) {
        assertThat(reopened.loadLastFlushedIndex()).isEqualTo(5L);
      }
    }

    @Test
    void shouldUpdateCommitIndexDuringMetadataIoAndPersistItWithTheNextWrite() throws IOException {
      // given - a background metadata write holds the monitor
      synchronized (metaStore) {
        final var update = CompletableFuture.runAsync(() -> metaStore.storeCommitIndex(5));
        assertThat(update).succeedsWithin(Duration.ofSeconds(5));
      }

      // when - reloading the buffer must not lose the pending commit index
      metaStore.loadTerm();
      metaStore.storeLastFlushedIndex(6);

      // then - inspect the file before close writes it again
      try (final var reopened = new MetaStore(storage, meterRegistry)) {
        assertThat(reopened.commitIndex()).isEqualTo(5);
      }
    }

    @Test
    void shouldLoadLatestWrittenIndex() throws IOException {
      // given
      metaStore.storeLastFlushedIndex(5L);

      // when
      metaStore.storeLastFlushedIndex(7L);

      // then
      assertThat(metaStore.loadLastFlushedIndex()).isEqualTo(7L);

      // when
      metaStore.storeLastFlushedIndex(8L);

      metaStore.close();
      metaStore = new MetaStore(storage, meterRegistry);

      // then
      assertThat(metaStore.loadLastFlushedIndex()).isEqualTo(8L);
    }

    @Test
    void shouldStoreAndLoadAllMetadata() {
      // when
      metaStore.storeTerm(1L);
      metaStore.storeLastFlushedIndex(2L);
      metaStore.storeCommitIndex(12);
      metaStore.storeVote(MemberId.from("a1029381092831"), 0);

      // then
      assertThat(metaStore.loadTerm()).isEqualTo(1L);
      assertThat(metaStore.loadLastFlushedIndex()).isEqualTo(2L);
      assertThat(metaStore.commitIndex()).isEqualTo(12);
      assertThat(metaStore.loadVote()).isEqualTo(MemberId.from("a1029381092831"));
    }
  }

  @Nested
  final class IncarnationTest {

    @Test
    void shouldHaveNoIncarnationInANewDirectory() {
      // then
      assertThat(metaStore.loadIncarnation()).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(longs = {0L, 7L, -1L, Long.MIN_VALUE, Long.MAX_VALUE})
    void shouldLoadTheStoredIncarnationAfterRestart(final long incarnation) throws IOException {
      // given
      metaStore.storeIncarnation(incarnation);

      // when
      metaStore.close();
      metaStore = new MetaStore(storage, meterRegistry);

      // then
      assertThat(metaStore.loadIncarnation()).hasValue(incarnation);
    }

    @Test
    void shouldKeepTheIncarnationWhenTermAndVoteChange() throws IOException {
      // given
      metaStore.storeIncarnation(7L);

      // when
      metaStore.storeTerm(3L);
      metaStore.storeVote(MemberId.from("a-longer-member-id"), 0);
      metaStore.storeLastFlushedIndex(5L);
      metaStore.close();
      metaStore = new MetaStore(storage, meterRegistry);

      // then
      assertThat(metaStore.loadIncarnation()).hasValue(7L);
      assertThat(metaStore.loadTerm()).isEqualTo(3L);
      assertThat(metaStore.loadVote()).isEqualTo(MemberId.from("a-longer-member-id"));
    }

    @ParameterizedTest
    @ValueSource(longs = {0L, 7L, -1L})
    void shouldLoadTheIncarnationOfTheVoteAfterRestart(final long incarnation) throws IOException {
      // given
      metaStore.storeVote(MemberId.from("2"), incarnation);

      // when
      metaStore.close();
      metaStore = new MetaStore(storage, meterRegistry);

      // then
      assertThat(metaStore.loadVote()).isEqualTo(MemberId.from("2"));
      assertThat(metaStore.loadVoteIncarnation()).isEqualTo(incarnation);
    }

    @Test
    void shouldClearTheVoteAndItsIncarnation() throws IOException {
      // given
      metaStore.storeVote(MemberId.from("2"), 7L);

      // when
      metaStore.clearVote();

      // then
      assertThat(metaStore.loadVote()).isNull();
      assertThat(metaStore.loadVoteIncarnation()).isZero();
    }

    @Test
    void shouldKeepAPendingCommitIndexWhenTheIncarnationIsRead() throws IOException {
      // given a commit index that is not written yet: it is written with the next flushed index
      metaStore.storeIncarnation(0L);
      metaStore.storeCommitIndex(12L);

      // when
      metaStore.loadIncarnation();
      metaStore.storeLastFlushedIndex(12L);
      metaStore.close();
      metaStore = new MetaStore(storage, meterRegistry);

      // then
      assertThat(metaStore.commitIndex()).isEqualTo(12L);
    }

    @Test
    void shouldNotReplaceTheStoredIncarnation() {
      // given
      metaStore.storeIncarnation(7L);

      // when - then
      assertThatThrownBy(() -> metaStore.storeIncarnation(8L))
          .isInstanceOf(IllegalStateException.class);
      assertThat(metaStore.loadIncarnation()).hasValue(7L);
    }

    @Test
    void shouldAcceptTheStoredIncarnationAgain() {
      // given
      metaStore.storeIncarnation(0L);

      // when
      metaStore.storeIncarnation(0L);

      // then
      assertThat(metaStore.loadIncarnation()).hasValue(0L);
    }

    @Test
    void shouldHaveNoIncarnationInAFileOfAVersionWithoutIt() throws IOException {
      // given - a meta file as the schema version 5 wrote it, without the incarnation
      metaStore.close();
      final var votedFor = "2".getBytes(StandardCharsets.UTF_8);
      final var legacy = ByteBuffer.allocate(256).order(ByteOrder.LITTLE_ENDIAN);
      legacy.put((byte) 1); // version of the file
      legacy.putShort((short) 24).putShort((short) 6).putShort((short) 8).putShort((short) 5);
      legacy.putLong(4L).putLong(10L).putLong(9L); // term, lastFlushedIndex, commitIndex
      legacy.putInt(votedFor.length).put(votedFor);
      Files.write(temporaryFolder.resolve(storage.prefix() + ".meta"), legacy.array());

      // when
      metaStore = new MetaStore(storage, meterRegistry);

      // then - 0 is not assumed, and the other values are kept
      assertThat(metaStore.loadIncarnation()).isEmpty();
      assertThat(metaStore.loadTerm()).isEqualTo(4L);
      assertThat(metaStore.loadLastFlushedIndex()).isEqualTo(10L);
      assertThat(metaStore.commitIndex()).isEqualTo(9L);
      assertThat(metaStore.loadVote()).isEqualTo(MemberId.from("2"));
      assertThat(metaStore.loadVoteIncarnation()).isZero();
    }

    @Test
    void shouldStoreTheIncarnationInAFileOfAVersionWithoutIt() throws IOException {
      // given
      shouldHaveNoIncarnationInAFileOfAVersionWithoutIt();

      // when
      metaStore.storeIncarnation(7L);
      metaStore.close();
      metaStore = new MetaStore(storage, meterRegistry);

      // then
      assertThat(metaStore.loadIncarnation()).hasValue(7L);
      assertThat(metaStore.loadTerm()).isEqualTo(4L);
      assertThat(metaStore.loadVote()).isEqualTo(MemberId.from("2"));
    }
  }

  @Nested
  final class ConfigurationTest {

    @Test
    void shouldLoadEmptyConfig() {
      // when -then
      assertThat(metaStore.loadConfiguration()).isNull();
    }

    @ParameterizedTest
    @MethodSource("provideConfigurations")
    void shouldStoreAndLoadConfiguration(final Configuration config) {
      // given
      metaStore.storeConfiguration(config);

      // when
      final Configuration readConfig = metaStore.loadConfiguration();

      // then
      assertThat(readConfig).isEqualTo(config);
    }

    @Test
    void shouldLoadExistingConfiguration() throws IOException {
      // given
      final Configuration config = getConfiguration(1, 2);
      metaStore.storeConfiguration(config);

      // when
      metaStore.close();
      metaStore = new MetaStore(storage, meterRegistry);

      // then
      final Configuration readConfig = metaStore.loadConfiguration();

      assertThat(readConfig).isEqualTo(config);
    }

    @Test
    void shouldLoadLatestConfigurationAfterRestart() throws IOException {
      // given
      final Configuration firstConfig = getConfiguration(1, 2);
      metaStore.storeConfiguration(firstConfig);
      final Configuration secondConfig = getConfiguration(3, 4);
      metaStore.storeConfiguration(secondConfig);

      // when
      metaStore.close();
      metaStore = new MetaStore(storage, meterRegistry);
      final Configuration readConfig = metaStore.loadConfiguration();

      // then
      assertThat(readConfig).isEqualTo(secondConfig);
    }

    @Test
    void shouldStoreConfigurationMultipleTimes() {
      // given
      final Configuration firstConfig = getConfiguration(1, 2);
      metaStore.storeConfiguration(firstConfig);
      final Configuration secondConfig = getConfiguration(3, 4);
      metaStore.storeConfiguration(secondConfig);

      // when
      final Configuration readConfig = metaStore.loadConfiguration();

      // then
      assertThat(readConfig).isEqualTo(secondConfig);
    }

    private static Configuration getConfiguration(final long index, final long term) {
      return new Configuration(index, term, 1234L, getMembers("0", "1"));
    }

    private static ArrayList<RaftMember> getMembers(final String m0, final String m1) {
      return new ArrayList<>(
          Set.of(
              new DefaultRaftMember(MemberId.from(m0), Type.ACTIVE, Instant.ofEpochMilli(12345)),
              new DefaultRaftMember(MemberId.from(m1), Type.PASSIVE, Instant.ofEpochMilli(12346))));
    }

    private static Stream<Arguments> provideConfigurations() {
      return Stream.of(
          Arguments.of(named("default", getConfiguration(2, 3))),
          Arguments.of(
              named(
                  "joint consensus",
                  new Configuration(2, 3, 1234L, getMembers("0", "2"), getMembers("0", "1")))),
          Arguments.of(
              named(
                  "force configuration",
                  new Configuration(2, 3, 1235L, getMembers("0", "3"), List.of(), true))));
    }
  }
}

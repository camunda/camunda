/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.backup.testkit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.camunda.zeebe.backup.api.ObjectStore;
import io.camunda.zeebe.backup.api.StoredObject;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Shared contract tests every {@link ObjectStore} implementation must satisfy. Each test uses a
 * unique prefix so tests stay independent even when sharing a bucket or container.
 *
 * <p>Listing and single-object reads are assumed read-after-write consistent (S3, GCS, Azure Blob
 * Storage, and local filesystems all provide strong read-after-write consistency).
 */
public interface ObjectStoreContractTest {

  ObjectStore store();

  /**
   * Returns whether this store and its runtime environment can persist non-ASCII object keys.
   * Defaults to {@code true}; filesystem tests may override this to return {@code false} on hosts
   * using a 7-bit ASCII filename encoding (such as {@code C}/{@code POSIX} locale).
   */
  default boolean supportsNonAsciiKeys() {
    return true;
  }

  private static String uniquePrefix() {
    return "contract-" + UUID.randomUUID() + "/";
  }

  private void putAll(final String prefix, final String... names) {
    for (final var name : names) {
      store().put(prefix + name, name.getBytes(StandardCharsets.UTF_8));
    }
  }

  private static List<String> keys(final List<StoredObject> objects) {
    return objects.stream().map(StoredObject::key).toList();
  }

  private static byte[] deterministicBytes(final int length) {
    final var bytes = new byte[length];
    new Random(0x5EED_CAFE_1234L ^ length).nextBytes(bytes);
    return bytes;
  }

  @Test
  default void shouldGetWhatWasPut() {
    // given
    final var key = uniquePrefix() + "a/b.bin";

    // when
    store().put(key, new byte[] {1, 2, 3});

    // then
    assertThat(store().get(key)).hasValue(new byte[] {1, 2, 3});
  }

  @Test
  default void shouldReturnEmptyForMissingObject(@TempDir final Path tempDir) {
    // given
    final var key = uniquePrefix() + "missing";
    final var target = tempDir.resolve("nested/missing.bin");

    // when / then
    assertThat(store().get(key)).isEmpty();
    assertThat(store().openStream(key)).isEmpty();
    assertThat(store().getRange(key, 0, 10)).isEmpty();
    assertThat(store().getRange(key, 100, 10)).isEmpty();
    assertThat(store().openRange(key, 0, 10)).isEmpty();
    assertThat(store().openRange(key, 100, 10)).isEmpty();
    assertThat(store().head(key)).isEmpty();
    assertThat(store().getToFile(key, target)).isFalse();
    assertThat(target).doesNotExist();
  }

  @Test
  default void shouldRoundTripEmptyObject(@TempDir final Path tempDir) throws IOException {
    // given
    final var key = uniquePrefix() + "empty";
    final var target = tempDir.resolve("empty.bin");

    // when
    store().put(key, new byte[0]);

    // then
    assertThat(store().get(key)).hasValue(new byte[0]);
    assertThat(store().head(key)).get().extracting(StoredObject::size).isEqualTo(0L);
    assertThat(store().getRange(key, 0, 10)).hasValue(new byte[0]);
    assertThat(store().getRange(key, 5, 10)).hasValue(new byte[0]);
    try (final var stream = store().openStream(key).orElseThrow()) {
      assertThat(stream.readAllBytes()).isEmpty();
    }
    try (final var range = store().openRange(key, 0, 10).orElseThrow()) {
      assertThat(range.readAllBytes()).isEmpty();
    }
    assertThat(store().getToFile(key, target)).isTrue();
    assertThat(Files.readAllBytes(target)).isEmpty();
  }

  @Test
  default void shouldGetToFileWithMaximumLengthTargetName(@TempDir final Path tempDir)
      throws IOException {
    // given
    final var key = uniquePrefix() + "long-target";
    store().put(key, new byte[] {1, 2, 3});
    final var target = tempDir.resolve("t".repeat(220) + ".bin");

    // when
    final boolean found = store().getToFile(key, target);

    // then
    assertThat(found).isTrue();
    assertThat(Files.readAllBytes(target)).containsExactly(1, 2, 3);
    try (final var siblings = Files.list(tempDir)) {
      assertThat(siblings).containsExactly(target);
    }
  }

  @Test
  default void shouldOverwriteOnDuplicatePut() {
    // given
    final var key = uniquePrefix() + "dup";
    store().put(key, new byte[] {1});

    // when
    store().put(key, new byte[] {1});
    final var afterSamePut = store().get(key);
    store().put(key, new byte[] {2, 3});
    final var afterOverwrite = store().get(key);

    // then
    assertThat(afterSamePut).hasValue(new byte[] {1});
    assertThat(afterOverwrite).hasValue(new byte[] {2, 3});
  }

  @Test
  default void shouldStreamPutFileAndGetToFile(@TempDir final Path tempDir) throws IOException {
    // given
    final var key = uniquePrefix() + "streaming/large.bin";
    final var payload = deterministicBytes(2 * 1024 * 1024 + 137);
    final var source = tempDir.resolve("source.bin");
    Files.write(source, payload);
    final var target = tempDir.resolve("nested/dir/downloaded.bin");

    // when
    store().putFile(key, source);
    final var head = store().head(key).orElseThrow();
    final boolean found = store().getToFile(key, target);

    // then
    assertThat(head.size()).isEqualTo(payload.length);
    assertThat(found).isTrue();
    assertThat(Files.readAllBytes(target)).isEqualTo(payload);

    // when - overwriting an existing target file replaces it cleanly
    final var replacement = new byte[] {9, 8, 7, 6};
    final var secondSource = tempDir.resolve("second.bin");
    Files.write(secondSource, replacement);
    store().putFile(key, secondSource);
    final boolean replaced = store().getToFile(key, target);

    // then
    assertThat(replaced).isTrue();
    assertThat(Files.readAllBytes(target)).isEqualTo(replacement);
  }

  @Test
  default void shouldRoundTripEmptyFileViaPutFile(@TempDir final Path tempDir) throws IOException {
    // given
    final var key = uniquePrefix() + "empty-file";
    final var source = tempDir.resolve("empty.bin");
    Files.write(source, new byte[0]);

    // when
    store().putFile(key, source);

    // then
    assertThat(store().get(key)).hasValue(new byte[0]);
    assertThat(store().head(key)).get().extracting(StoredObject::size).isEqualTo(0L);
  }

  @Test
  default void shouldFailPutFileWhenSourceMissing(@TempDir final Path tempDir) {
    // given
    final var key = uniquePrefix() + "missing-source";
    final var missing = tempDir.resolve("does-not-exist.bin");

    // when / then
    assertThatThrownBy(() -> store().putFile(key, missing))
        .isInstanceOf(UncheckedIOException.class)
        .hasCauseInstanceOf(NoSuchFileException.class);
    assertThat(store().head(key)).isEmpty();
  }

  @Test
  default void shouldStreamFullAndRangedContent() throws IOException {
    // given
    final var key = uniquePrefix() + "stream.bin";
    final var payload = deterministicBytes(2 * 1024 * 1024 + 73);
    store().put(key, payload);
    final int offset = 512 * 1024 + 19;
    final int length = 1024 * 1024 + 31;
    final var expectedSlice = new byte[length];
    System.arraycopy(payload, offset, expectedSlice, 0, length);
    final int tailOffset = payload.length - 17;
    final var expectedTail = new byte[17];
    System.arraycopy(payload, tailOffset, expectedTail, 0, 17);

    // when / then
    try (final var full = store().openStream(key).orElseThrow()) {
      assertThat(full.readAllBytes()).isEqualTo(payload);
    }
    try (final var slice = store().openRange(key, offset, length).orElseThrow()) {
      assertThat(slice.readAllBytes()).isEqualTo(expectedSlice);
    }
    try (final var tail = store().openRange(key, tailOffset, 1024).orElseThrow()) {
      assertThat(tail.readAllBytes()).isEqualTo(expectedTail);
    }
    try (final var past = store().openRange(key, payload.length, 64).orElseThrow()) {
      assertThat(past.readAllBytes()).isEmpty();
    }
  }

  @Test
  default void shouldReturnMetadataFromHead() {
    // given
    final var key = uniquePrefix() + "head";
    final var before = Instant.now().minus(Duration.ofMinutes(5));
    store().put(key, new byte[5]);

    // when
    final var head = store().head(key);

    // then
    assertThat(head).isPresent();
    assertThat(head.get().key()).isEqualTo(key);
    assertThat(head.get().size()).isEqualTo(5);
    assertThat(head.get().lastModified()).isAfter(before).isBefore(Instant.now().plusSeconds(300));
  }

  @Test
  default void shouldReadRanges() {
    // given
    final var key = uniquePrefix() + "range";
    store().put(key, new byte[] {0, 1, 2, 3, 4, 5, 6, 7, 8, 9});

    // when / then
    assertThat(store().getRange(key, 0, 3)).hasValue(new byte[] {0, 1, 2});
    assertThat(store().getRange(key, 4, 2)).hasValue(new byte[] {4, 5});
    assertThat(store().getRange(key, 9, 1)).hasValue(new byte[] {9});
  }

  @Test
  default void shouldClipRangeAtEndOfObject() {
    // given
    final var key = uniquePrefix() + "clip";
    store().put(key, new byte[] {0, 1, 2, 3, 4});

    // when / then
    assertThat(store().getRange(key, 3, 100)).hasValue(new byte[] {3, 4});
    assertThat(store().getRange(key, 0, 5)).hasValue(new byte[] {0, 1, 2, 3, 4});
  }

  @Test
  default void shouldClipMaximumLengthRangeWithoutAllocatingIt() {
    // given
    final var key = uniquePrefix() + "huge-range";
    store().put(key, new byte[] {0, 1, 2});

    // when / then: allocating the requested length up front would exhaust the heap
    assertThat(store().getRange(key, 1, Integer.MAX_VALUE)).hasValue(new byte[] {1, 2});
    assertThat(store().getRange(key, 3, Integer.MAX_VALUE)).hasValue(new byte[0]);
    assertThat(store().getRange(uniquePrefix() + "missing", 0, Integer.MAX_VALUE)).isEmpty();
  }

  @Test
  default void shouldReturnEmptyBytesForRangeStartingAtOrPastEnd() {
    // given
    final var key = uniquePrefix() + "past";
    store().put(key, new byte[] {0, 1, 2});

    // when / then
    assertThat(store().getRange(key, 3, 1)).hasValue(new byte[0]);
    assertThat(store().getRange(key, 50, 1)).hasValue(new byte[0]);
  }

  @Test
  default void shouldAcceptRangeEndingAtLongMaxValue() throws IOException {
    // given
    final var key = uniquePrefix() + "max-range";
    store().put(key, new byte[] {1});

    // when
    final var bytes = store().getRange(key, Long.MAX_VALUE - 10, 10);
    final var stream = store().openRange(key, Long.MAX_VALUE - 10, 10);

    // then
    assertThat(bytes).hasValue(new byte[0]);
    try (final var range = stream.orElseThrow()) {
      assertThat(range.readAllBytes()).isEmpty();
    }
  }

  @Test
  default void shouldRejectInvalidRangeArguments() {
    // when / then
    assertThatThrownBy(() -> store().getRange("k", -1, 1))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> store().getRange("k", 0, 0))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> store().getRange("k", Long.MAX_VALUE, 1))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> store().openRange("k", -1, 1))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> store().openRange("k", 0, 0))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> store().openRange("k", Long.MAX_VALUE - 5, 10))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  default void shouldRejectInvalidListAndPrefixArguments() {
    // when / then
    assertThatThrownBy(() -> store().list("", null, 0))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> store().list("/abs/", null, 10))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> store().list("a/../b/", null, 10))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> store().list("", "", 10)).isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> store().list("", "/abs", 10))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> store().list("", "a/../b", 10))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> store().list("", "a/..", 10))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> store().list("logs/.", null, 10))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> store().deletePrefix("a/../b/"))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> store().deletePrefix("")).isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> store().deletePrefix("no-trailing-slash"))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> store().deletePrefix("a/b"))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  default void shouldRejectInvalidKeys(@TempDir final Path tempDir) {
    // given
    final var target = tempDir.resolve("target.bin");
    final var invalidKeys =
        List.of("", "/abs", "dir/", "a//b", "a/./b", "a/../b", "a\\b", "a\0b", "a/..", "logs/.");

    // when / then
    for (final var invalidKey : invalidKeys) {
      assertThatThrownBy(() -> store().put(invalidKey, new byte[0]))
          .as("put(%s)", invalidKey)
          .isInstanceOf(IllegalArgumentException.class);
      assertThatThrownBy(() -> store().getToFile(invalidKey, target))
          .as("getToFile(%s)", invalidKey)
          .isInstanceOf(IllegalArgumentException.class);
    }
    assertThat(target).doesNotExist();
    assertThatThrownBy(() -> store().awaitReplication(List.of("ok", "../bad")))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  default void shouldListByPrefixInOrder() {
    // given
    final var prefix = uniquePrefix();
    putAll(prefix, "c", "a", "b/2", "b/1", "ab");
    store().put(uniquePrefix() + "other", new byte[0]);

    // when
    final var listed = store().list(prefix, null, 100);

    // then
    assertThat(keys(listed))
        .containsExactly(prefix + "a", prefix + "ab", prefix + "b/1", prefix + "b/2", prefix + "c");
  }

  @Test
  default void shouldListInUtf8ByteOrder() {
    Assumptions.assumeTrue(
        supportsNonAsciiKeys(), "Store environment does not support non-ASCII keys");
    // given: U+E000 sorts before U+10000 in UTF-8, but after its UTF-16 surrogate pair
    final var prefix = uniquePrefix();
    final var bmp = prefix + "\uE000";
    final var supplementary = prefix + "\uD800\uDC00";
    store().put(supplementary, new byte[] {1});
    store().put(bmp, new byte[] {2});

    // when
    final var listed = store().list(prefix, null, 10);
    final var firstPage = store().list(prefix, null, 1);
    final var secondPage = store().list(prefix, firstPage.getLast().key(), 1);
    final var lastPage = store().list(prefix, secondPage.getLast().key(), 1);

    // then
    assertThat(keys(listed)).containsExactly(bmp, supplementary);
    assertThat(keys(firstPage)).containsExactly(bmp);
    assertThat(keys(secondPage)).containsExactly(supplementary);
    assertThat(lastPage).isEmpty();
  }

  @Test
  default void shouldListNothingForUnknownPrefix() {
    // when
    final var listed = store().list(uniquePrefix(), null, 10);

    // then
    assertThat(listed).isEmpty();
  }

  @Test
  default void shouldListPrefixThatIsNotAtSegmentBoundary() {
    // given
    final var prefix = uniquePrefix();
    putAll(prefix, "log-1", "log-2", "logs", "meta");

    // when
    final var listed = store().list(prefix + "log-", null, 10);

    // then
    assertThat(keys(listed)).containsExactly(prefix + "log-1", prefix + "log-2");
  }

  @Test
  default void shouldListStrictlyAfterStartAfter() {
    // given
    final var prefix = uniquePrefix();
    putAll(prefix, "a", "b", "c", "d");

    // when / then
    assertThat(keys(store().list(prefix, prefix + "b", 10)))
        .containsExactly(prefix + "c", prefix + "d");
    assertThat(keys(store().list(prefix, prefix + "bb", 10)))
        .containsExactly(prefix + "c", prefix + "d");
    assertThat(keys(store().list(prefix, prefix + "0", 10)))
        .containsExactly(prefix + "a", prefix + "b", prefix + "c", prefix + "d");
    assertThat(store().list(prefix, prefix + "d", 10)).isEmpty();
  }

  @Test
  default void shouldHonorLimitWithStartAfterEqualToExistingKey() {
    // given
    final var prefix = uniquePrefix();
    putAll(prefix, "a", "b", "c", "d");

    // when / then
    assertThat(keys(store().list(prefix, prefix + "a", 2)))
        .containsExactly(prefix + "b", prefix + "c");
    assertThat(keys(store().list(prefix, prefix + "a", 1))).containsExactly(prefix + "b");
    assertThat(keys(store().list(prefix, prefix + "a", Integer.MAX_VALUE)))
        .containsExactly(prefix + "b", prefix + "c", prefix + "d");
  }

  @Test
  default void shouldListStartAfterOutsidePrefix() {
    // given
    final var prefix = uniquePrefix();
    putAll(prefix, "a", "b");

    // when / then
    assertThat(keys(store().list(prefix, "0", 10))).containsExactly(prefix + "a", prefix + "b");
    assertThat(store().list(prefix, "~~~", 10)).isEmpty();
  }

  @Test
  default void shouldPaginateWithoutGapsOrDuplicates() {
    // given
    final var prefix = uniquePrefix();
    final var expected = new ArrayList<String>();
    for (int i = 0; i < 25; i++) {
      final var key = prefix + "%03d".formatted(i);
      expected.add(key);
      store().put(key, new byte[] {(byte) i});
    }

    // when
    final var collected = new ArrayList<String>();
    String startAfter = null;
    while (true) {
      final var page = store().list(prefix, startAfter, 10);
      assertThat(page).hasSizeLessThanOrEqualTo(10);
      if (page.isEmpty()) {
        break;
      }
      collected.addAll(keys(page));
      assertThat(collected).hasSizeLessThanOrEqualTo(expected.size());
      startAfter = page.getLast().key();
    }

    // then
    assertThat(collected).containsExactlyElementsOf(expected);
  }

  @Test
  default void shouldDeleteObject() {
    // given
    final var prefix = uniquePrefix();
    putAll(prefix, "a", "b");

    // when
    store().delete(prefix + "a");

    // then
    assertThat(store().get(prefix + "a")).isEmpty();
    assertThat(keys(store().list(prefix, null, 10))).containsExactly(prefix + "b");
  }

  @Test
  default void shouldIgnoreDeletingMissingObject() {
    // when / then
    store().delete(uniquePrefix() + "missing");
  }

  @Test
  default void shouldDeleteOnlySelectedKeysAndTolerateRetries() {
    // given
    final var prefix = uniquePrefix();
    putAll(prefix, "a", "b", "c", "d");
    final var selection = List.of(prefix + "a", prefix + "missing", prefix + "c", prefix + "a");

    // when
    store().delete(List.of());
    store().delete(selection);
    store().delete(selection);

    // then
    assertThat(keys(store().list(prefix, null, 10))).containsExactly(prefix + "b", prefix + "d");
  }

  @Test
  default void shouldValidateEntireSelectionBeforeDeleting() {
    // given
    final var key = uniquePrefix() + "keep";
    store().put(key, new byte[0]);

    // when / then
    assertThatThrownBy(() -> store().delete(List.of(key, "../bad")))
        .isInstanceOf(IllegalArgumentException.class);
    assertThat(store().head(key)).isPresent();
  }

  @Test
  default void shouldDeletePrefixOnly() {
    // given
    final var prefix = uniquePrefix();
    putAll(prefix, "x/1", "x/2", "xy", "y/1");

    // when
    store().deletePrefix(prefix + "x/");

    // then
    assertThat(keys(store().list(prefix, null, 10))).containsExactly(prefix + "xy", prefix + "y/1");
  }

  @Test
  default void shouldIgnoreDeletingMissingPrefix() {
    // when / then
    store().deletePrefix(uniquePrefix() + "missing/");
  }

  @Test
  default void shouldDeletePrefixSpanningMultiplePages() throws Exception {
    // given
    final var prefix = uniquePrefix();
    final var futures = new ArrayList<Future<?>>(1100);
    try (final var executor = Executors.newVirtualThreadPerTaskExecutor()) {
      for (int i = 0; i < 1100; i++) {
        final var key = prefix + "%04d".formatted(i);
        futures.add(executor.submit(() -> store().put(key, new byte[] {1})));
      }
      for (final var future : futures) {
        future.get();
      }
    }

    // when
    store().deletePrefix(prefix);

    // then
    assertThat(store().list(prefix, null, 10)).isEmpty();
  }

  @Test
  default void shouldAwaitReplicationForExistingAndEmptyKeys() {
    // given
    final var prefix = uniquePrefix();
    putAll(prefix, "a", "b");

    // when / then
    store().awaitReplication(List.of());
    store().awaitReplication(List.of(prefix + "a", prefix + "b"));
  }
}

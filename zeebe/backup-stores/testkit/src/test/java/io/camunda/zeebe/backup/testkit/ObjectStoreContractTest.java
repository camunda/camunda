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
    final var key = uniquePrefix() + "a/b.bin";
    store().put(key, new byte[] {1, 2, 3});
    assertThat(store().get(key)).hasValue(new byte[] {1, 2, 3});
  }

  @Test
  default void shouldReturnEmptyForMissingObject(@TempDir final Path tempDir) {
    final var key = uniquePrefix() + "missing";
    assertThat(store().get(key)).isEmpty();
    assertThat(store().openStream(key)).isEmpty();
    assertThat(store().getRange(key, 0, 10)).isEmpty();
    assertThat(store().getRange(key, 100, 10)).isEmpty();
    assertThat(store().openRange(key, 0, 10)).isEmpty();
    assertThat(store().openRange(key, 100, 10)).isEmpty();
    assertThat(store().head(key)).isEmpty();

    final var target = tempDir.resolve("nested/missing.bin");
    assertThat(store().getToFile(key, target)).isFalse();
    assertThat(target).doesNotExist();
  }

  @Test
  default void shouldRoundTripEmptyObject(@TempDir final Path tempDir) throws IOException {
    final var key = uniquePrefix() + "empty";
    store().put(key, new byte[0]);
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

    final var target = tempDir.resolve("empty.bin");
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
    final var key = uniquePrefix() + "dup";
    store().put(key, new byte[] {1});
    store().put(key, new byte[] {1});
    assertThat(store().get(key)).hasValue(new byte[] {1});
    store().put(key, new byte[] {2, 3});
    assertThat(store().get(key)).hasValue(new byte[] {2, 3});
  }

  @Test
  default void shouldStreamPutFileAndGetToFile(@TempDir final Path tempDir) throws IOException {
    final var key = uniquePrefix() + "streaming/large.bin";
    final var payload = deterministicBytes(2 * 1024 * 1024 + 137);
    final var source = tempDir.resolve("source.bin");
    Files.write(source, payload);

    store().putFile(key, source);

    final var head = store().head(key).orElseThrow();
    assertThat(head.size()).isEqualTo(payload.length);

    final var target = tempDir.resolve("nested/dir/downloaded.bin");
    assertThat(store().getToFile(key, target)).isTrue();
    assertThat(Files.readAllBytes(target)).isEqualTo(payload);

    // Overwriting an existing target file replaces it cleanly
    final var replacement = new byte[] {9, 8, 7, 6};
    final var secondSource = tempDir.resolve("second.bin");
    Files.write(secondSource, replacement);
    store().putFile(key, secondSource);
    assertThat(store().getToFile(key, target)).isTrue();
    assertThat(Files.readAllBytes(target)).isEqualTo(replacement);
  }

  @Test
  default void shouldRoundTripEmptyFileViaPutFile(@TempDir final Path tempDir) throws IOException {
    final var key = uniquePrefix() + "empty-file";
    final var source = tempDir.resolve("empty.bin");
    Files.write(source, new byte[0]);

    store().putFile(key, source);

    assertThat(store().get(key)).hasValue(new byte[0]);
    assertThat(store().head(key)).get().extracting(StoredObject::size).isEqualTo(0L);
  }

  @Test
  default void shouldFailPutFileWhenSourceMissing(@TempDir final Path tempDir) {
    final var key = uniquePrefix() + "missing-source";
    final var missing = tempDir.resolve("does-not-exist.bin");

    assertThatThrownBy(() -> store().putFile(key, missing))
        .isInstanceOf(UncheckedIOException.class)
        .hasCauseInstanceOf(NoSuchFileException.class);
    assertThat(store().head(key)).isEmpty();
  }

  @Test
  default void shouldStreamFullAndRangedContent() throws IOException {
    final var key = uniquePrefix() + "stream.bin";
    final var payload = deterministicBytes(2 * 1024 * 1024 + 73);
    store().put(key, payload);

    try (final var full = store().openStream(key).orElseThrow()) {
      assertThat(full.readAllBytes()).isEqualTo(payload);
    }

    final int offset = 512 * 1024 + 19;
    final int length = 1024 * 1024 + 31;
    try (final var slice = store().openRange(key, offset, length).orElseThrow()) {
      final var expected = new byte[length];
      System.arraycopy(payload, offset, expected, 0, length);
      assertThat(slice.readAllBytes()).isEqualTo(expected);
    }

    // Streaming range clipped at EOF
    final int tailOffset = payload.length - 17;
    try (final var tail = store().openRange(key, tailOffset, 1024).orElseThrow()) {
      final var expected = new byte[17];
      System.arraycopy(payload, tailOffset, expected, 0, 17);
      assertThat(tail.readAllBytes()).isEqualTo(expected);
    }

    // Streaming range starting at or past EOF returns empty stream
    try (final var past = store().openRange(key, payload.length, 64).orElseThrow()) {
      assertThat(past.readAllBytes()).isEmpty();
    }
  }

  @Test
  default void shouldHeadSizeAndLastModified() {
    final var key = uniquePrefix() + "head";
    final var before = Instant.now().minus(Duration.ofMinutes(5));
    store().put(key, new byte[5]);
    final var head = store().head(key);
    assertThat(head).isPresent();
    assertThat(head.get().key()).isEqualTo(key);
    assertThat(head.get().size()).isEqualTo(5);
    assertThat(head.get().lastModified()).isAfter(before).isBefore(Instant.now().plusSeconds(300));
  }

  @Test
  default void shouldReadRanges() {
    final var key = uniquePrefix() + "range";
    store().put(key, new byte[] {0, 1, 2, 3, 4, 5, 6, 7, 8, 9});
    assertThat(store().getRange(key, 0, 3)).hasValue(new byte[] {0, 1, 2});
    assertThat(store().getRange(key, 4, 2)).hasValue(new byte[] {4, 5});
    assertThat(store().getRange(key, 9, 1)).hasValue(new byte[] {9});
  }

  @Test
  default void shouldClipRangeAtEndOfObject() {
    final var key = uniquePrefix() + "clip";
    store().put(key, new byte[] {0, 1, 2, 3, 4});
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
    final var key = uniquePrefix() + "past";
    store().put(key, new byte[] {0, 1, 2});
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
  default void shouldRejectInvalidArguments(@TempDir final Path tempDir) {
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
    assertThatThrownBy(() -> store().put("", new byte[0]))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> store().put("/abs", new byte[0]))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> store().put("dir/", new byte[0]))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> store().put("a//b", new byte[0]))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> store().put("a/./b", new byte[0]))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> store().put("a/../b", new byte[0]))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> store().put("a\\b", new byte[0]))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> store().put("a\0b", new byte[0]))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> store().put("a/..", new byte[0]))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> store().put("logs/.", new byte[0]))
        .isInstanceOf(IllegalArgumentException.class);
    final var target = tempDir.resolve("target.bin");
    for (final var invalidKey : List.of("", "/a", "a/../b", "a\\b", "a\0b", "a/..")) {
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
    final var prefix = uniquePrefix();
    putAll(prefix, "c", "a", "b/2", "b/1", "ab");
    store().put(uniquePrefix() + "other", new byte[0]);

    final var listed = store().list(prefix, null, 100);

    assertThat(keys(listed))
        .containsExactly(prefix + "a", prefix + "ab", prefix + "b/1", prefix + "b/2", prefix + "c");
  }

  @Test
  default void shouldListInUtf8ByteOrder() {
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
    assertThat(store().list(uniquePrefix(), null, 10)).isEmpty();
  }

  @Test
  default void shouldListPrefixThatIsNotAtSegmentBoundary() {
    final var prefix = uniquePrefix();
    putAll(prefix, "log-1", "log-2", "logs", "meta");
    assertThat(keys(store().list(prefix + "log-", null, 10)))
        .containsExactly(prefix + "log-1", prefix + "log-2");
  }

  @Test
  default void shouldListStrictlyAfterStartAfter() {
    final var prefix = uniquePrefix();
    putAll(prefix, "a", "b", "c", "d");

    // startAfter equal to an existing key excludes it
    assertThat(keys(store().list(prefix, prefix + "b", 10)))
        .containsExactly(prefix + "c", prefix + "d");
    // startAfter between keys
    assertThat(keys(store().list(prefix, prefix + "bb", 10)))
        .containsExactly(prefix + "c", prefix + "d");
    // startAfter before the first key and at the last key
    assertThat(keys(store().list(prefix, prefix + "0", 10)))
        .containsExactly(prefix + "a", prefix + "b", prefix + "c", prefix + "d");
    assertThat(store().list(prefix, prefix + "d", 10)).isEmpty();
  }

  @Test
  default void shouldHonorLimitWithStartAfterEqualToExistingKey() {
    final var prefix = uniquePrefix();
    putAll(prefix, "a", "b", "c", "d");
    assertThat(keys(store().list(prefix, prefix + "a", 2)))
        .containsExactly(prefix + "b", prefix + "c");
    assertThat(keys(store().list(prefix, prefix + "a", 1))).containsExactly(prefix + "b");
    assertThat(keys(store().list(prefix, prefix + "a", Integer.MAX_VALUE)))
        .containsExactly(prefix + "b", prefix + "c", prefix + "d");
  }

  @Test
  default void shouldListStartAfterOutsidePrefix() {
    final var prefix = uniquePrefix();
    putAll(prefix, "a", "b");
    // startAfter sorting before the prefix has no effect; after the prefix yields nothing
    assertThat(keys(store().list(prefix, "0", 10))).containsExactly(prefix + "a", prefix + "b");
    assertThat(store().list(prefix, "~~~", 10)).isEmpty();
  }

  @Test
  default void shouldPaginateWithoutGapsOrDuplicates() {
    final var prefix = uniquePrefix();
    final var expected = new ArrayList<String>();
    for (int i = 0; i < 25; i++) {
      final var key = prefix + "%03d".formatted(i);
      expected.add(key);
      store().put(key, new byte[] {(byte) i});
    }

    final var collected = new ArrayList<String>();
    String startAfter = null;
    while (true) {
      final var page = store().list(prefix, startAfter, 10);
      assertThat(page).hasSizeLessThanOrEqualTo(10);
      if (page.isEmpty()) {
        break;
      }
      collected.addAll(keys(page));
      // an inclusive cursor would return the last key forever; fail instead of looping
      assertThat(collected).hasSizeLessThanOrEqualTo(expected.size());
      startAfter = page.getLast().key();
    }

    assertThat(collected).containsExactlyElementsOf(expected);
  }

  @Test
  default void shouldDeleteObject() {
    final var prefix = uniquePrefix();
    putAll(prefix, "a", "b");
    store().delete(prefix + "a");
    assertThat(store().get(prefix + "a")).isEmpty();
    assertThat(keys(store().list(prefix, null, 10))).containsExactly(prefix + "b");
  }

  @Test
  default void shouldIgnoreDeletingMissingObject() {
    store().delete(uniquePrefix() + "missing");
  }

  @Test
  default void shouldDeletePrefixOnly() {
    final var prefix = uniquePrefix();
    putAll(prefix, "x/1", "x/2", "xy", "y/1");
    store().deletePrefix(prefix + "x/");
    assertThat(keys(store().list(prefix, null, 10))).containsExactly(prefix + "xy", prefix + "y/1");
  }

  @Test
  default void shouldIgnoreDeletingMissingPrefix() {
    store().deletePrefix(uniquePrefix() + "missing/");
  }

  @Test
  default void shouldDeletePrefixSpanningMultiplePages() throws Exception {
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

    store().deletePrefix(prefix);

    assertThat(store().list(prefix, null, 10)).isEmpty();
  }

  @Test
  default void shouldAwaitReplicationForExistingAndEmptyKeys() {
    final var prefix = uniquePrefix();
    putAll(prefix, "a", "b");
    store().awaitReplication(List.of());
    store().awaitReplication(List.of(prefix + "a", prefix + "b"));
  }
}

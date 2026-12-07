/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.backup.upload;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.camunda.zeebe.backup.api.InMemoryObjectStore;
import io.camunda.zeebe.backup.api.ObjectStore;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

final class StagingBufferTest {

  @Test
  void shouldUploadInMemoryBufferViaPutBelowThreshold(@TempDir final Path scratchDir)
      throws IOException {
    // given
    final var store = new InMemoryObjectStore();
    final var usedPutStagedFile = new AtomicBoolean(false);
    final var spyStore = trackingPutStagedFile(store, usedPutStagedFile);
    final byte[] payload = "small-segment".getBytes();

    // when
    try (final var buffer = new StagingBuffer(scratchDir, 1024)) {
      buffer.write(payload);
      assertThat(buffer.isSpilledToFile()).isFalse();
      assertThat(buffer.size()).isEqualTo(payload.length);
      buffer.uploadTo(spyStore, "k/small.seg");
    }

    // then
    assertThat(usedPutStagedFile.get()).isFalse();
    assertThat(store.get("k/small.seg")).contains(payload);
    try (final var files = Files.list(scratchDir)) {
      assertThat(files).isEmpty();
    }
  }

  @Test
  void shouldSpillAboveThresholdUploadViaPutStagedFileAndDeleteScratch(
      @TempDir final Path scratchDir) throws IOException {
    // given
    final var store = new InMemoryObjectStore();
    final var usedPutStagedFile = new AtomicBoolean(false);
    final var spyStore = trackingPutStagedFile(store, usedPutStagedFile);
    final byte[] part1 = new byte[64];
    final byte[] part2 = new byte[128];
    for (int i = 0; i < part1.length; i++) {
      part1[i] = (byte) (i + 1);
    }
    for (int i = 0; i < part2.length; i++) {
      part2[i] = (byte) (100 + i);
    }

    // when
    try (final var buffer = new StagingBuffer(scratchDir, 100)) {
      buffer.write(part1);
      assertThat(buffer.isSpilledToFile()).isFalse();
      buffer.write(part2);
      assertThat(buffer.isSpilledToFile()).isTrue();
      buffer.write(42);
      assertThat(buffer.size()).isEqualTo(part1.length + part2.length + 1);
      buffer.flush();
      buffer.uploadTo(spyStore, "k/big.seg");
    }

    // then
    assertThat(usedPutStagedFile.get()).isTrue();
    final byte[] stored = store.get("k/big.seg").orElseThrow();
    assertThat(stored).hasSize(part1.length + part2.length + 1);
    assertThat(stored[0]).isEqualTo(part1[0]);
    assertThat(stored[part1.length]).isEqualTo(part2[0]);
    assertThat(stored[stored.length - 1]).isEqualTo((byte) 42);
    try (final var files = Files.list(scratchDir)) {
      assertThat(files).isEmpty();
    }
  }

  @Test
  void shouldSpillOnSingleByteWriteCrossingThreshold(@TempDir final Path scratchDir)
      throws IOException {
    // given
    final var store = new InMemoryObjectStore();

    // when
    try (final var buffer = new StagingBuffer(scratchDir, 2)) {
      buffer.write(10);
      buffer.write(20);
      assertThat(buffer.isSpilledToFile()).isFalse();
      buffer.write(30);
      assertThat(buffer.isSpilledToFile()).isTrue();
      assertThat(buffer.size()).isEqualTo(3);
      buffer.uploadTo(store, "k/three");
    }

    // then
    assertThat(store.get("k/three")).contains(new byte[] {10, 20, 30});
  }

  @Test
  void shouldDeleteScratchFileWhenSpilledBufferIsClosedWithoutUploading(
      @TempDir final Path scratchDir) throws IOException {
    // given / when
    try (final var abandoned = new StagingBuffer(scratchDir, 1)) {
      abandoned.write(1);
      abandoned.write(2);
      assertThat(abandoned.isSpilledToFile()).isTrue();
    }

    // then
    try (final var files = Files.list(scratchDir)) {
      assertThat(files).isEmpty();
    }
  }

  @Test
  void shouldRejectWritesAndUploadAfterClose(@TempDir final Path scratchDir) {
    // given
    final var buffer = new StagingBuffer(scratchDir, 64);
    buffer.close();

    // when / then
    assertThatThrownBy(() -> buffer.write(1)).isInstanceOf(IOException.class);
    assertThatThrownBy(() -> buffer.write(new byte[] {1}, 0, 1)).isInstanceOf(IOException.class);
    assertThatThrownBy(() -> buffer.uploadTo(new InMemoryObjectStore(), "k"))
        .isInstanceOf(IOException.class);
  }

  @Test
  void shouldRejectNegativeSpillThreshold(@TempDir final Path scratchDir) {
    // given / when / then
    assertThatThrownBy(() -> new StagingBuffer(scratchDir, -1))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void shouldCloseStreamAndDeleteTempFileWhenSpillWriteFails(@TempDir final Path scratchDir)
      throws IOException {
    // given
    final var streamClosed = new AtomicBoolean(false);

    // when
    try (final var buffer =
        new StagingBuffer(
            scratchDir,
            4,
            tempFile ->
                new OutputStream() {
                  @Override
                  public void write(final int b) throws IOException {
                    throw new IOException("simulated ENOSPC");
                  }

                  @Override
                  public void write(final byte[] b, final int off, final int len)
                      throws IOException {
                    throw new IOException("simulated ENOSPC");
                  }

                  @Override
                  public void close() {
                    streamClosed.set(true);
                  }
                })) {
      buffer.write(new byte[] {1, 2, 3, 4});
      assertThatThrownBy(() -> buffer.write(5))
          .isInstanceOf(IOException.class)
          .hasMessageContaining("simulated ENOSPC");
    }

    // then
    assertThat(streamClosed.get()).isTrue();
    try (final var files = Files.list(scratchDir)) {
      assertThat(files).isEmpty();
    }
  }

  private static ObjectStore trackingPutStagedFile(
      final InMemoryObjectStore delegate, final AtomicBoolean usedPutStagedFile) {
    return new ObjectStore() {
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
        usedPutStagedFile.set(true);
        delegate.putStagedFile(key, file);
      }

      @Override
      public java.util.Optional<byte[]> get(final String key) {
        return delegate.get(key);
      }

      @Override
      public java.util.Optional<java.io.InputStream> openStream(final String key) {
        return delegate.openStream(key);
      }

      @Override
      public java.util.Optional<byte[]> getRange(
          final String key, final long offset, final int length) {
        return delegate.getRange(key, offset, length);
      }

      @Override
      public java.util.Optional<java.io.InputStream> openRange(
          final String key, final long offset, final long length) {
        return delegate.openRange(key, offset, length);
      }

      @Override
      public java.util.Optional<io.camunda.zeebe.backup.api.StoredObject> head(final String key) {
        return delegate.head(key);
      }

      @Override
      public java.util.List<io.camunda.zeebe.backup.api.StoredObject> list(
          final String prefix, final String startAfter, final int limit) {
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
    };
  }
}

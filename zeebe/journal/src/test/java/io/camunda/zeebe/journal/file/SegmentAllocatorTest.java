/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.journal.file;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.spy;

import io.camunda.zeebe.journal.JournalException.SyncFailed;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

final class SegmentAllocatorTest {

  @Test
  void shouldFailWithSyncFailedWhenFillingFailsToSync(final @TempDir Path tmpDir)
      throws IOException {
    // given - the kernel reports an I/O error when forcing the zeroes to disk, after which their
    // pages are marked clean, so the journal must not continue as if they were on disk
    final var ioError = new IOException("Input/output error");
    final var allocator = SegmentAllocator.fill();

    // when
    final Throwable failure;
    try (final var file = new RandomAccessFile(tmpDir.resolve("segment").toFile(), "rw");
        final var channel = spy(file.getChannel())) {
      doThrow(ioError).when(channel).force(true);
      failure = catchThrowable(() -> allocator.allocate(channel, file.getFD(), 4096));
    }

    // then
    assertThat(failure).isInstanceOf(SyncFailed.class).hasCause(ioError);
  }
}

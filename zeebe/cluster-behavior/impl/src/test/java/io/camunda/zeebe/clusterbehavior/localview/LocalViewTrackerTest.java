/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.clusterbehavior.localview;

import static org.assertj.core.api.Assertions.assertThat;

import io.camunda.zeebe.clusterbehavior.ClusterBehavior;
import io.camunda.zeebe.util.SemanticVersion;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

final class LocalViewTrackerTest {

  private static final SemanticVersion VERSION = new SemanticVersion(8, 12, 3, null, null);
  private static final ClusterBehavior SUPPORTED = ClusterBehavior.ofOrdinals(VERSION, 0, 1, 2);

  @TempDir private Path directory;

  @Test
  void shouldReturnTheSupportedSetItWasGiven() {
    // given
    final var tracker = new LocalViewTracker(SUPPORTED, new LocalViewFile(directory));

    // when
    final var supported = tracker.supported();

    // then
    assertThat(supported).isSameAs(SUPPORTED);
  }

  @Test
  void shouldStartWithTheViewInTheFile() throws IOException {
    // given ordinals this binary does not support
    new LocalViewFile(directory).write(ClusterBehavior.ofOrdinals(VERSION, 0, 64, 1000));

    // when
    final var tracker = new LocalViewTracker(SUPPORTED, new LocalViewFile(directory));

    // then
    final var enabled = tracker.enabled();
    assertThat(enabled).isEqualTo(ClusterBehavior.ofOrdinals(VERSION, 0, 64, 1000));
  }

  @Test
  void shouldStartWithAnEmptyViewWhenThereIsNoFile() {
    // when
    final var tracker = new LocalViewTracker(SUPPORTED, new LocalViewFile(directory));

    // then
    final var enabled = tracker.enabled();
    assertThat(enabled).isEqualTo(ClusterBehavior.empty());
    assertThat(directory).isEmptyDirectory();
  }

  @Test
  void shouldNotWriteTheEmptyViewOverAnUnreadableFile() throws IOException {
    // given a file that a newer binary could still read, or that an operator could repair
    final var file = directory.resolve(LocalViewFile.FILE_NAME);
    final var content = "not a view".getBytes(StandardCharsets.UTF_8);
    Files.write(file, content);

    // when
    final var tracker = new LocalViewTracker(SUPPORTED, new LocalViewFile(directory));

    // then
    assertThat(tracker.enabled()).isEqualTo(ClusterBehavior.empty());
    assertThat(file).hasBinaryContent(content);
  }

  @Test
  void shouldNotCallAListenerWhenItIsAdded() throws IOException {
    // given
    new LocalViewFile(directory).write(ClusterBehavior.ofOrdinals(VERSION, 0));
    final var tracker = new LocalViewTracker(SUPPORTED, new LocalViewFile(directory));
    final var calls = new AtomicInteger();

    // when
    tracker.addListener(enabled -> calls.incrementAndGet());

    // then
    assertThat(calls).hasValue(0);
  }
}

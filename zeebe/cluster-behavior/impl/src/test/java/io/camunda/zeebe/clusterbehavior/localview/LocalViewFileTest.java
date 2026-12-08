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
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

final class LocalViewFileTest {

  private static final SemanticVersion VERSION = new SemanticVersion(8, 12, 3, null, null);

  @TempDir private Path directory;

  @Test
  void shouldReadTheViewAfterARestart() throws IOException {
    // given ordinals this binary does not know, including words past the first one
    final var view = ClusterBehavior.ofOrdinals(VERSION, 0, 63, 64, 1000);
    new LocalViewFile(directory).write(view);

    // when
    final var read = new LocalViewFile(directory).read();

    // then
    assertThat(read).isEqualTo(ClusterBehavior.ofOrdinals(VERSION, 0, 63, 64, 1000));
    assertThat(read.behaviorVersion()).isEqualTo(VERSION);
  }

  @Test
  void shouldReadAnEmptyViewWhenThereIsNoFile() {
    // when
    final var read = new LocalViewFile(directory).read();

    // then
    assertThat(read).isEqualTo(ClusterBehavior.empty());
    assertThat(read.behaviorVersion()).isEqualTo(ClusterBehavior.UNKNOWN_VERSION);
  }

  @Test
  void shouldReadTheLastViewWritten() throws IOException {
    // given
    final var file = new LocalViewFile(directory);
    final var newerVersion = new SemanticVersion(8, 13, 0, null, null);
    file.write(ClusterBehavior.ofOrdinals(VERSION, 0, 1, 2, 3, 4, 5, 6, 7, 8, 9));

    // when
    file.write(ClusterBehavior.ofOrdinals(newerVersion, 1));

    // then
    final var read = file.read();
    assertThat(read).isEqualTo(ClusterBehavior.ofOrdinals(newerVersion, 1));
    assertThat(read.behaviorVersion()).isEqualTo(newerVersion);
  }
}

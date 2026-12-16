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
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.HexFormat;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvFileSource;

/**
 * Guards that a {@link LocalViewFile} written by older and newer binaries stays readable.
 *
 * <p>{@code golden/8.11.csv} holds the files that 8.11 writes, as hex. The golden file of the
 * encoding module guards the body in more cases, so this one keeps a few rows to guard the header
 * around it. Every row holds a view that is not empty: a file that cannot be read also reads as the
 * empty view, so an empty one would not fail the read test.
 *
 * <p>Once 8.11.0 is released, never edit the file: later binaries must read these files. When the
 * bytes that a binary writes change, add a file with the bytes of the new binary, and check writing
 * against the newest file only. Until then, a change of the format changes the file.
 */
final class LocalViewFileCompatibilityTest {

  private static final String GOLDEN_FILE = "/golden/8.11.csv";
  // the name is part of the format too: renaming the file would lose the view on update
  private static final String FILE_NAME = ".cluster-behavior.meta";

  @TempDir private Path directory;

  @ParameterizedTest(name = "{0}")
  @CsvFileSource(resources = GOLDEN_FILE, numLinesToSkip = 1)
  void shouldReadTheGoldenFile(
      final String description, final String version, final String ordinals, final String bytes)
      throws IOException {
    // given
    final var expected = expected(version, ordinals);
    Files.write(directory.resolve(FILE_NAME), HexFormat.of().parseHex(bytes));

    // when
    final var read = new LocalViewFile(directory).read();

    // then
    assertThat(read).isEqualTo(expected);
    assertThat(read.behaviorVersion()).isEqualTo(expected.behaviorVersion());
  }

  @ParameterizedTest(name = "{0}")
  @CsvFileSource(resources = GOLDEN_FILE, numLinesToSkip = 1)
  void shouldWriteTheGoldenFile(
      final String description, final String version, final String ordinals, final String bytes)
      throws IOException {
    // given
    final var view = expected(version, ordinals);

    // when
    new LocalViewFile(directory).write(view);

    // then
    final var written = Files.readAllBytes(directory.resolve(FILE_NAME));
    assertThat(HexFormat.of().formatHex(written)).isEqualTo(bytes);
  }

  private static ClusterBehavior expected(final String version, final String ordinals) {
    final var parsed = Arrays.stream(ordinals.split(" ")).mapToInt(Integer::parseInt).toArray();
    return ClusterBehavior.ofOrdinals(SemanticVersion.parse(version).orElseThrow(), parsed);
  }
}

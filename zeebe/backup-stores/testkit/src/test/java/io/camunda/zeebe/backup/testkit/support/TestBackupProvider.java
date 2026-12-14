/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.backup.testkit.support;

import static org.junit.jupiter.api.Named.named;
import static org.junit.jupiter.params.provider.Arguments.arguments;

import io.camunda.zeebe.backup.api.Backup;
import io.camunda.zeebe.backup.common.BackupDescriptorImpl;
import io.camunda.zeebe.backup.common.BackupIdentifierImpl;
import io.camunda.zeebe.backup.common.BackupImpl;
import io.camunda.zeebe.backup.common.NamedFileSetImpl;
import io.camunda.zeebe.protocol.record.value.management.CheckpointType;
import io.camunda.zeebe.util.FileUtil;
import io.camunda.zeebe.util.VersionUtil;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.UUID;
import java.util.stream.Stream;
import org.apache.commons.lang3.RandomUtils;
import org.junit.jupiter.params.provider.Arguments;

public class TestBackupProvider {

  private static final Path TEMP_DIR;

  static {
    try {
      TEMP_DIR = Files.createTempDirectory(TestBackupProvider.class.getSimpleName());
      Runtime.getRuntime()
          .addShutdownHook(
              new Thread(
                  () -> {
                    try {
                      FileUtil.deleteFolderIfExists(TEMP_DIR);
                    } catch (final IOException e) {
                      System.err.println("Failed to delete temp dir: " + TEMP_DIR);
                    }
                  }));
    } catch (final IOException e) {
      throw new RuntimeException(e);
    }
  }

  public static Stream<? extends Arguments> provideArguments() throws Exception {
    return Stream.of(
        arguments(named("stub", simpleBackup())),
        arguments(
            named(
                "stub zone aware",
                simpleBackupWithId(new BackupIdentifierImpl(1, "zone-a", 2, 3)))),
        arguments(named("stub without snapshot", backupWithoutSnapshot())),
        arguments(named("stub manifest only", manifestOnlyBackup())));
  }

  public static Backup manifestOnlyBackup() {
    return manifestOnlyBackup(VersionUtil.getVersion());
  }

  public static Backup manifestOnlyBackup(final String version) {
    return new BackupImpl(
        new BackupIdentifierImpl(1, 2, 3),
        new BackupDescriptorImpl(
            Optional.of("test-snapshot-id"),
            OptionalLong.of(1L),
            4L,
            5,
            version,
            Instant.now().truncatedTo(ChronoUnit.MILLIS),
            CheckpointType.SCHEDULED_BACKUP,
            Optional.of(UUID.fromString("11111111-2222-3333-4444-555555555555")),
            Optional.of("test-cluster"),
            Optional.of("default")),
        new NamedFileSetImpl(Map.of()),
        new NamedFileSetImpl(Map.of()));
  }

  public static Backup backupWithoutSnapshot() throws IOException {
    return backupWithoutSnapshot(VersionUtil.getVersion());
  }

  public static Backup backupWithoutSnapshot(final String version) throws IOException {
    final var backupDir = Files.createTempDirectory(TEMP_DIR, "backup");
    Files.createDirectory(backupDir.resolve("segments/"));
    final var seg1 = Files.createFile(backupDir.resolve("segments/segment-file-1"));
    final var seg2 = Files.createFile(backupDir.resolve("segments/segment-file-2"));
    Files.write(seg1, RandomUtils.nextBytes(1024));
    Files.write(seg2, RandomUtils.nextBytes(1024));

    return new BackupImpl(
        new BackupIdentifierImpl(1, 2, 3),
        new BackupDescriptorImpl(
            4,
            5,
            version,
            Instant.now().truncatedTo(ChronoUnit.MILLIS),
            CheckpointType.MANUAL_BACKUP),
        new NamedFileSetImpl(Map.of()),
        new NamedFileSetImpl(Map.of("segment-file-1", seg1, "segment-file-2", seg2)));
  }

  public static Backup simpleBackup() throws IOException {
    return simpleBackupWithId(new BackupIdentifierImpl(1, 2, 3));
  }

  public static Backup simpleBackup(final String version) throws IOException {
    return simpleBackupWithId(new BackupIdentifierImpl(1, 2, 3), version);
  }

  public static Backup simpleBackupWithId(final BackupIdentifierImpl id) throws IOException {
    return simpleBackupWithId(id, VersionUtil.getVersion());
  }

  public static Backup simpleBackupWithId(final BackupIdentifierImpl id, final String version)
      throws IOException {
    final var backupDir = Files.createTempDirectory(TEMP_DIR, "backup");
    Files.createDirectory(backupDir.resolve("segments/"));
    final var seg1 = Files.createFile(backupDir.resolve("segments/segment-file-1"));
    final var seg2 = Files.createFile(backupDir.resolve("segments/segment-file-2"));
    Files.write(seg1, RandomUtils.nextBytes(1024));
    Files.write(seg2, RandomUtils.nextBytes(1024));

    Files.createDirectory(backupDir.resolve("snapshot/"));
    final var s1 = Files.createFile(backupDir.resolve("snapshot/snapshot-file-1"));
    final var s2 = Files.createFile(backupDir.resolve("snapshot/snapshot-file-2"));
    Files.write(s1, RandomUtils.nextBytes(1024));
    Files.write(s2, RandomUtils.nextBytes(1024));

    return new BackupImpl(
        id,
        new BackupDescriptorImpl(
            "test-snapshot-id",
            4,
            5,
            version,
            Instant.now().truncatedTo(ChronoUnit.MILLIS),
            CheckpointType.MANUAL_BACKUP),
        new NamedFileSetImpl(Map.of("snapshot-file-1", s1, "snapshot-file-2", s2)),
        new NamedFileSetImpl(Map.of("segment-file-1", seg1, "segment-file-2", seg2)));
  }

  public static Backup minimalBackupWithId(final BackupIdentifierImpl id) throws IOException {
    return minimalBackupWithId(id, VersionUtil.getVersion());
  }

  public static Backup minimalBackupWithId(final BackupIdentifierImpl id, final String version)
      throws IOException {
    final var backupDir = Files.createTempDirectory(TEMP_DIR, "backup");
    Files.createDirectory(backupDir.resolve("segments/"));
    final var seg1 = Files.createFile(backupDir.resolve("segments/segment-file-1"));
    Files.write(seg1, RandomUtils.nextBytes(1));

    return new BackupImpl(
        id,
        new BackupDescriptorImpl(
            4,
            5,
            version,
            Instant.now().truncatedTo(ChronoUnit.MILLIS),
            CheckpointType.MANUAL_BACKUP),
        new NamedFileSetImpl(Map.of()),
        new NamedFileSetImpl(Map.of("segment-file-1", seg1)));
  }
}

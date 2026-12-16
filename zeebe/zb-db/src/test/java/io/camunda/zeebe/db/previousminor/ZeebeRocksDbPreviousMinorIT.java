/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.db.previousminor;

import static java.util.stream.Collectors.joining;
import static org.assertj.core.api.Assertions.assertThat;

import io.camunda.zeebe.db.AccessMetricsConfiguration;
import io.camunda.zeebe.db.AccessMetricsConfiguration.Kind;
import io.camunda.zeebe.db.ConsistencyChecksSettings;
import io.camunda.zeebe.db.TransactionContext;
import io.camunda.zeebe.db.ZeebeDb;
import io.camunda.zeebe.db.impl.DbBytes;
import io.camunda.zeebe.db.impl.DbLong;
import io.camunda.zeebe.db.impl.rocksdb.RocksDbConfiguration;
import io.camunda.zeebe.db.impl.rocksdb.ZeebeRocksDbFactory;
import io.camunda.zeebe.db.impl.rocksdb.transaction.ZeebeTransactionDb;
import io.camunda.zeebe.protocol.ZbColumnFamilies;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import javax.xml.parsers.DocumentBuilderFactory;
import javax.xml.xpath.XPathFactory;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.rocksdb.LiveFileMetaData;
import org.rocksdb.Options;
import org.rocksdb.RocksDB;
import org.rocksdb.RocksDBException;
import org.w3c.dom.Document;

/**
 * Checks that the previous minor's released zeebe-db, on its own RocksDB binding, can use what the
 * current code writes. It runs {@code PreviousMinorReader} in a child JVM, so a native crash in the
 * old RocksDB fails this test instead of the test JVM.
 *
 * <p>It is excluded from the standard Maven and Gradle builds, because resolving the previous minor
 * costs too much for every build. CI runs it in the Zeebe Engine Modules IT shard. It needs three
 * system properties and fails, never skips, without them.
 *
 * <p>To run it locally, use {@code zeebe/zb-db/src/previous-minor/check.sh}. It resolves the
 * previous minor, builds {@code zeebe-db}, sets the properties and runs only this class. To run it
 * from the IDE, set the three properties yourself after one run of the script, so the files they
 * name exist under {@code zeebe/zb-db/target/previous-minor}.
 *
 * <p>The properties are:
 *
 * <ul>
 *   <li>{@code previous.minor.classpath.file}: a file with the runtime classpath of {@code
 *       io.camunda:zeebe-db:${backwards.compat.version}}, resolved with that release's own
 *       dependency versions
 *   <li>{@code previous.minor.db-pom}: the downloaded {@code
 *       zeebe-db-${backwards.compat.version}.pom}, which declares the rocksdbjni version that
 *       release uses
 *   <li>{@code previous.minor.reader-source}: the path of {@code PreviousMinorReader.java}
 * </ul>
 */
final class ZeebeRocksDbPreviousMinorIT {

  private static final String DB_POM_PROPERTY = "previous.minor.db-pom";

  private static final long SEED = 68942L;
  private static final int TRANSACTION_SIZE = 10_000;
  private static final List<ZbColumnFamilies> FAMILIES =
      List.of(
          ZbColumnFamilies.KEY,
          ZbColumnFamilies.ELEMENT_INSTANCE_PARENT_CHILD,
          ZbColumnFamilies.VARIABLES,
          ZbColumnFamilies.JOBS);

  @TempDir private Path tempDir;

  @Test
  void shouldRunPreviousMinorReleaseOnItsOwnRocksDbBinding() throws Exception {
    // given
    final var reader = new PreviousMinorReaderProcess(tempDir);
    final Path dbPom = PreviousMinorReaderProcess.existingFileFromProperty(DB_POM_PROPERTY);
    final Document pom =
        DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(dbPom.toFile());
    final String previousVersion = pomValue(pom, "/project/version");
    final String expectedRocksDbJniVersion =
        pomValue(pom, "/project/dependencies/dependency[artifactId='rocksdbjni']/version");
    assertThat(expectedRocksDbJniVersion)
        .as("rocksdbjni dependency version in %s must be a literal version", dbPom)
        .matches("\\d+\\.\\d+\\.\\d+(\\.\\d+)?");

    // when
    final Properties reported = reader.run("binding");

    // then
    assertThat(fileName(reported.getProperty("rocksdbjni.location")))
        .as("rocksdbjni the child loaded")
        .isEqualTo("rocksdbjni-" + expectedRocksDbJniVersion + ".jar");
    assertThat(reported.getProperty("rocksdb.version"))
        .as("RocksDB.rocksdbVersion()")
        .isEqualTo(String.join(".", List.of(expectedRocksDbJniVersion.split("\\.")).subList(0, 3)));
    assertThat(reported.getProperty("rocksdbjni.classpath.count"))
        .as("rocksdbjni jars on the child classpath")
        .isEqualTo("1");
    assertThat(fileName(reported.getProperty("factory.location")))
        .as("jar the ZeebeRocksDbFactory was loaded from")
        .isEqualTo("zeebe-db-" + previousVersion + ".jar");
  }

  @Test
  void shouldRecoverReadAndExtendFilesWrittenByCurrentFactory() throws Exception {
    // given
    final var reader = new PreviousMinorReaderProcess(tempDir);
    final var factory =
        new ZeebeRocksDbFactory<ZbColumnFamilies>(
            new RocksDbConfiguration(),
            new ConsistencyChecksSettings(),
            new AccessMetricsConfiguration(Kind.NONE),
            SimpleMeterRegistry::new);
    final Path dbDir = Files.createDirectory(tempDir.resolve("db"));
    final Path snapshotDir = tempDir.resolve("snapshot");
    try (final ZeebeTransactionDb<ZbColumnFamilies> db = factory.createDb(dbDir.toFile())) {
      write(db, 0, 250_000, 100);
      db.flush();
      db.compactAll();
      write(db, 250_000, 270_000, 100);
      db.flush();
      db.createSnapshot(snapshotDir.toFile());
    }
    assertLayoutAndCompression(snapshotDir);

    // when
    final Properties reported =
        reader.run(
            "recover-read-and-extend",
            snapshotDir.toString(),
            tempDir.resolve("runtime").toString(),
            String.valueOf(SEED),
            "270000",
            FAMILIES.stream().map(f -> f.name() + "=" + f.getValue()).collect(joining(",")));

    // then
    final String recoveredEntries = String.valueOf(270_000 * FAMILIES.size());
    final String extendedEntries = String.valueOf((270_000 + 2_700) * FAMILIES.size());
    assertThat(reported)
        .containsAllEntriesOf(
            Map.of(
                "scan.entries", recoveredEntries,
                "prefixSeek.entries", recoveredEntries,
                "get.entries", recoveredEntries,
                "checksum.verified", "true",
                "extend.bottomLevelFilesRewritten", "true",
                "extended.scan.entries", extendedEntries,
                "extended.prefixSeek.entries", extendedEntries,
                "extended.get.entries", extendedEntries));
  }

  private static void write(
      final ZeebeDb<ZbColumnFamilies> db,
      final long fromIndex,
      final long toIndexExclusive,
      final int valueSize) {
    final TransactionContext context = db.createContext();
    final DbLong key = new DbLong();
    final DbBytes value = new DbBytes();
    for (final ZbColumnFamilies family : FAMILIES) {
      final var columnFamily = db.createColumnFamily(family, context, key, value);
      for (long from = fromIndex; from < toIndexExclusive; from += TRANSACTION_SIZE) {
        final long start = from;
        final long end = Math.min(from + TRANSACTION_SIZE, toIndexExclusive);
        context.runInTransaction(
            () -> {
              for (long index = start; index < end; index++) {
                key.wrapLong(index);
                value.wrapBytes(
                    PreviousMinorReader.value(SEED, family.getValue(), index, valueSize));
                columnFamily.insert(key, value);
              }
            });
      }
    }
  }

  private static void assertLayoutAndCompression(final Path snapshotDir) throws RocksDBException {
    final TreeMap<Integer, Set<String>> compressionByLevel = new TreeMap<>();
    final TreeMap<Integer, Double> smallestDataToRawRatioByLevel = new TreeMap<>();
    try (final var options = new Options();
        final RocksDB db = RocksDB.openReadOnly(options, snapshotDir.toString())) {
      final var propertiesByFile = db.getPropertiesOfAllTables();
      for (final LiveFileMetaData file : db.getLiveFilesMetaData()) {
        final var properties = propertiesByFile.get(file.path() + file.fileName());
        compressionByLevel
            .computeIfAbsent(file.level(), level -> new TreeSet<>())
            .add(properties.getCompressionName());
        final double dataToRaw =
            (double) properties.getDataSize()
                / (properties.getRawKeySize() + properties.getRawValueSize());
        smallestDataToRawRatioByLevel.merge(file.level(), dataToRaw, Math::min);
      }
    }
    final int bottomLevel = compressionByLevel.lastKey();
    assertThat(bottomLevel).as("bottom level among the live files of the snapshot").isPositive();
    assertThat(compressionByLevel)
        .as("compression names of the files per level in the snapshot")
        .containsEntry(0, Set.of("NoCompression"))
        .containsEntry(bottomLevel, Set.of("LZ4"));
    // The compression name is only the configured codec: RocksDB stores a block uncompressed when
    // LZ4 does not shrink it enough, as with the pseudo-random values.
    assertThat(smallestDataToRawRatioByLevel.get(bottomLevel))
        .as(
            "smallest data size to raw size ratio of a bottom level file, with LZ4 compressed blocks")
        .isLessThan(0.5);
  }

  private static String pomValue(final Document pom, final String xpath) throws Exception {
    final String value = XPathFactory.newInstance().newXPath().evaluate(xpath, pom).strip();
    assertThat(value).as("%s in %s", xpath, pom.getDocumentURI()).isNotBlank();
    return value;
  }

  private static String fileName(final String location) {
    assertThat(location).as("reported location").isNotBlank();
    return location.substring(location.lastIndexOf('/') + 1);
  }
}

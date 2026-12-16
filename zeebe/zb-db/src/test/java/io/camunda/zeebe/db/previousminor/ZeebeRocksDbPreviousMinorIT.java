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
import io.camunda.zeebe.db.impl.DbCompositeKey;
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
      // The overwrites and deletes shadow older versions in the bottom level files. The second
      // overwrite is in a separate file from the first, so the middle version must not show up.
      upsertEvery1000thPlusOne(db, 270_000, SEED + 1, 100);
      db.flush();
      upsertEvery1000thPlusOne(db, 270_000, SEED + 2, 100);
      deleteEvery1000thPlusTwo(db, 270_000);
      writeLargeValues(db, 270_000, 20, 40 * 1024);
      writeCompositeKeys(db, 270_020, 100, 3, SEED + 4, 100);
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
    final long entriesPerFamily = 270_000 - 270 + 20 + 100 * 3;
    final long extendedEntriesPerFamily = entriesPerFamily + 2_700;
    final String recoveredEntries = String.valueOf(entriesPerFamily * FAMILIES.size());
    final String extendedEntries = String.valueOf(extendedEntriesPerFamily * FAMILIES.size());
    final String absentKeys = String.valueOf(270 * FAMILIES.size());
    // A seek to every 97th entry, to each of the 270 deleted keys and to each of the 100 composite
    // prefixes
    final String recoveredSeeks =
        String.valueOf(((entriesPerFamily - 1) / 97 + 1 + 270 + 100) * FAMILIES.size());
    final String extendedSeeks =
        String.valueOf(((extendedEntriesPerFamily - 1) / 97 + 1 + 270 + 100) * FAMILIES.size());
    assertThat(reported)
        .containsAllEntriesOf(
            Map.ofEntries(
                Map.entry("scan.entries", recoveredEntries),
                Map.entry("prefixSeek.entries", recoveredEntries),
                Map.entry("seek.positions", recoveredSeeks),
                Map.entry("get.entries", recoveredEntries),
                Map.entry("get.absentKeys", absentKeys),
                Map.entry("checksum.verified", "true"),
                Map.entry("extend.bottomLevelFilesRewritten", "true"),
                Map.entry("extended.scan.entries", extendedEntries),
                Map.entry("extended.prefixSeek.entries", extendedEntries),
                Map.entry("extended.seek.positions", extendedSeeks),
                Map.entry("extended.get.entries", extendedEntries),
                Map.entry("extended.get.absentKeys", absentKeys)));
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

  private static void upsertEvery1000thPlusOne(
      final ZeebeDb<ZbColumnFamilies> db,
      final long toIndexExclusive,
      final long valueSeed,
      final int valueSize) {
    final TransactionContext context = db.createContext();
    final DbLong key = new DbLong();
    final DbBytes value = new DbBytes();
    for (final ZbColumnFamilies family : FAMILIES) {
      final var columnFamily = db.createColumnFamily(family, context, key, value);
      context.runInTransaction(
          () -> {
            for (long index = 1; index < toIndexExclusive; index += 1000) {
              key.wrapLong(index);
              value.wrapBytes(
                  PreviousMinorReader.value(valueSeed, family.getValue(), index, valueSize));
              columnFamily.upsert(key, value);
            }
          });
    }
  }

  private static void deleteEvery1000thPlusTwo(
      final ZeebeDb<ZbColumnFamilies> db, final long toIndexExclusive) {
    final TransactionContext context = db.createContext();
    final DbLong key = new DbLong();
    final DbBytes value = new DbBytes();
    for (final ZbColumnFamilies family : FAMILIES) {
      final var columnFamily = db.createColumnFamily(family, context, key, value);
      context.runInTransaction(
          () -> {
            for (long index = 2; index < toIndexExclusive; index += 1000) {
              key.wrapLong(index);
              columnFamily.deleteExisting(key);
            }
          });
    }
  }

  private static void writeLargeValues(
      final ZeebeDb<ZbColumnFamilies> db,
      final long fromIndex,
      final int count,
      final int valueSize) {
    final TransactionContext context = db.createContext();
    final DbLong key = new DbLong();
    final DbBytes value = new DbBytes();
    for (final ZbColumnFamilies family : FAMILIES) {
      final var columnFamily = db.createColumnFamily(family, context, key, value);
      context.runInTransaction(
          () -> {
            for (long index = fromIndex; index < fromIndex + count; index++) {
              key.wrapLong(index);
              value.wrapBytes(PreviousMinorReader.value(SEED, family.getValue(), index, valueSize));
              columnFamily.insert(key, value);
            }
          });
    }
  }

  private static void writeCompositeKeys(
      final ZeebeDb<ZbColumnFamilies> db,
      final long firstParent,
      final int parents,
      final int secondPartsPerParent,
      final long valueSeed,
      final int valueSize) {
    final TransactionContext context = db.createContext();
    final DbLong firstKey = new DbLong();
    final DbLong secondKey = new DbLong();
    final var key = new DbCompositeKey<>(firstKey, secondKey);
    final DbBytes value = new DbBytes();
    for (final ZbColumnFamilies family : FAMILIES) {
      final var columnFamily = db.createColumnFamily(family, context, key, value);
      context.runInTransaction(
          () -> {
            for (long parent = 0; parent < parents; parent++) {
              for (long second = 0; second < secondPartsPerParent; second++) {
                firstKey.wrapLong(firstParent + parent);
                secondKey.wrapLong(second);
                value.wrapBytes(
                    PreviousMinorReader.value(
                        valueSeed,
                        family.getValue(),
                        secondPartsPerParent * parent + second,
                        valueSize));
                columnFamily.insert(key, value);
              }
            }
          });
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

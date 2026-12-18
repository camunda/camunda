/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.db.previousminor;

import io.camunda.zeebe.db.AccessMetricsConfiguration;
import io.camunda.zeebe.db.AccessMetricsConfiguration.Kind;
import io.camunda.zeebe.db.ConsistencyChecksSettings;
import io.camunda.zeebe.db.ZeebeDb;
import io.camunda.zeebe.db.impl.rocksdb.RocksDbConfiguration;
import io.camunda.zeebe.db.impl.rocksdb.ZeebeRocksDbFactory;
import io.camunda.zeebe.protocol.ZbColumnFamilies;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.io.File;
import java.net.URISyntaxException;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;
import java.util.Random;
import java.util.Set;
import org.rocksdb.ColumnFamilyDescriptor;
import org.rocksdb.ColumnFamilyHandle;
import org.rocksdb.CompactRangeOptions;
import org.rocksdb.CompactRangeOptions.BottommostLevelCompaction;
import org.rocksdb.ConfigOptions;
import org.rocksdb.DBOptions;
import org.rocksdb.FlushOptions;
import org.rocksdb.LiveFileMetaData;
import org.rocksdb.OptionsUtil;
import org.rocksdb.ReadOptions;
import org.rocksdb.RocksDB;
import org.rocksdb.RocksDBException;
import org.rocksdb.RocksIterator;
import org.rocksdb.WriteOptions;

/**
 * Runs in a child JVM against the previous minor's released zeebe-db and its own RocksDB binding.
 * ZeebeRocksDbPreviousMinorIT launches it as a source file: {@code java -cp <previous minor
 * classpath> PreviousMinorReader.java <command> <args>}. The build also compiles it against the
 * current code, so it may only use public API that exists in both releases.
 *
 * <p>If you changed the public API used here and this file no longer compiles, keep the old shape
 * (an extra constructor or overload, marked deprecated) until the previous minor ships the new one.
 * One source file has to compile against both.
 *
 * <p>Commands report results as {@code key=value} lines on stdout.
 *
 * <p>The expected data is generated from a seed: for each column family prefix (an 8 byte big
 * endian long) the keys are the indexes {@code 0..n-1} as 8 byte big endian longs, and {@link
 * #value} gives the value of an index. The test writes with the same generator.
 *
 * <p>The extend step writes extra keys: for every 100th index, the key of that index followed by
 * one zero byte, with the value for seed + 1000. They sort between existing keys, so they land in
 * the existing files' key ranges.
 *
 * <p>Recovery copies the previous minor's recovery sequence in the broker (read-only open through
 * the factory, checkpoint into a runtime folder, open the runtime folder through the factory). That
 * sequence lives in the broker, not in zeebe-db, so a change to it is not noticed here.
 */
public final class PreviousMinorReader {

  private static final long EXTENSION_EVERY = 100;
  private static final long EXTENSION_SEED_OFFSET = 1_000;
  private static final long LARGE_VALUES = 20;
  private static final long COMPOSITE_PARENTS = 100;
  // A prime, so the seek targets fall at changing positions within the data blocks
  private static final long SEEK_EVERY = 97;

  private PreviousMinorReader() {}

  public static void main(final String[] args) throws Exception {
    final String command = args.length == 0 ? "" : args[0];
    switch (command) {
      case "binding" -> reportBinding();
      case "recover-read-and-extend" -> recoverReadAndExtend(args);
      default -> {
        System.err.println("Unknown command '" + command + "', args: " + Arrays.toString(args));
        System.exit(2);
      }
    }
  }

  /**
   * Arguments: snapshot folder, runtime folder (must not exist), seed, entries per column family,
   * and comma separated {@code NAME=id} pairs with the current code's {@link ZbColumnFamilies} IDs.
   * It reads the recovered copy, then writes to it and reads again.
   */
  private static void recoverReadAndExtend(final String[] args) throws Exception {
    final File snapshotDir = new File(args[1]);
    final File runtimeDir = new File(args[2]);
    final long seed = Long.parseLong(args[3]);
    final long entriesPerFamily = Long.parseLong(args[4]);
    final long[] families =
        Arrays.stream(args[5].split(","))
            .mapToLong(PreviousMinorReader::previousMinorFamilyId)
            .sorted()
            .toArray();

    final var factory =
        new ZeebeRocksDbFactory<ZbColumnFamilies>(
            new RocksDbConfiguration(),
            new ConsistencyChecksSettings(),
            new AccessMetricsConfiguration(Kind.NONE),
            SimpleMeterRegistry::new);

    try (final ZeebeDb<ZbColumnFamilies> snapshotOnlyDb = factory.openSnapshotOnlyDb(snapshotDir)) {
      snapshotOnlyDb.createSnapshot(runtimeDir);
    }
    factory.createDb(runtimeDir).close();

    final var recovered = new ExpectedState(seed, entriesPerFamily, false);
    openRuntimeCopy(
        factory,
        runtimeDir,
        true,
        (db, handle) -> {
          read(db, handle, recovered, families, "");
          db.verifyChecksum();
          System.out.println("checksum.verified=true");
        });

    openRuntimeCopy(
        factory,
        runtimeDir,
        false,
        (db, handle) -> extend(db, handle, seed, entriesPerFamily, families));
    factory.createDb(runtimeDir).close();
    final var extended = new ExpectedState(seed, entriesPerFamily, true);
    openRuntimeCopy(
        factory,
        runtimeDir,
        true,
        (db, handle) -> read(db, handle, extended, families, "extended."));
  }

  /**
   * Opens the runtime copy with plain RocksJava, using the DB and column family options that the
   * old release's {@code createDb} wrote into the OPTIONS file.
   */
  private static void openRuntimeCopy(
      final ZeebeRocksDbFactory<?> factory,
      final File runtimeDir,
      final boolean readOnly,
      final DbAction action)
      throws Exception {
    final List<AutoCloseable> closeables = new ArrayList<>();
    try (final var dbOptions = new DBOptions();
        final var configOptions = new ConfigOptions()) {
      final List<ColumnFamilyDescriptor> descriptors = new ArrayList<>();
      OptionsUtil.loadLatestOptions(
          configOptions, runtimeDir.getAbsolutePath(), dbOptions, descriptors);
      descriptors.forEach(descriptor -> closeables.add(descriptor.getOptions()));
      final var factoryOptions = factory.createColumnFamilyOptions(closeables);
      closeables.add(factoryOptions);
      for (final ColumnFamilyDescriptor descriptor : descriptors) {
        descriptor.getOptions().setTableFormatConfig(factoryOptions.tableFormatConfig());
      }

      final var handles = new ArrayList<ColumnFamilyHandle>();
      final String path = runtimeDir.getAbsolutePath();
      try (final RocksDB db =
          readOnly
              ? RocksDB.openReadOnly(dbOptions, path, descriptors, handles)
              : RocksDB.open(dbOptions, path, descriptors, handles)) {
        action.run(db, handles.getFirst());
      } finally {
        handles.forEach(ColumnFamilyHandle::close);
      }
    } finally {
      for (int i = closeables.size() - 1; i >= 0; i--) {
        closeables.get(i).close();
      }
    }
  }

  private static void read(
      final RocksDB db,
      final ColumnFamilyHandle handle,
      final ExpectedState expected,
      final long[] families,
      final String reportPrefix)
      throws RocksDBException {
    System.out.println(reportPrefix + "scan.entries=" + scan(db, handle, expected, families));
    System.out.println(
        reportPrefix + "prefixSeek.entries=" + prefixSeeks(db, handle, expected, families));
    System.out.println(
        reportPrefix + "seek.positions=" + interiorSeeks(db, handle, expected, families));
    System.out.println(reportPrefix + "get.entries=" + gets(db, handle, expected, families));
    System.out.println(
        reportPrefix + "get.absentKeys=" + getsOfDeletedKeys(db, handle, expected, families));
  }

  /**
   * Writes new keys between the existing ones, flushes, and compacts everything with the bottommost
   * level forced, then requires that the files that were at the bottom level before are gone.
   */
  private static void extend(
      final RocksDB db,
      final ColumnFamilyHandle handle,
      final long seed,
      final long entriesPerFamily,
      final long[] families)
      throws RocksDBException {
    try (final var writeOptions = new WriteOptions().setDisableWAL(true)) {
      for (final long family : families) {
        for (long index = 0; index < entriesPerFamily; index += EXTENSION_EVERY) {
          db.put(
              handle,
              writeOptions,
              extensionKey(family, index),
              value(seed + EXTENSION_SEED_OFFSET, family, index, 100));
        }
      }
    }
    try (final var flushOptions = new FlushOptions().setWaitForFlush(true)) {
      db.flush(flushOptions, handle);
    }

    final Set<String> bottomLevelFilesBefore = filesAtBottomLevel(db);
    try (final var compactOptions =
        new CompactRangeOptions()
            .setBottommostLevelCompaction(BottommostLevelCompaction.kForce)
            .setExclusiveManualCompaction(true)) {
      db.compactRange(handle, null, null, compactOptions);
    }

    final Set<String> liveFiles = new HashSet<>();
    db.getLiveFilesMetaData().forEach(file -> liveFiles.add(file.fileName()));
    final Set<String> notRewritten = new HashSet<>(bottomLevelFilesBefore);
    notRewritten.retainAll(liveFiles);
    if (bottomLevelFilesBefore.isEmpty() || !notRewritten.isEmpty()) {
      throw new IllegalStateException(
          "Expected the bottom level files %s to be rewritten, but these are still live: %s"
              .formatted(bottomLevelFilesBefore, notRewritten));
    }
    System.out.println("extend.bottomLevelFilesRewritten=true");
  }

  private static Set<String> filesAtBottomLevel(final RocksDB db) {
    final List<LiveFileMetaData> files = db.getLiveFilesMetaData();
    final int bottomLevel = files.stream().mapToInt(LiveFileMetaData::level).max().orElse(0);
    final Set<String> names = new HashSet<>();
    for (final LiveFileMetaData file : files) {
      if (file.level() == bottomLevel) {
        names.add(file.fileName());
      }
    }
    return names;
  }

  /** A total-order scan over the whole default column family, which holds every Zeebe family. */
  private static long scan(
      final RocksDB db,
      final ColumnFamilyHandle handle,
      final ExpectedState expected,
      final long[] families)
      throws RocksDBException {
    final long[] scanned = {0};
    try (final var readOptions = new ReadOptions().setTotalOrderSeek(true);
        final RocksIterator iterator = db.newIterator(handle, readOptions)) {
      iterator.seekToFirst();
      for (final long family : families) {
        expected.forEachEntry(
            family,
            (key, value) -> {
              expectNext(iterator, key, value);
              scanned[0]++;
            });
      }
      expectEnd(iterator);
    }
    return scanned[0];
  }

  /**
   * Seeks to each column family prefix the way Zeebe does: prefix_same_as_start and no total order
   * seek, so the iterator uses the prefix extractor, the hash index and the prefix Bloom filter,
   * and must stop at the end of the family.
   */
  private static long prefixSeeks(
      final RocksDB db,
      final ColumnFamilyHandle handle,
      final ExpectedState expected,
      final long[] families)
      throws RocksDBException {
    final long[] found = {0};
    try (final var readOptions =
            new ReadOptions().setPrefixSameAsStart(true).setTotalOrderSeek(false);
        final RocksIterator iterator = db.newIterator(handle, readOptions)) {
      for (final long family : families) {
        iterator.seek(ByteBuffer.allocate(Long.BYTES).putLong(family).array());
        expected.forEachEntry(
            family,
            (key, value) -> {
              expectNext(iterator, key, value);
              found[0]++;
            });
        expectEnd(iterator);
      }
    }
    return found[0];
  }

  /**
   * Seeks to keys inside each column family with the same read options as {@link #prefixSeeks},
   * like Zeebe does for a composite key prefix or a start key. Each seek must land on the expected
   * entry, so the previous minor searches its index and data blocks for a key, instead of only
   * stepping through them.
   */
  private static long interiorSeeks(
      final RocksDB db,
      final ColumnFamilyHandle handle,
      final ExpectedState expected,
      final long[] families)
      throws RocksDBException {
    final long[] positions = {0};
    try (final var readOptions =
            new ReadOptions().setPrefixSameAsStart(true).setTotalOrderSeek(false);
        final RocksIterator iterator = db.newIterator(handle, readOptions)) {
      for (final long family : families) {
        expected.forEachSeek(
            family,
            (target, key, value) -> {
              iterator.seek(target);
              expectNext(iterator, key, value);
              positions[0]++;
            });
      }
    }
    return positions[0];
  }

  private static long gets(
      final RocksDB db,
      final ColumnFamilyHandle handle,
      final ExpectedState expected,
      final long[] families)
      throws RocksDBException {
    final long[] found = {0};
    for (final long family : families) {
      expected.forEachEntry(
          family,
          (key, value) -> {
            final byte[] actual = db.get(handle, key);
            if (!Arrays.equals(actual, value)) {
              throw new IllegalStateException(
                  "Unexpected value for key %s: %s"
                      .formatted(
                          HexFormat.of().formatHex(key),
                          actual == null ? "no entry" : "other bytes"));
            }
            found[0]++;
          });
    }
    return found[0];
  }

  private static long getsOfDeletedKeys(
      final RocksDB db,
      final ColumnFamilyHandle handle,
      final ExpectedState expected,
      final long[] families)
      throws RocksDBException {
    long absent = 0;
    for (final long family : families) {
      for (final byte[] key : expected.deletedKeys(family)) {
        if (db.get(handle, key) != null) {
          throw new IllegalStateException(
              "Deleted key %s is still readable".formatted(HexFormat.of().formatHex(key)));
        }
        absent++;
      }
    }
    return absent;
  }

  private static void expectNext(
      final RocksIterator iterator, final byte[] expectedKey, final byte[] expectedValue)
      throws RocksDBException {
    if (!iterator.isValid()) {
      iterator.status();
      throw new IllegalStateException(
          "Iterator ended, expected key " + HexFormat.of().formatHex(expectedKey));
    }
    if (!Arrays.equals(iterator.key(), expectedKey)) {
      throw new IllegalStateException(
          "Expected key %s but found %s"
              .formatted(
                  HexFormat.of().formatHex(expectedKey), HexFormat.of().formatHex(iterator.key())));
    }
    if (!Arrays.equals(iterator.value(), expectedValue)) {
      throw new IllegalStateException(
          "Unexpected value for key " + HexFormat.of().formatHex(expectedKey));
    }
    iterator.next();
  }

  private static void expectEnd(final RocksIterator iterator) throws RocksDBException {
    iterator.status();
    if (iterator.isValid()) {
      throw new IllegalStateException(
          "Iterator found more entries, next key " + HexFormat.of().formatHex(iterator.key()));
    }
  }

  private static byte[] compositeKey(final long family, final long index, final long second) {
    return ByteBuffer.allocate(3 * Long.BYTES)
        .putLong(family)
        .putLong(index)
        .putLong(second)
        .array();
  }

  /** Sorts right after {@link #key} of the same index, before the key of the next index. */
  private static byte[] extensionKey(final long family, final long index) {
    return Arrays.copyOf(key(family, index), 2 * Long.BYTES + 1);
  }

  /**
   * Parses a {@code NAME=id} pair with the current code's ID, and requires the previous minor's
   * {@link ZbColumnFamilies} to give that column family the same ID.
   */
  private static long previousMinorFamilyId(final String nameAndId) {
    final String[] parts = nameAndId.split("=");
    final int currentId = Integer.parseInt(parts[1]);
    final int previousMinorId = ZbColumnFamilies.valueOf(parts[0]).getValue();
    if (previousMinorId != currentId) {
      throw new IllegalStateException(
          "Column family %s has ID %d in the previous minor, but %d in the current code"
              .formatted(parts[0], previousMinorId, currentId));
    }
    return previousMinorId;
  }

  /** The key of an entry: the column family prefix followed by the index, both big endian. */
  private static byte[] key(final long family, final long index) {
    return ByteBuffer.allocate(2 * Long.BYTES).putLong(family).putLong(index).array();
  }

  /**
   * The value of an entry: {@code length} bytes, derived only from the seed, the column family
   * prefix and the index. {@link Random} is specified to produce the same bytes for the same seed
   * on every JDK, so the writer and the reader agree.
   *
   * <p>In {@link ZbColumnFamilies#VARIABLES} a value repeats 8 pseudo-random bytes, so LZ4
   * compresses the data blocks that hold it, like it compresses real state. Elsewhere the bytes are
   * pseudo-random and do not compress, which keeps the files big enough to reach the LZ4 level.
   */
  public static byte[] value(
      final long seed, final long family, final long index, final int length) {
    final byte[] value = new byte[length];
    final Random random = new Random(Objects.hash(seed, family, index));
    if (family == ZbColumnFamilies.VARIABLES.getValue()) {
      final byte[] pattern = new byte[8];
      random.nextBytes(pattern);
      for (int i = 0; i < length; i++) {
        value[i] = pattern[i % pattern.length];
      }
    } else {
      random.nextBytes(value);
    }
    return value;
  }

  private static void reportBinding() throws URISyntaxException {
    RocksDB.loadLibrary();
    final RocksDB.Version version = RocksDB.rocksdbVersion();
    System.out.println("rocksdb.version=" + version);
    System.out.println("rocksdbjni.location=" + location(RocksDB.class));
    System.out.println("factory.location=" + location(ZeebeRocksDbFactory.class));
    System.out.println("rocksdbjni.classpath.count=" + countRocksDbJarsOnClasspath());
  }

  private static String location(final Class<?> type) throws URISyntaxException {
    return type.getProtectionDomain().getCodeSource().getLocation().toURI().toString();
  }

  private static long countRocksDbJarsOnClasspath() {
    return Arrays.stream(System.getProperty("java.class.path").split(File.pathSeparator))
        .map(entry -> new File(entry).getName())
        .filter(name -> name.startsWith("rocksdbjni-") && name.endsWith(".jar"))
        .count();
  }

  private interface DbAction {
    void run(RocksDB db, ColumnFamilyHandle handle) throws Exception;
  }

  private interface EntryConsumer {
    void accept(byte[] key, byte[] value) throws RocksDBException;
  }

  private interface SeekConsumer {
    void accept(byte[] target, byte[] key, byte[] value) throws RocksDBException;
  }

  /**
   * The entries a column family must hold, in key order. Besides the sequential entries, the writer
   * has overwritten every index with {@code index % 1000 == 1} twice (last with seed + 2), deleted
   * every index with {@code index % 1000 == 2}, added {@value LARGE_VALUES} keys at indexes n..n+19
   * with 40 KiB values, and added composite keys: for {@value COMPOSITE_PARENTS} indexes from n+20,
   * each with the second parts 0, 1 and 2, as 3 longs (family, index, second part). Composite
   * values are {@code value(seed + 4, family, 3 * parent + second, 100)}. The extension never
   * touches those indexes.
   */
  private record ExpectedState(long seed, long entriesPerFamily, boolean extended) {

    void forEachEntry(final long family, final EntryConsumer consumer) throws RocksDBException {
      for (long index = 0; index < entriesPerFamily; index++) {
        if (index % 1000 == 2) {
          continue;
        }
        final long valueSeed = index % 1000 == 1 ? seed + 2 : seed;
        consumer.accept(key(family, index), value(valueSeed, family, index, 100));
        if (extended && index % EXTENSION_EVERY == 0) {
          consumer.accept(
              extensionKey(family, index), value(seed + EXTENSION_SEED_OFFSET, family, index, 100));
        }
      }
      for (long j = 0; j < LARGE_VALUES; j++) {
        final long index = entriesPerFamily + j;
        consumer.accept(key(family, index), value(seed, family, index, 40 * 1024));
      }
      for (long parent = 0; parent < COMPOSITE_PARENTS; parent++) {
        for (long second = 0; second < 3; second++) {
          final long index = entriesPerFamily + LARGE_VALUES + parent;
          consumer.accept(
              compositeKey(family, index, second),
              value(seed + 4, family, 3 * parent + second, 100));
        }
      }
    }

    /**
     * Gives seek targets inside a column family, each with the entry a seek to it must land on:
     * every {@value SEEK_EVERY}th entry lands on itself, a deleted key on the next index, and the
     * key of a composite parent index, which is the prefix of its composite keys, on its first
     * second part.
     */
    void forEachSeek(final long family, final SeekConsumer consumer) throws RocksDBException {
      final long[] entry = {0};
      forEachEntry(
          family,
          (key, value) -> {
            if (entry[0]++ % SEEK_EVERY == 0) {
              consumer.accept(key, key, value);
            }
          });
      for (long index = 2; index < entriesPerFamily; index += 1000) {
        consumer.accept(
            key(family, index), key(family, index + 1), value(seed, family, index + 1, 100));
      }
      for (long parent = 0; parent < COMPOSITE_PARENTS; parent++) {
        final long index = entriesPerFamily + LARGE_VALUES + parent;
        consumer.accept(
            key(family, index),
            compositeKey(family, index, 0),
            value(seed + 4, family, 3 * parent, 100));
      }
    }

    List<byte[]> deletedKeys(final long family) {
      final List<byte[]> keys = new ArrayList<>();
      for (long index = 2; index < entriesPerFamily; index += 1000) {
        keys.add(key(family, index));
      }
      return keys;
    }
  }
}

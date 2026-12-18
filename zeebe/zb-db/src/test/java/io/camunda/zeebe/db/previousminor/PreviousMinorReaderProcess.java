/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.db.previousminor;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.io.Reader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

/**
 * Launches {@code PreviousMinorReader} in a child JVM on the previous minor's classpath, for {@link
 * ZeebeRocksDbPreviousMinorIT}. It keeps the child's output, temporary files and empty native
 * library folder in the given temporary directory.
 */
final class PreviousMinorReaderProcess {

  private static final String CLASSPATH_FILE_PROPERTY = "previous.minor.classpath.file";
  private static final String READER_SOURCE_PROPERTY = "previous.minor.reader-source";
  private static final long CHILD_TIMEOUT_MINUTES = 5;
  private static final List<String> LOCALE_VARIABLES = List.of("LANG", "LC_ALL", "LC_CTYPE");

  private final Path tempDir;

  PreviousMinorReaderProcess(final Path tempDir) {
    this.tempDir = tempDir;
  }

  /**
   * Runs {@code PreviousMinorReader} with the given arguments in a new JVM on the previous minor's
   * classpath, and returns the {@code key=value} lines it printed. Fails with the child's output
   * and any crash log when it exits with an error or does not finish in time.
   */
  Properties run(final String... readerArgs) throws IOException, InterruptedException {
    final Path classpathFile = existingFileFromProperty(CLASSPATH_FILE_PROPERTY);
    final Path readerSource = existingFileFromProperty(READER_SOURCE_PROPERTY);
    final Path stdout = tempDir.resolve("reader.stdout");
    final Path stderr = tempDir.resolve("reader.stderr");
    final Path childTmp = Files.createDirectories(tempDir.resolve("child-tmp"));
    final Path noNativeLibraries = Files.createDirectories(tempDir.resolve("no-native-libs"));
    final Path javaBinary = Paths.get(System.getProperty("java.home"), "bin", "java");

    final List<String> command = new ArrayList<>();
    command.add(javaBinary.toString());
    command.add("-Xmx256m");
    command.add("-Djava.library.path=" + noNativeLibraries);
    command.add("-Djava.io.tmpdir=" + childTmp);
    command.add("-XX:ErrorFile=" + childTmp.resolve("hs_err_pid%p.log"));
    command.add("-cp");
    command.add(Files.readString(classpathFile).strip());
    command.add(readerSource.toString());
    command.addAll(List.of(readerArgs));

    final ProcessBuilder builder = new ProcessBuilder(command);
    // No LD_LIBRARY_PATH, DYLD_LIBRARY_PATH or ROCKSDB_SHAREDLIB_DIR may leak in: the child must
    // load the RocksDB native library from the old rocksdbjni jar. The java launcher only needs the
    // locale: without it, Java on Linux decodes paths and arguments as ASCII.
    final Map<String, String> environment = builder.environment();
    environment.clear();
    for (final String name : LOCALE_VARIABLES) {
      final String value = System.getenv(name);
      if (value != null) {
        environment.put(name, value);
      }
    }
    builder.redirectOutput(stdout.toFile()).redirectError(stderr.toFile());

    final Process process = builder.start();
    try {
      final boolean finished = process.waitFor(CHILD_TIMEOUT_MINUTES, TimeUnit.MINUTES);
      if (!finished) {
        process.destroyForcibly().waitFor();
      }
      assertThat(finished)
          .as(
              "child finished within %d minutes%n%s",
              CHILD_TIMEOUT_MINUTES, report(command, stdout, stderr, childTmp))
          .isTrue();
      assertThat(process.exitValue())
          .as("child exit code%n%s", report(command, stdout, stderr, childTmp))
          .isZero();
    } finally {
      process.destroyForcibly();
    }

    final Properties reported = new Properties();
    try (final Reader reader = Files.newBufferedReader(stdout)) {
      reported.load(reader);
    }
    return reported;
  }

  static Path existingFileFromProperty(final String property) {
    final String value = System.getProperty(property);
    assertThat(value)
        .as(
            "system property '%s' (set by zeebe/zb-db/src/previous-minor/check.sh; see ZeebeRocksDbPreviousMinorIT)",
            property)
        .isNotBlank();
    final Path path = Paths.get(value);
    assertThat(path).as("file named by system property '%s'", property).isRegularFile();
    return path;
  }

  private static String report(
      final List<String> command, final Path stdout, final Path stderr, final Path childTmp) {
    final StringBuilder report = new StringBuilder("command: ").append(command).append('\n');
    try {
      report.append("--- stdout ---\n").append(Files.readString(stdout));
      report.append("--- stderr ---\n").append(Files.readString(stderr));
      try (final Stream<Path> files = Files.list(childTmp)) {
        for (final Path crashLog :
            files.filter(p -> p.getFileName().toString().startsWith("hs_err")).toList()) {
          report.append("--- ").append(crashLog.getFileName()).append(" ---\n");
          report.append(Files.readString(crashLog));
        }
      }
    } catch (final IOException e) {
      report.append("could not read child output: ").append(e);
    }
    return report.toString();
  }
}

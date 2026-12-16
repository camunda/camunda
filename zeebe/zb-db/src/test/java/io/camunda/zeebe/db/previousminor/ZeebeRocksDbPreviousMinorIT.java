/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.db.previousminor;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Path;
import java.util.List;
import java.util.Properties;
import javax.xml.parsers.DocumentBuilderFactory;
import javax.xml.xpath.XPathFactory;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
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

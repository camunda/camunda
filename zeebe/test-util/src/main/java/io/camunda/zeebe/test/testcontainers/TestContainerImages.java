/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.test.testcontainers;

import java.io.IOException;
import java.io.InputStream;
import java.util.Properties;
import org.testcontainers.utility.DockerImageName;

/**
 * Docker images of test containers whose tags are set in {@code parent/pom.xml}.
 *
 * <p>Maven resource filtering (and {@code filterMavenResources} in Gradle) writes the tags into
 * {@value #IMAGES_FILE}. The {@code async-replication-integration-tests} job in {@code ci.yml}
 * reads the same file to pull the large images before the tests start, so a change of a tag reaches
 * the tests and the pull together.
 */
public final class TestContainerImages {
  static final String IMAGES_FILE = "/zeebe-test-util-testcontainers.properties";

  private TestContainerImages() {}

  public static String keycloak() {
    return image(Images.PROPERTIES, "keycloak.image");
  }

  public static DockerImageName oracleFree() {
    return DockerImageName.parse(image(Images.PROPERTIES, "oracle-free.image"));
  }

  /** The MSSQL Server image of the async replication tests, which need Always On features. */
  public static DockerImageName mssqlReplication() {
    return DockerImageName.parse(image(Images.PROPERTIES, "mssql-replication.image"));
  }

  /** The Bitnami PostgreSQL image of the async replication tests, which sets up streaming. */
  public static DockerImageName postgresqlReplication() {
    return DockerImageName.parse(image(Images.PROPERTIES, "postgresql-replication.image"));
  }

  static String image(final Properties images, final String key) {
    final String image = images.getProperty(key);
    if (image == null) {
      throw new IllegalArgumentException(key + " is not set in " + IMAGES_FILE);
    }
    if (image.contains("${")) {
      // unresolved placeholder: the sources were used without Maven having filtered them
      throw new IllegalStateException(
          key + " in " + IMAGES_FILE + " is unresolved; run a Maven build first");
    }
    return image;
  }

  private static Properties load() {
    final Properties properties = new Properties();
    try (final InputStream in = TestContainerImages.class.getResourceAsStream(IMAGES_FILE)) {
      if (in == null) {
        throw new IllegalStateException(IMAGES_FILE + " is not on the classpath");
      }
      properties.load(in);
    } catch (final IOException e) {
      throw new IllegalStateException("Failed to read " + IMAGES_FILE, e);
    }
    return properties;
  }

  /** Loads the file on first use, so only tests that start one of these containers need it. */
  private static final class Images {
    private static final Properties PROPERTIES = load();
  }
}

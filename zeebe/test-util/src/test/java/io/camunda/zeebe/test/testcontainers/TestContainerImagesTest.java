/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.test.testcontainers;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.Properties;
import org.junit.jupiter.api.Test;
import org.testcontainers.utility.DockerImageName;

final class TestContainerImagesTest {

  @Test
  void shouldResolveEveryImageWithTheTagFromParentPom() {
    // given the file that the build filtered with the tags of parent/pom.xml

    // when
    final String keycloak = TestContainerImages.keycloak();
    final DockerImageName oracleFree = TestContainerImages.oracleFree();
    final DockerImageName mssql = TestContainerImages.mssqlReplication();
    final DockerImageName postgresql = TestContainerImages.postgresqlReplication();

    // then
    assertThat(keycloak).startsWith("camunda/keycloak:quay-").doesNotContain("${");
    assertThat(oracleFree.getUnversionedPart()).isEqualTo("gvenzl/oracle-free");
    assertThat(oracleFree.getVersionPart()).endsWith("-slim-faststart");
    assertThat(mssql.getUnversionedPart()).isEqualTo("mcr.microsoft.com/mssql/server");
    assertThat(mssql.getVersionPart()).isNotBlank().doesNotContain("${");
    assertThat(postgresql.getUnversionedPart()).isEqualTo("bitnamilegacy/postgresql");
    assertThat(postgresql.getVersionPart()).isNotBlank().doesNotContain("${");
  }

  @Test
  void shouldReturnTheImageOfTheKey() {
    // given
    final Properties images = new Properties();
    images.setProperty("app.image", "example/app:1.2.3");

    // when
    final String image = TestContainerImages.image(images, "app.image");

    // then
    assertThat(image).isEqualTo("example/app:1.2.3");
  }

  @Test
  void shouldRejectAnUnresolvedPlaceholder() {
    // given the sources were used without a build that filters them
    final Properties images = new Properties();
    images.setProperty("app.image", "example/app:${version.app}");

    // when - then
    assertThatThrownBy(() -> TestContainerImages.image(images, "app.image"))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("app.image")
        .hasMessageContaining("unresolved");
  }

  @Test
  void shouldRejectAnUnknownKey() {
    // given
    final Properties images = new Properties();

    // when - then
    assertThatThrownBy(() -> TestContainerImages.image(images, "unknown.image"))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("unknown.image");
  }
}

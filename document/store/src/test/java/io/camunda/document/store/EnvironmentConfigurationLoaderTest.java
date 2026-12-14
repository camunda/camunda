/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.document.store;

import static org.assertj.core.api.Assertions.assertThat;

import io.camunda.document.api.DocumentStoreConfiguration.DocumentStoreConfigurationRecord;
import io.camunda.document.store.gcp.GcpDocumentStoreProvider;
import io.camunda.document.store.inmemory.InMemoryDocumentStoreProvider;
import java.util.Locale;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Isolated;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

@Isolated("Changes the JVM default locale")
public class EnvironmentConfigurationLoaderTest {

  @Test
  public void shouldLoadConfiguration() {
    // given
    final EnvironmentConfigurationLoader loader = new EnvironmentConfigurationLoader();
    System.setProperty("DOCUMENT_DEFAULT_STORE_ID", "MYGCP");
    System.setProperty(
        "DOCUMENT_STORE_MYGCP_CLASS", "io.camunda.document.store.gcp.GcpDocumentStoreProvider");
    System.setProperty("DOCUMENT_STORE_MYGCP_BUCKET", "my-bucket");

    // when
    final var configuration = loader.loadConfiguration();

    // then
    assertThat(configuration.defaultDocumentStoreId()).isEqualTo("mygcp");
    assertThat(configuration.documentStores()).hasSize(1);
    final var store = configuration.documentStores().get(0);
    assertThat(store.id()).isEqualTo("mygcp");
    assertThat(store.providerClass()).isEqualTo(GcpDocumentStoreProvider.class);
    assertThat(store.properties()).containsEntry("BUCKET", "my-bucket");

    System.clearProperty("DOCUMENT_DEFAULT_STORE_ID");
    System.clearProperty("DOCUMENT_STORE_MYGCP_CLASS");
    System.clearProperty("DOCUMENT_STORE_MYGCP_BUCKET");
  }

  @Test
  public void shouldLoadConfigurationWithMultipleStores() {
    // given
    final EnvironmentConfigurationLoader loader = new EnvironmentConfigurationLoader();
    System.setProperty("DOCUMENT_DEFAULT_STORE_ID", "MYGCP");
    System.setProperty(
        "DOCUMENT_STORE_MYGCP_CLASS", "io.camunda.document.store.gcp.GcpDocumentStoreProvider");
    System.setProperty("DOCUMENT_STORE_MYGCP_BUCKET", "my-bucket");
    System.setProperty(
        "DOCUMENT_STORE_MYINMEMORY_CLASS",
        "io.camunda.document.store.inmemory.InMemoryDocumentStoreProvider");

    // when
    final var configuration = loader.loadConfiguration();

    // then
    assertThat(configuration.defaultDocumentStoreId()).isEqualTo("mygcp");
    assertThat(configuration.documentStores()).hasSize(2);
    final var gcpStore =
        configuration.documentStores().stream()
            .filter(s -> s.id().equals("mygcp"))
            .findFirst()
            .get();
    assertThat(gcpStore.providerClass()).isEqualTo(GcpDocumentStoreProvider.class);
    assertThat(gcpStore.properties()).containsEntry("BUCKET", "my-bucket");
    final var inMemoryStore =
        configuration.documentStores().stream()
            .filter(s -> s.id().equals("myinmemory"))
            .findFirst()
            .get();
    assertThat(inMemoryStore.providerClass()).isEqualTo(InMemoryDocumentStoreProvider.class);
    assertThat(inMemoryStore.properties()).isEmpty();

    System.clearProperty("DOCUMENT_DEFAULT_STORE_ID");
    System.clearProperty("DOCUMENT_STORE_MYGCP_CLASS");
    System.clearProperty("DOCUMENT_STORE_MYGCP_BUCKET");
    System.clearProperty("DOCUMENT_STORE_MYINMEMORY_CLASS");
  }

  @Test
  public void shouldLoadWhenNoStores() {
    // given
    final EnvironmentConfigurationLoader loader = new EnvironmentConfigurationLoader();

    // when
    final var configuration = loader.loadConfiguration();

    // then
    assertThat(configuration.defaultDocumentStoreId()).isNull();
    assertThat(configuration.documentStores()).isEmpty();
  }

  @Test
  public void shouldLoadThreadPoolSize() {
    // given
    final EnvironmentConfigurationLoader loader = new EnvironmentConfigurationLoader();
    System.setProperty("DOCUMENT_THREAD_POOL_SIZE", "10");

    // when
    final var configuration = loader.loadConfiguration();

    // then
    assertThat(configuration.threadPoolSize()).isEqualTo(10);

    System.clearProperty("DOCUMENT_THREAD_POOL_SIZE");
  }

  // In Turkish and Azerbaijani, "I" lower-cases to a dotless "ı", so the store would be registered
  // as "ınmemory" while the unified configuration resolves the default store as "inmemory".
  @ParameterizedTest
  @ValueSource(strings = {"tr", "az"})
  void shouldLowerCaseStoreIdsIndependentlyOfDefaultLocale(final String languageTag) {
    // given
    final var previousLocale = Locale.getDefault();
    final var previousDisplayLocale = Locale.getDefault(Locale.Category.DISPLAY);
    final var previousFormatLocale = Locale.getDefault(Locale.Category.FORMAT);
    Locale.setDefault(Locale.forLanguageTag(languageTag));
    System.setProperty("DOCUMENT_DEFAULT_STORE_ID", "INMEMORY");
    System.setProperty(
        "DOCUMENT_STORE_INMEMORY_CLASS",
        "io.camunda.document.store.inmemory.InMemoryDocumentStoreProvider");

    try {
      // when
      final var configuration = new EnvironmentConfigurationLoader().loadConfiguration();

      // then
      assertThat(configuration.defaultDocumentStoreId()).isEqualTo("inmemory");
      assertThat(configuration.documentStores())
          .extracting(DocumentStoreConfigurationRecord::id)
          .containsExactly("inmemory");
    } finally {
      Locale.setDefault(previousLocale);
      Locale.setDefault(Locale.Category.DISPLAY, previousDisplayLocale);
      Locale.setDefault(Locale.Category.FORMAT, previousFormatLocale);
      System.clearProperty("DOCUMENT_DEFAULT_STORE_ID");
      System.clearProperty("DOCUMENT_STORE_INMEMORY_CLASS");
    }
  }
}

/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.exporter.tasks.storageordinal;

import static io.camunda.search.test.utils.SearchDBExtension.create;
import static org.assertj.core.api.Assertions.assertThat;

import io.camunda.exporter.adapters.ClientAdapter;
import io.camunda.exporter.config.ExporterConfiguration;
import io.camunda.search.schema.SearchEngineClient;
import io.camunda.search.schema.config.IndexConfiguration;
import io.camunda.search.test.utils.SearchDBExtension;
import io.camunda.webapps.schema.descriptors.index.StorageOrdinalIndex;
import io.camunda.webapps.schema.entities.StorageOrdinalEntity;
import io.camunda.webapps.schema.entities.StorageOrdinalState;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import org.apache.commons.lang3.RandomStringUtils;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.AutoClose;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

abstract class StorageOrdinalRepositoryIT {

  @RegisterExtension protected static SearchDBExtension searchDB = create();
  private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(5);

  protected final ExporterConfiguration config;
  protected final StorageOrdinalIndex storageOrdinalIndex;
  @AutoClose protected final ClientAdapter clientAdapter;
  private final SearchEngineClient engineClient;
  @AutoClose private StorageOrdinalRepository repository;

  protected StorageOrdinalRepositoryIT(final String databaseUrl, final boolean isElastic) {
    // a prefix per test, so tests never see each other's documents
    final var indexPrefix =
        "storageordinal" + RandomStringUtils.insecure().nextAlphabetic(9).toLowerCase();
    config = new ExporterConfiguration();
    config.getConnect().setIndexPrefix(indexPrefix);
    config.getConnect().setUrl(databaseUrl);
    config.getConnect().setType(isElastic ? "elasticsearch" : "opensearch");
    config.getConnect().setAwsEnabled(searchDB.isAws());

    clientAdapter = ClientAdapter.of(config.getConnect());
    engineClient = clientAdapter.getSearchEngineClient();
    storageOrdinalIndex = new StorageOrdinalIndex(indexPrefix, isElastic);
  }

  @BeforeEach
  void beforeEach() {
    engineClient.createIndex(storageOrdinalIndex, new IndexConfiguration());
    repository = createRepository(storageOrdinalIndex.getFullQualifiedName());
  }

  @AfterEach
  void afterEach() {
    engineClient.deleteIndexIfExists(storageOrdinalIndex.getFullQualifiedName());
  }

  protected abstract StorageOrdinalRepository createRepository(String indexName);

  /** Indexes the entity without refreshing, so tests also show lookups need no refresh. */
  protected abstract void index(StorageOrdinalEntity entity);

  @Test
  void shouldReturnStateOfEachOrdinalWithADocument() {
    // given
    index(ordinal(1001, StorageOrdinalState.ACTIVE));
    index(ordinal(1002, StorageOrdinalState.ACTIVE));

    // when
    final var states = repository.getStates(List.of(1001, 1002));

    // then
    assertThat(states)
        .succeedsWithin(REQUEST_TIMEOUT)
        .isEqualTo(Map.of(1001, StorageOrdinalState.ACTIVE, 1002, StorageOrdinalState.ACTIVE));
  }

  @Test
  void shouldLeaveOutOrdinalsWithoutADocument() {
    // given
    index(ordinal(1001, StorageOrdinalState.ACTIVE));

    // when
    final var states = repository.getStates(List.of(1001, 1002, 1003));

    // then
    assertThat(states)
        .succeedsWithin(REQUEST_TIMEOUT)
        .isEqualTo(Map.of(1001, StorageOrdinalState.ACTIVE));
  }

  @Test
  void shouldLookUpEachOrdinalOnceWhenRequestedTwice() {
    // given
    index(ordinal(1001, StorageOrdinalState.ACTIVE));

    // when
    final var states = repository.getStates(List.of(1001, 1001));

    // then
    assertThat(states)
        .succeedsWithin(REQUEST_TIMEOUT)
        .isEqualTo(Map.of(1001, StorageOrdinalState.ACTIVE));
  }

  @Test
  void shouldReturnNothingWhenNoOrdinalsAreRequested() {
    // when
    final var states = repository.getStates(List.of());

    // then
    assertThat(states).succeedsWithin(REQUEST_TIMEOUT).isEqualTo(Map.of());
  }

  @Test
  void shouldFailRatherThanReportOrdinalsUnknownWhenIndexIsMissing() {
    // given
    engineClient.deleteIndex(storageOrdinalIndex.getFullQualifiedName());

    // when
    final var states = repository.getStates(List.of(1001));

    // then
    assertThat(states).failsWithin(REQUEST_TIMEOUT);
  }

  private static StorageOrdinalEntity ordinal(
      final int storageOrdinal, final StorageOrdinalState state) {
    return new StorageOrdinalEntity()
        .setId(String.valueOf(storageOrdinal))
        .setStorageOrdinal(storageOrdinal)
        .setState(state)
        .setCreatedAt(OffsetDateTime.of(2026, 12, 3, 12, 0, 0, 0, ZoneOffset.UTC));
  }
}

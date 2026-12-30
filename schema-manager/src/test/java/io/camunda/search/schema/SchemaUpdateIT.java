/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.search.schema;

import static io.camunda.search.schema.utils.SchemaManagerITInvocationProvider.CONFIG_PREFIX;
import static io.camunda.search.schema.utils.SchemaManagerITInvocationProvider.ELASTICSEARCH_NETWORK_ALIAS;
import static io.camunda.search.schema.utils.SchemaManagerITInvocationProvider.OPENSEARCH_NETWORK_ALIAS;
import static io.camunda.search.schema.utils.SchemaTestUtil.assertMappingsMatch;
import static io.camunda.search.schema.utils.SchemaTestUtil.createSchemaManager;
import static io.camunda.search.schema.utils.SchemaTestUtil.searchEngineClientFromConfig;
import static io.camunda.search.schema.utils.SchemaTestUtil.startupWithRetry;
import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.google.common.collect.Maps;
import io.camunda.search.schema.config.SearchEngineConfiguration;
import io.camunda.search.schema.utils.NonAdditiveSchemaChanges;
import io.camunda.search.schema.utils.SchemaManagerITInvocationProvider;
import io.camunda.search.test.utils.SearchClientAdapter;
import io.camunda.webapps.schema.descriptors.IndexDescriptor;
import io.camunda.webapps.schema.descriptors.IndexDescriptors;
import io.camunda.webapps.schema.descriptors.IndexTemplateDescriptor;
import io.camunda.zeebe.util.VersionUtil;
import java.io.IOException;
import java.time.Duration;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.TestTemplate;
import org.junit.jupiter.api.extension.ExtendWith;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.Network;
import org.testcontainers.containers.output.Slf4jLogConsumer;
import org.testcontainers.containers.startupcheck.OneShotStartupCheckStrategy;
import org.testcontainers.junit.jupiter.Testcontainers;

@Testcontainers
@ExtendWith(SchemaManagerITInvocationProvider.class)
class SchemaUpdateIT {

  private static final Logger LOG = LoggerFactory.getLogger(SchemaUpdateIT.class);

  private static String currentMinorVersion; // e.g. "8.9"

  private static String previousMinorSnapshotVersion; // e.g. "8.8-SNAPSHOT"

  private static final String PREVIOUS_VERSION_PREFIX = CONFIG_PREFIX;

  private static final String CURRENT_VERSION_PREFIX = "current-version";

  @BeforeAll
  static void beforeAll() {
    final var semanticVersion = VersionUtil.getSemanticVersion().get();
    currentMinorVersion = "%d.%d".formatted(semanticVersion.major(), semanticVersion.minor());
    previousMinorSnapshotVersion =
        "%d.%d-SNAPSHOT".formatted(semanticVersion.major(), semanticVersion.minor() - 1);
  }

  @BeforeEach
  void setup(final SearchEngineConfiguration config, final SearchClientAdapter ignored) {
    // startupWithPreviousVersionSchema
    final var databaseType = config.connect().getTypeEnum();
    final var indexPrefix = config.connect().getIndexPrefix();
    final var url =
        "http://%s:%d"
            .formatted(
                databaseType.isElasticSearch()
                    ? ELASTICSEARCH_NETWORK_ALIAS
                    : OPENSEARCH_NETWORK_ALIAS,
                9200);
    try (final var previousVersionContainer =
        new GenericContainer<>("camunda/camunda:%s".formatted(previousMinorSnapshotVersion))
            .withNetwork(Network.SHARED)
            .withCreateContainerCmdModifier(
                cmd -> cmd.withEntrypoint("/usr/local/camunda/bin/schema"))
            .withStartupCheckStrategy(
                new OneShotStartupCheckStrategy().withTimeout(Duration.ofMinutes(2)))
            .withLogConsumer(new Slf4jLogConsumer(LOG))
            .withEnv("CAMUNDA_DATA_SECONDARYSTORAGE_TYPE", databaseType.toString())
            .withEnv("CAMUNDA_DATA_SECONDARYSTORAGE_%s_URL".formatted(databaseType.name()), url)
            .withEnv(
                "CAMUNDA_DATA_SECONDARYSTORAGE_%s_NUMBEROFREPLICAS".formatted(databaseType.name()),
                "1")
            .withEnv("CAMUNDA_DATA_SECONDARYSTORAGE_RETENTION_ENABLED", "true")
            .withEnv(
                "CAMUNDA_DATA_SECONDARYSTORAGE_%s_INDEXPREFIX".formatted(databaseType.name()),
                indexPrefix)) {
      previousVersionContainer.start();
    }
  }

  /* NOTE: if this test fails, ensure that zeebe-util.properties (in test resources folders) is updated with the latest SNAPSHOT version */
  @TestTemplate
  void shouldRunConcurrentUpdates(
      final SearchEngineConfiguration config, final SearchClientAdapter searchClientAdapter)
      throws InterruptedException, IOException {
    // given
    final int numberOfThreads = 12;
    // enable retention policy for the test and set replicas to 1
    config.retention().setEnabled(true);
    config.index().setNumberOfReplicas(1);
    if (config.connect().getTypeEnum().isOpenSearch()) {
      // Opensearch uses optimistic lock on ISM policies update, so we need to increase the retries
      config.schemaManager().getRetry().setMaxRetries(numberOfThreads);
      config.schemaManager().getRetry().setMaxRetryDelay(Duration.ofSeconds(1));
    }
    // skip version check for the test to allow 8.7.0-SNAPSHOT to 8.8.0-SNAPSHOT
    config.schemaManager().setVersionCheckRestrictionEnabled(false);
    final var indexDescriptors =
        new IndexDescriptors(
            config.connect().getIndexPrefix(), config.connect().getTypeEnum().isElasticSearch());
    // create dated indices for all templates that are from the previous versions
    final int numberOfDatedIndices =
        createDatedIndices(
            config,
            searchClientAdapter,
            indexDescriptors.templates().stream()
                .filter(template -> !template.getVersion().startsWith(currentMinorVersion))
                .toList());
    final var exceptions = new ConcurrentLinkedQueue<Throwable>();

    // when
    try (final var searchEngineClient = searchEngineClientFromConfig(config);
        final SchemaManager schemaManager =
            createSchemaManager(
                searchEngineClient,
                indexDescriptors.indices(),
                indexDescriptors.templates(),
                config)) {
      final var threads =
          IntStream.range(0, numberOfThreads)
              .mapToObj(
                  i ->
                      Thread.ofVirtual()
                          .start(
                              () -> {
                                try {
                                  startupWithRetry(schemaManager, config);
                                } catch (final Throwable e) {
                                  exceptions.add(e);
                                }
                              }))
              .toList();

      Awaitility.await("schema update threads to finish")
          .timeout(Duration.ofSeconds(60))
          .until(() -> threads.stream().noneMatch(Thread::isAlive));

      // then
      assertThat(exceptions).isEmpty();
      assertThat(schemaManager.isSchemaReadyForUse()).isTrue();
    }

    // validate "camunda-history-retention-policy" retention policy is created
    assertThat(
            searchClientAdapter.getPolicyAsNode(config.retention().getPolicyName()).get("policy"))
        .isNotNull();
    final var allIndices =
        Maps.filterKeys( // filter out legacy tasklist and operate indices
            searchClientAdapter.getAllIndicesAsNode(config.connect().getIndexPrefix()),
            indexName -> getMatchingIndexDescriptor(indexName, indexDescriptors).isPresent());

    assertThat(allIndices).hasSize(indexDescriptors.all().size() + numberOfDatedIndices);

    allIndices.forEach(
        (indexName, index) -> {
          final var matchingIndexDescriptor =
              getMatchingIndexDescriptor(indexName, indexDescriptors)
                  .orElseThrow(
                      () ->
                          new IllegalStateException(
                              "No matching index descriptor found for index: " + indexName));

          // validate index settings
          final var settings = index.get("settings").get("index");
          assertThat(settings.get("number_of_shards").asText()).isEqualTo("1");
          assertThat(settings.get("number_of_replicas").asText()).isEqualTo("1");

          // validate index mappings
          assertMappingsMatch(index.get("mappings"), matchingIndexDescriptor);

          // validate index aliases
          assertThat(index.get("aliases").fieldNames().next())
              .isEqualTo(matchingIndexDescriptor.getAlias());
        });
  }

  /**
   * After a rollback, the previous version runs on the schema the current version created. That
   * only works if the current version adds to the previous version's schema: every index keeps its
   * name and version part, and every field, field parameter and analysis setting keeps its value.
   */
  @TestTemplate
  void shouldOnlyAddToPreviousVersionSchema(
      final SearchEngineConfiguration config, final SearchClientAdapter searchClientAdapter)
      throws IOException {
    // given
    final var previousIndices = indicesWithoutPrefix(searchClientAdapter, PREVIOUS_VERSION_PREFIX);

    // when
    createCurrentVersionSchema(config, CURRENT_VERSION_PREFIX);
    final var currentIndices = indicesWithoutPrefix(searchClientAdapter, CURRENT_VERSION_PREFIX);

    // then
    assertThat(previousIndices).isNotEmpty();
    assertThat(NonAdditiveSchemaChanges.between(previousIndices, currentIndices))
        .describedAs(
            """
            Changes the previous version (%s) can't run on after a rollback. Only add new \
            indices, fields and settings; to change a field, add a new one instead.""",
            previousMinorSnapshotVersion)
        .isEmpty();
  }

  private static void createCurrentVersionSchema(
      final SearchEngineConfiguration config, final String indexPrefix) throws IOException {
    config.connect().setIndexPrefix(indexPrefix);
    final var indexDescriptors =
        new IndexDescriptors(indexPrefix, config.connect().getTypeEnum().isElasticSearch());
    try (final var searchEngineClient = searchEngineClientFromConfig(config);
        final SchemaManager schemaManager =
            createSchemaManager(
                searchEngineClient,
                indexDescriptors.indices(),
                indexDescriptors.templates(),
                config)) {
      schemaManager.startupOnce();
    }
  }

  private static Map<String, JsonNode> indicesWithoutPrefix(
      final SearchClientAdapter searchClientAdapter, final String indexPrefix) throws IOException {
    return searchClientAdapter.getAllIndicesAsNode(indexPrefix).entrySet().stream()
        .collect(
            Collectors.toMap(
                index -> withoutPrefix(index.getKey(), indexPrefix),
                index -> withoutPrefixInAliases(index.getValue(), indexPrefix)));
  }

  private static JsonNode withoutPrefixInAliases(final JsonNode index, final String indexPrefix) {
    final var aliases = JsonNodeFactory.instance.objectNode();
    index
        .path("aliases")
        .fields()
        .forEachRemaining(
            alias -> aliases.set(withoutPrefix(alias.getKey(), indexPrefix), alias.getValue()));
    return index.<ObjectNode>deepCopy().set("aliases", aliases);
  }

  private static String withoutPrefix(final String name, final String indexPrefix) {
    assertThat(name).startsWith(indexPrefix + "-");
    return name.substring(indexPrefix.length() + 1);
  }

  private static Optional<IndexDescriptor> getMatchingIndexDescriptor(
      final String indexName, final IndexDescriptors indexDescriptors) {
    return indexDescriptors.all().stream()
        .filter(descriptor -> indexName.startsWith(descriptor.getFullQualifiedName()))
        .findFirst();
  }

  private static int createDatedIndices(
      final SearchEngineConfiguration config,
      final SearchClientAdapter searchClientAdapter,
      final List<IndexTemplateDescriptor> indexTemplateDescriptors) {
    final int archivePeriodInDays = 15;
    final LocalDate today = LocalDate.now();
    final var templatesWithDatedIndices =
        indexTemplateDescriptors.stream().filter(descriptor -> !descriptor.allowMissing()).toList();
    templatesWithDatedIndices.forEach(
        indexTemplate -> {
          IntStream.range(0, archivePeriodInDays)
              .mapToObj(i -> today.minusDays(i).format(DateTimeFormatter.ISO_DATE))
              .map(date -> indexTemplate.getIndexPattern().replace("*", date))
              .forEach(
                  indexName -> {
                    try {
                      searchClientAdapter.createIndex(
                          indexName, config.index().getNumberOfReplicas());
                    } catch (final IOException e) {
                      throw new RuntimeException(e);
                    }
                  });
        });
    return archivePeriodInDays * templatesWithDatedIndices.size();
  }
}

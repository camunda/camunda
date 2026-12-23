/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.exporter;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

import co.elastic.clients.elasticsearch._types.ElasticsearchException;
import co.elastic.clients.elasticsearch.cluster.ComponentTemplate;
import co.elastic.clients.elasticsearch.core.GetResponse;
import co.elastic.clients.elasticsearch.indices.IndexState;
import co.elastic.clients.elasticsearch.indices.get_index_template.IndexTemplateItem;
import io.camunda.zeebe.exporter.test.ExporterTestConfiguration;
import io.camunda.zeebe.exporter.test.ExporterTestContext;
import io.camunda.zeebe.exporter.test.ExporterTestController;
import io.camunda.zeebe.protocol.record.ImmutableRecord.Builder;
import io.camunda.zeebe.protocol.record.InternalOperationType;
import io.camunda.zeebe.protocol.record.Record;
import io.camunda.zeebe.protocol.record.RecordMetadataDecoder;
import io.camunda.zeebe.protocol.record.RecordValue;
import io.camunda.zeebe.protocol.record.ValueType;
import io.camunda.zeebe.protocol.record.value.ImmutableJobBatchRecordValue;
import io.camunda.zeebe.protocol.record.value.ImmutableJobRecordValue;
import io.camunda.zeebe.protocol.record.value.ImmutableProcessInstanceCreationRecordValue;
import io.camunda.zeebe.protocol.record.value.ImmutableProcessInstanceCreationRuntimeInstructionValue;
import io.camunda.zeebe.protocol.record.value.JobBatchRecordValue;
import io.camunda.zeebe.protocol.record.value.JobRecordValue;
import io.camunda.zeebe.protocol.record.value.ProcessInstanceCreationRecordValue;
import io.camunda.zeebe.protocol.record.value.RuntimeInstructionType;
import io.camunda.zeebe.test.broker.protocol.ProtocolFactory;
import io.camunda.zeebe.test.util.testcontainers.TestSearchContainers;
import io.camunda.zeebe.util.SemanticVersion;
import io.camunda.zeebe.util.VersionUtil;
import java.io.IOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Random;
import java.util.function.Consumer;
import java.util.function.UnaryOperator;
import org.agrona.CloseHelper;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInfo;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.mockito.Mockito;
import org.testcontainers.elasticsearch.ElasticsearchContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/**
 * Tests here should be purely about verifying changes made to Elasticsearch with default
 * configuration. Testing flushing behavior, template configuration, etc., isn't necessary here.
 *
 * <p>Similarly, testing against a secured Elasticsearch, or testing fault tolerance when Elastic is
 * down, should be done elsewhere (e.g. {@link FaultToleranceIT}
 */
@Testcontainers
final class ElasticsearchExporterIT {
  @Container
  private static final ElasticsearchContainer CONTAINER =
      TestSearchContainers.createDefaultElasticsearchContainer()
          .withEnv("action.destructive_requires_name", "false");

  private static ElasticsearchExporterConfiguration config;
  private static ExporterTestController controller;
  private static ElasticsearchExporter exporter;
  private static RecordIndexRouter indexRouter;
  private static TestClient testClient;
  private static ExporterTestContext exporterTestContext;
  private static String previousTestMethod = null;
  // omit authorizations, agent, requestChannelType, requestToolName and the internal operation
  // since they are removed from the records during serialization
  private final ProtocolFactory factory =
      new ProtocolFactory(b -> b.withAuthorizations(Map.of()))
          .registerRandomizer(
              field ->
                  "agent".equals(field.getName())
                      || "requestChannelType".equals(field.getName())
                      || "requestToolName".equals(field.getName()),
              random -> null)
          .registerRandomizer(
              field -> "internalOperationReference".equals(field.getName()),
              random -> RecordMetadataDecoder.internalOperationReferenceNullValue())
          .registerRandomizer(
              field -> "internalOperationType".equals(field.getName()),
              random -> InternalOperationType.UNSPECIFIED.code());

  @BeforeEach
  public void beforeEach(final TestInfo testInfo) {
    // to avoid constantly creating and re-creating indexes/templates
    // we will only delete and re-create after each test method - not have each
    // actual test.  This means the tests using @ParameterizedTest can
    // execute _much_ faster
    final String currentTestMethod = getTestMethod(testInfo);
    if (!currentTestMethod.equals(previousTestMethod)) {
      if (previousTestMethod != null) {
        deletedIndices();
      }
      setup();
      previousTestMethod = currentTestMethod;
    }
  }

  static String getTestMethod(final TestInfo testInfo) {
    return testInfo.getTestClass().orElseThrow()
        + "."
        + testInfo.getTestMethod().orElseThrow().getName();
  }

  static void setup() {
    config = new ElasticsearchExporterConfiguration();

    controller = new ExporterTestController();
    exporter = new ElasticsearchExporter();
    indexRouter = new RecordIndexRouter(config.index);

    config.url = CONTAINER.getHttpHostAddress();
    config.setIncludeEnabledRecords(true);
    config.index.setNumberOfShards(1);
    config.index.setNumberOfReplicas(1);
    config.index.createTemplate = true;
    config.bulk.size = 1; // force flushing on the first record
    // here; enable all indexes that needed during the tests beforehand as they will be created once
    TestSupport.provideValueTypes()
        .forEach(valueType -> TestSupport.setIndexingForValueType(config.index, valueType, true));

    testClient = new TestClient(config, indexRouter);

    exporterTestContext =
        new ExporterTestContext()
            .setConfiguration(new ExporterTestConfiguration<>("elastic", config));
    exporter.configure(exporterTestContext);
    exporter.open(controller);
  }

  static void deletedIndices() {
    testClient.deleteIndices();
    testClient.deleteIndexTemplates();
    testClient.deleteComponentTemplates();
    CloseHelper.quietCloseAll(testClient);
    exporter.close();
  }

  @AfterAll
  static void afterAll() {
    deletedIndices();
    previousTestMethod = null;
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("io.camunda.zeebe.exporter.TestSupport#provideValueTypes")
  void shouldExportRecord(final ValueType valueType) {
    // given
    final var record = generateRecord(valueType);

    // when
    export(record);

    // then
    final var response = testClient.getExportedDocumentFor(record);
    assertThat(response)
        .extracting(GetResponse::index, GetResponse::id, GetResponse::routing, GetResponse::source)
        .containsExactly(
            indexRouter.indexFor(record),
            indexRouter.idFor(record),
            String.valueOf(record.getPartitionId()),
            record);
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("io.camunda.zeebe.exporter.TestSupport#provideValueTypes")
  void shouldSerializeAndIndexUsingImplementationRecordValue(final ValueType valueType) {
    // given - generate implementation record with ALL fields populated
    final var record =
        factory.generateRecordWithImplValue(
            valueType, builder -> builder.withBrokerVersion(VersionUtil.getVersionLowerCase()));

    // when - serialize and export to Elasticsearch
    export(record);

    // then - verify document was indexed successfully
    final var response = testClient.getExportedDocumentFor(record);
    assertThat(response.found()).isTrue();
    assertThat(response.index()).isEqualTo(indexRouter.indexFor(record));
    assertThat(response.id()).isEqualTo(indexRouter.idFor(record));
  }

  @Test
  void shouldExportProcessInstanceCreationRecordWithStubCallActivitiesInstruction() {
    // given
    final ProcessInstanceCreationRecordValue value =
        ImmutableProcessInstanceCreationRecordValue.builder()
            .from(factory.generateObject(ProcessInstanceCreationRecordValue.class))
            .withRuntimeInstructions(
                List.of(
                    ImmutableProcessInstanceCreationRuntimeInstructionValue.builder()
                        .withType(RuntimeInstructionType.STUB_CALL_ACTIVITIES)
                        .withAfterElementId("")
                        .withBpmnProcessIds(List.of("child-a", "child-b"))
                        .build()))
            .build();
    final Record<ProcessInstanceCreationRecordValue> record =
        factory.generateRecord(
            ValueType.PROCESS_INSTANCE_CREATION,
            builder ->
                builder.withValue(value).withBrokerVersion(VersionUtil.getVersionLowerCase()));

    // when
    export(record);

    // then
    final var response = testClient.getExportedDocumentFor(record);
    assertThat(response.source()).isEqualTo(record);
  }

  // both tests below are regression tests for https://github.com/camunda/camunda/issues/4640
  // one option would be to get rid of these and instead have unit tests on the templates themselves
  // where we can guarantee that this field is not indexed, for example

  // regression test for https://github.com/camunda/camunda/issues/4640
  @Test
  void shouldExportJobRecordWithOverlappingCustomHeaders() {
    // given
    final JobRecordValue value =
        ImmutableJobRecordValue.builder()
            .from(factory.generateObject(JobRecordValue.class))
            .withCustomHeaders(Map.of("x", "1", "x.y", "2"))
            .build();
    final Record<JobRecordValue> record =
        factory.generateRecord(
            ValueType.JOB,
            builder ->
                builder.withValue(value).withBrokerVersion(VersionUtil.getVersionLowerCase()));

    // when
    export(record);

    // then
    final var response = testClient.getExportedDocumentFor(record);
    assertThat(response.source()).isEqualTo(record);
  }

  // regression test for https://github.com/camunda/camunda/issues/4640
  @Test
  void shouldExportJobBatchRecordWithOverlappingCustomHeaders() {
    // given
    final JobRecordValue job =
        ImmutableJobRecordValue.builder()
            .from(factory.generateObject(JobRecordValue.class))
            .withCustomHeaders(Map.of("x", "1", "x.y", "2"))
            .build();
    final JobBatchRecordValue value =
        ImmutableJobBatchRecordValue.builder()
            .from(factory.generateObject(JobBatchRecordValue.class))
            .withJobs(Collections.singleton(job))
            .withJobKeys(Collections.singleton(1L))
            .build();
    final Record<JobBatchRecordValue> record =
        factory.generateRecord(
            ValueType.JOB_BATCH,
            builder ->
                builder.withValue(value).withBrokerVersion(VersionUtil.getVersionLowerCase()));

    // when
    export(record);

    // then
    final var response = testClient.getExportedDocumentFor(record);
    assertThat(response.source()).isEqualTo(record);
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("io.camunda.zeebe.exporter.TestSupport#provideValueTypes")
  void shouldPutIndexTemplate(final ValueType valueType) {
    // assuming
    Assumptions.assumeTrue(
        config.shouldIndexValueType(valueType),
        "no template is created because the exporter is configured filter out records of this type");

    // given
    final var record = generateRecord(valueType);
    final var expectedIndexTemplateName =
        indexRouter.indexPrefixForValueType(valueType, VersionUtil.getVersionLowerCase());

    // when - export a single record to enforce installing all index templatesWrapper
    export(record);

    // then
    final var template = testClient.getIndexTemplate(valueType, VersionUtil.getVersionLowerCase());
    assertThat(template)
        .as("should have created index template for value type %s", valueType)
        .isPresent()
        .get()
        .extracting(IndexTemplateItem::name)
        .isEqualTo(expectedIndexTemplateName);
  }

  @Test
  void shouldPutComponentTemplate() {
    // given
    final var record =
        factory.generateRecord(r -> r.withBrokerVersion(VersionUtil.getVersionLowerCase()));

    // when - export a single record to enforce installing all index templatesWrapper
    export(record);

    // then
    final var template = testClient.getComponentTemplate();
    assertThat(template)
        .as("should have created the component template")
        .isPresent()
        .get()
        .extracting(ComponentTemplate::name)
        .isEqualTo(config.index.prefix + "-" + VersionUtil.getVersionLowerCase());
  }

  @ParameterizedTest(name = "{0} - version={1}")
  @MethodSource(
      "io.camunda.zeebe.exporter.TestSupport#provideValueTypesWithCurrentAndPreviousVersions")
  void shouldExportOnlyRequiredRecords(final ValueType valueType, final String version) {
    // given
    config.setIncludeEnabledRecords(false);
    exporter.configure(exporterTestContext);
    exporter.open(controller);

    final var record = generateRecord(valueType, version);

    // when
    export(record);

    // then
    if (valueType == ValueType.PROCESS_INSTANCE
        || valueType == ValueType.PROCESS
        || valueType == ValueType.VARIABLE
        || valueType == ValueType.INCIDENT
        || valueType == ValueType.USER_TASK
        || valueType == ValueType.DEPLOYMENT
        || valueType == ValueType.JOB
        || valueType == ValueType.AGENT_INSTANCE
        || valueType == ValueType.AGENT_DEFINITION) {
      final var response = testClient.getExportedDocumentFor(record);
      assertThat(response)
          .extracting(GetResponse::index, GetResponse::id, GetResponse::routing)
          .containsExactly(
              indexRouter.indexFor(record),
              indexRouter.idFor(record),
              String.valueOf(record.getPartitionId()));
    } else {
      assertThatThrownBy(() -> testClient.getExportedDocumentFor(record))
          .isInstanceOf(ElasticsearchException.class)
          .hasMessageContaining("no such index [%s]".formatted(indexRouter.indexFor(record)));
    }
  }

  private boolean export(final Record<?> record) {
    exporter.export(record);
    return true;
  }

  private <T extends RecordValue> Record<T> generateRecord(
      final ValueType valueType, final String version) {
    return factory.generateRecord(valueType, r -> r.withBrokerVersion(version));
  }

  private <T extends RecordValue> Record<T> generateRecord(final ValueType valueType) {
    return generateRecord(valueType, VersionUtil.getVersionLowerCase());
  }

  private <T extends RecordValue> Record<T> generateSupportedRecord(
      final UnaryOperator<Builder<T>> modifier) {
    final var supportedTypes = TestSupport.provideValueTypes().toList();

    return factory.generateRecord(
        supportedTypes.get(new Random().nextInt(supportedTypes.size())), modifier);
  }

  @Nested
  final class IndexSettingsTest {
    @Test
    void shouldAddIndexLifecycleSettingsToExistingIndicesOnRerunWhenRetentionIsEnabled() {
      // given
      configureExporter(false);
      final var record1 = generateRecord(ValueType.JOB);

      // when
      export(record1);

      // then
      final var index1 = indexRouter.indexFor(record1);
      var response1 = testClient.getIndexSettings(index1);

      assertIndexSettingsHasNoLifecyclePolicy(response1);

      /* Tests when retention is later enabled all indices should have lifecycle policy */
      // given
      configureExporter(true);
      final var record2 = generateRecord(ValueType.JOB);

      // when
      export(record2);

      // then
      final var index2 = indexRouter.indexFor(record2);
      final var response2 = testClient.getIndexSettings(index2);
      assertIndexSettingsHasLifecyclePolicy(response2);

      response1 = testClient.getIndexSettings(index1);
      assertIndexSettingsHasLifecyclePolicy(response1);
    }

    @Test
    void shouldRemoveIndexLifecycleSettingsFromExistingIndicesOnRerunWhenRetentionIsDisabled() {
      // given
      configureExporter(true);
      final var record1 = generateRecord(ValueType.JOB);

      // when
      export(record1);

      // then
      final var index1 = indexRouter.indexFor(record1);
      var response1 = testClient.getIndexSettings(index1);
      assertIndexSettingsHasLifecyclePolicy(response1);

      /* Tests when retention is later disabled all indices should not have a lifecycle policy */
      // given
      configureExporter(false);
      final var record2 = generateRecord(ValueType.JOB);

      // when
      export(record2);

      // then
      final var index2 = indexRouter.indexFor(record2);
      final var response2 = testClient.getIndexSettings(index2);
      assertIndexSettingsHasNoLifecyclePolicy(response2);

      response1 = testClient.getIndexSettings(index1);
      assertIndexSettingsHasNoLifecyclePolicy(response1);
    }

    @Test
    void shouldPreserveExistingLifecyclePolicyWhenManagePolicyIsDisabled() {
      // given retention is enabled and a record is exported so the policy is set
      configureExporter(true);
      final var record1 = generateRecord(ValueType.JOB);
      export(record1);

      final var index1 = indexRouter.indexFor(record1);
      var response1 = testClient.getIndexSettings(index1);
      assertIndexSettingsHasLifecyclePolicy(response1);

      // when retention is disabled but the exporter is told not to manage policies
      configureExporter(
          config -> {
            config.retention.setEnabled(false);
            config.retention.setManagePolicy(false);
          });
      final var record2 = generateRecord(ValueType.JOB);
      export(record2);

      // then the pre-existing policy must remain on the existing index
      response1 = testClient.getIndexSettings(index1);
      assertIndexSettingsHasLifecyclePolicy(response1);
    }

    /**
     * Default timeout for elasticsearch `PUT /<target>/_settings` is 30 seconds.
     *
     * <p>500 records each has a shard and a replica means 1000 shards, which is the maximum open
     * shards in a one node cluster
     */
    @Test
    void shouldNotTimeoutWhenUpdatingLifecyclePolicyForExistingIndices() {
      // given
      configureExporter(false);
      final var records = new ArrayList<Record<RecordValue>>();
      // using 498 here as we will export one more record after (1 main shard, 1 replica)
      final int limit = 498;
      for (int i = 0; i < limit; i++) {
        final var record = generateRecord(ValueType.JOB);
        records.add(record);
        export(record);
      }
      // when
      configureExporter(true);
      final var record2 = generateRecord(ValueType.JOB);
      // when
      await("New record is exported, and existing indices are updated")
          .atMost(Duration.ofSeconds(30))
          .until(() -> export(record2));

      // then
      final var index2 = indexRouter.indexFor(record2);
      final var response2 = testClient.getIndexSettings(index2);
      assertIndexSettingsHasLifecyclePolicy(response2);

      for (final var record : records) {
        final var index = indexRouter.indexFor(record);
        final var response = testClient.getIndexSettings(index);

        assertIndexSettingsHasLifecyclePolicy(response);
      }
    }

    @Test
    void shouldExportRecordOfNewerVersionToIndexOfOwnVersion() {
      // given
      configureExporter(false);
      final var version = SemanticVersion.parse(VersionUtil.getVersionLowerCase()).orElseThrow();
      final var newerVersion = version.major() + "." + (version.minor() + 1) + ".0";
      final var newerRecord =
          factory.generateRecord(ValueType.JOB, r -> r.withBrokerVersion(newerVersion));

      // when
      await("Record of a newer version is exported")
          .atMost(Duration.ofSeconds(30))
          .until(() -> export(newerRecord));

      // then
      final var document = testClient.getExportedDocumentFor(newerRecord);
      assertThat(document.index())
          .contains("_" + SemanticVersion.withoutPreReleaseSuffix(VersionUtil.getVersion()) + "_");
      assertThat(testClient.getIndexTemplate(ValueType.JOB, newerVersion)).isEmpty();
    }

    @Test
    void shouldExportRecordToIndexSpecifiedByRecordBrokerVersion() {
      configureExporter(false);
      final var oldRecord =
          factory.generateRecord(ValueType.JOB, r -> r.withBrokerVersion("8.6.0"));

      try (final var mockVersion =
          Mockito.mockStatic(VersionUtil.class, Mockito.CALLS_REAL_METHODS)) {
        mockVersion.when(VersionUtil::getVersionLowerCase).thenReturn("8.7.0");

        await("New record is exported, and existing indices are updated")
            .atMost(Duration.ofSeconds(30))
            .until(() -> export(oldRecord));
      }

      final var document = testClient.getExportedDocumentFor(oldRecord);
      assertThat(document.index().contains(oldRecord.getBrokerVersion())).isTrue();
    }

    @Test
    void shouldSetIndexTemplatePriorityFromConfiguration() {
      // given
      final int priority = 100;
      configureExporter(config -> config.index.setTemplatePriority(priority));
      final var record = generateRecord(ValueType.JOB);

      // when
      export(record);

      // then
      final var template =
          testClient.getIndexTemplate(ValueType.JOB, VersionUtil.getVersionLowerCase());
      assertThat(template)
          .as("should have created index template for value type %s", ValueType.JOB)
          .isPresent()
          .get()
          .extracting(item -> item.indexTemplate().priority())
          .isEqualTo((long) priority);
    }

    @Test
    void shouldSetIndexTemplateWithDefaultPriorityWhenNotSetInConfiguration() {
      // given
      configureExporter(config -> {});
      final var record = generateRecord(ValueType.JOB);

      // when
      export(record);

      // then
      final var template =
          testClient.getIndexTemplate(ValueType.JOB, VersionUtil.getVersionLowerCase());
      assertThat(template)
          .as("should have created index template for value type %s", ValueType.JOB)
          .isPresent()
          .get()
          .extracting(item -> item.indexTemplate().priority())
          .isEqualTo(20L); // default priority is 20
    }

    private void configureExporter(final boolean retentionEnabled) {
      configureExporter(config -> config.retention.setEnabled(retentionEnabled));
    }

    private void configureExporter(
        final Consumer<ElasticsearchExporterConfiguration> configurator) {
      configurator.accept(config);
      exporter.close();
      exporter.configure(exporterTestContext);
      exporter.open(controller);
    }

    @Test
    void shouldExportToCorrectIndexWithElasticsearchNotReachable() throws IOException {

      // given
      final var currentPort = CONTAINER.getFirstMappedPort();
      CONTAINER.stop();
      Awaitility.await().until(() -> !CONTAINER.isRunning());

      final var record = generateSupportedRecord(r -> r.withBrokerVersion("8.6.0"));

      try (final var mockVersion =
          Mockito.mockStatic(VersionUtil.class, Mockito.CALLS_REAL_METHODS)) {
        mockVersion.when(VersionUtil::getVersionLowerCase).thenReturn("8.6.0");
        configureExporter(false);

        assertThatThrownBy(() -> export(record));
      }

      CONTAINER
          .withEnv("discovery.type", "single-node")
          .setPortBindings(List.of(currentPort + ":9200"));
      CONTAINER.start();
      Awaitility.await().until(CONTAINER::isRunning);

      // when
      final var record2 = generateSupportedRecord(r -> r.withBrokerVersion("8.7.0"));

      try (final var mockVersion =
          Mockito.mockStatic(VersionUtil.class, Mockito.CALLS_REAL_METHODS)) {
        mockVersion.when(VersionUtil::getVersionLowerCase).thenReturn("8.7.0");
        configureExporter(false);

        export(record);
        export(record2);
      }

      // then

      // If the templates are not created then the dynamically created indices will not have an
      // alias versus with a template as the template defines an alias.
      final var firstRecordIndexName = indexRouter.indexFor(record);
      final var firstRecordIndexAliases =
          testClient
              .getEsClient()
              .indices()
              .get(r -> r.index(firstRecordIndexName))
              .indices()
              .get(firstRecordIndexName)
              .aliases();
      assertThat(firstRecordIndexAliases.size()).isEqualTo(1);
      assertThat(firstRecordIndexName).contains("8.6.0");

      final var secondRecordIndexName = indexRouter.indexFor(record2);
      final var secondRecordIndexAliases =
          testClient
              .getEsClient()
              .indices()
              .get(r -> r.index(secondRecordIndexName))
              .indices()
              .get(secondRecordIndexName)
              .aliases();
      assertThat(secondRecordIndexAliases.size()).isEqualTo(1);
      assertThat(secondRecordIndexName).contains("8.7.0");
    }

    private void assertIndexSettingsHasLifecyclePolicy(final Optional<IndexState> indexState) {
      assertThat(indexState)
          .as("should have found the index")
          .isPresent()
          .get()
          .extracting(IndexState::settings)
          .as("should have settings")
          .isNotNull()
          .extracting(s -> s.index())
          .as("should have index settings")
          .isNotNull()
          .extracting(s -> s.lifecycle())
          .as("should have lifecycle config")
          .isNotNull()
          .extracting(l -> l.name())
          .isEqualTo(config.retention.getPolicyName());
    }

    private static void assertIndexSettingsHasNoLifecyclePolicy(
        final Optional<IndexState> indexState) {
      assertThat(indexState)
          .as("should have found the index")
          .isPresent()
          .get()
          .extracting(IndexState::settings)
          .as("should have settings")
          .isNotNull()
          .satisfies(
              settings -> {
                final var indexSettings = settings.index();
                if (indexSettings != null) {
                  assertThat(indexSettings.lifecycle())
                      .as("Lifecycle policy should not be configured")
                      .isNull();
                }
              });
    }
  }
}

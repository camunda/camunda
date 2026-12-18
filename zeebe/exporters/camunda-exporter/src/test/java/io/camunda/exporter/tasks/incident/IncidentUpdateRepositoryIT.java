/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.exporter.tasks.incident;

import static io.camunda.search.test.utils.SearchDBExtension.INCIDENT_IDX_PREFIX;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.camunda.exporter.ExporterMetadata;
import io.camunda.exporter.adapters.ClientAdapter;
import io.camunda.exporter.config.ExporterConfiguration;
import io.camunda.exporter.exceptions.PersistenceException;
import io.camunda.exporter.handlers.PostImporterQueueFromIncidentHandler;
import io.camunda.exporter.index.TargetIndex;
import io.camunda.exporter.metrics.CamundaExporterMetrics;
import io.camunda.exporter.notifier.IncidentNotifier;
import io.camunda.exporter.tasks.incident.IncidentUpdateRepository.ActiveIncident;
import io.camunda.exporter.tasks.incident.IncidentUpdateRepository.Document;
import io.camunda.exporter.tasks.incident.IncidentUpdateRepository.IncidentBulkUpdate;
import io.camunda.exporter.tasks.incident.IncidentUpdateRepository.IncidentDocument;
import io.camunda.exporter.tasks.incident.IncidentUpdateRepository.NonIncidentBulkUpdate;
import io.camunda.exporter.tasks.incident.IncidentUpdateRepository.ProcessInstanceDocument;
import io.camunda.search.schema.SearchEngineClient;
import io.camunda.search.schema.config.IndexConfiguration;
import io.camunda.search.test.utils.SearchDBExtension;
import io.camunda.webapps.operate.TreePath;
import io.camunda.webapps.schema.descriptors.IndexDescriptor;
import io.camunda.webapps.schema.descriptors.template.FlowNodeInstanceTemplate;
import io.camunda.webapps.schema.descriptors.template.IncidentTemplate;
import io.camunda.webapps.schema.descriptors.template.ListViewTemplate;
import io.camunda.webapps.schema.descriptors.template.OperationTemplate;
import io.camunda.webapps.schema.descriptors.template.PostImporterQueueTemplate;
import io.camunda.webapps.schema.entities.flownode.FlowNodeInstanceEntity;
import io.camunda.webapps.schema.entities.incident.IncidentEntity;
import io.camunda.webapps.schema.entities.incident.IncidentState;
import io.camunda.webapps.schema.entities.listview.FlowNodeInstanceForListViewEntity;
import io.camunda.webapps.schema.entities.listview.ListViewJoinRelation;
import io.camunda.webapps.schema.entities.listview.ProcessInstanceForListViewEntity;
import io.camunda.webapps.schema.entities.operation.OperationEntity;
import io.camunda.webapps.schema.entities.operation.OperationState;
import io.camunda.webapps.schema.entities.operation.OperationType;
import io.camunda.webapps.schema.entities.post.PostImporterActionType;
import io.camunda.webapps.schema.entities.post.PostImporterQueueEntity;
import io.camunda.zeebe.exporter.api.ExporterException;
import io.camunda.zeebe.protocol.record.intent.IncidentIntent;
import io.camunda.zeebe.protocol.record.value.StorageOrdinalRelated;
import io.camunda.zeebe.test.util.junit.RegressionTest;
import java.io.IOException;
import java.time.Duration;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executors;
import java.util.function.Consumer;
import java.util.stream.LongStream;
import java.util.stream.Stream;
import org.assertj.core.api.InstanceOfAssertFactories;
import org.assertj.core.groups.Tuple;
import org.awaitility.Awaitility;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AutoClose;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledIfSystemProperty;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.EnumSource.Mode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.testcontainers.junit.jupiter.Testcontainers;

@SuppressWarnings("resource")
@Testcontainers
@DisabledIfSystemProperty(
    named = SearchDBExtension.TEST_INTEGRATION_OPENSEARCH_AWS_URL,
    matches = "^(?=\\s*\\S).*$",
    disabledReason = "Excluding from AWS OS IT CI")
abstract class IncidentUpdateRepositoryIT {
  public static final int PARTITION_ID = 1;
  private static final Logger LOGGER = LoggerFactory.getLogger(IncidentUpdateRepositoryIT.class);
  private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(5);
  protected final PostImporterQueueTemplate postImporterQueueTemplate;
  protected final IncidentTemplate incidentTemplate;
  protected final ListViewTemplate listViewTemplate;
  protected final FlowNodeInstanceTemplate flowNodeInstanceTemplate;
  protected final OperationTemplate operationTemplate;
  @AutoClose private final ClientAdapter clientAdapter;
  private final SearchEngineClient engineClient;

  protected IncidentUpdateRepositoryIT(final String databaseUrl, final boolean isElastic) {
    final var config = new ExporterConfiguration();
    final var indexPrefix = INCIDENT_IDX_PREFIX + UUID.randomUUID();
    config.getConnect().setIndexPrefix(indexPrefix);
    config.getConnect().setUrl(databaseUrl);
    config.getConnect().setType(isElastic ? "elasticsearch" : "opensearch");

    clientAdapter = ClientAdapter.of(config.getConnect());
    engineClient = clientAdapter.getSearchEngineClient();

    postImporterQueueTemplate = new PostImporterQueueTemplate(indexPrefix, isElastic);
    incidentTemplate = new IncidentTemplate(indexPrefix, isElastic);
    listViewTemplate = new ListViewTemplate(indexPrefix, isElastic);
    flowNodeInstanceTemplate = new FlowNodeInstanceTemplate(indexPrefix, isElastic);
    operationTemplate = new OperationTemplate(indexPrefix, isElastic);
  }

  @BeforeEach
  void beforeEach() {
    Stream.of(
            postImporterQueueTemplate,
            incidentTemplate,
            listViewTemplate,
            flowNodeInstanceTemplate,
            operationTemplate)
        .forEach(
            template -> engineClient.createIndexTemplate(template, new IndexConfiguration(), true));
  }

  protected abstract IncidentUpdateRepository createRepository();

  protected abstract void refresh(String index) throws IOException;

  protected abstract <T> Collection<T> search(
      final String index, final String field, final List<String> terms, final Class<T> documentType)
      throws IOException;

  /**
   * Runs an <em>unrouted</em> search (as the incident consumer does) and returns, for each matching
   * hit, its id together with the {@code _routing} value it was stored with (null when the document
   * was indexed without routing). Used to assert that entries are persisted with routing by
   * partition id.
   */
  protected abstract Collection<RoutedDocument> searchWithRouting(
      final String index, final String field, final List<String> terms) throws IOException;

  /**
   * Asserts, for backends that support it, that the entries for {@code routing} physically
   * co-locate on a single shard: a routed search for that value is served by exactly one shard and
   * still returns all {@code expectedHits} matching documents. Only Elasticsearch implements this;
   * the OpenSearch client does not expose the shard statistics needed, so there it is a no-op and
   * co-location is instead relied upon as the guaranteed "same routing value maps to the same
   * shard" invariant.
   */
  protected void assertRoutedEntriesAreColocatedOnSingleShard(
      final String index, final String routing, final String field, final int expectedHits)
      throws IOException {
    // no-op by default (see javadoc)
  }

  private IncidentEntity newIncident(final long key) {
    final var incident = new IncidentEntity();
    final var id = String.valueOf(key);

    incident.setState(IncidentState.PENDING);
    incident.setId(id);
    incident.setKey(key);
    incident.setProcessInstanceKey(key);
    incident.setFlowNodeInstanceKey(key);
    incident.setFlowNodeId(id);
    incident.setPartitionId(PARTITION_ID);
    incident.setErrorMessage("failure");

    return incident;
  }

  private void indexIncident(final IncidentEntity incident) throws PersistenceException {
    final var batchRequest = clientAdapter.createBatchRequest();
    batchRequest.add(TargetIndex.mainIndex(incidentTemplate.getFullQualifiedName()), incident);
    batchRequest.executeWithRefresh();
  }

  private PostImporterQueueEntity newPendingUpdate() {
    return new PostImporterQueueEntity()
        .setActionType(PostImporterActionType.INCIDENT)
        .setIntent(IncidentIntent.CREATED.name())
        .setKey(1L)
        .setPartitionId(PARTITION_ID)
        .setProcessInstanceKey(1L)
        .setPosition(1L);
  }

  private void setupIncidentUpdates(final long fromPosition, final long toPosition)
      throws PersistenceException {
    setupIncidentUpdates(fromPosition, toPosition, ignored -> {});
  }

  private void setupIncidentUpdates(
      final long fromPosition,
      final long toPosition,
      final Consumer<PostImporterQueueEntity> modifier)
      throws PersistenceException {
    final var updates =
        LongStream.rangeClosed(fromPosition, toPosition)
            .mapToObj(position -> newPendingUpdate().setPosition(position).setKey(position))
            .peek(modifier)
            .toList();
    final var batchRequest = clientAdapter.createBatchRequest();
    updates.forEach(
        e ->
            batchRequest.add(
                TargetIndex.mainIndex(postImporterQueueTemplate.getFullQualifiedName()), e));
    batchRequest.executeWithRefresh();
  }

  private PostImporterQueueEntity pendingUpdate(
      final @Nullable Integer ordinal, final long key, final long position) {
    return newPendingUpdate().setStorageOrdinal(ordinal).setKey(key).setPosition(position);
  }

  /**
   * Indexes each entry the way the exporter does: entries without an ordinal, or with the main
   * index ordinal, go to the main queue index; all others go to their own ordinal index.
   */
  private void indexPendingUpdates(final PostImporterQueueEntity... entries)
      throws PersistenceException {
    final var batchRequest = clientAdapter.createBatchRequest();
    for (final var entry : entries) {
      final var ordinal = entry.getStorageOrdinal();
      final var target =
          ordinal == null || ordinal == StorageOrdinalRelated.MAIN_INDEX
              ? TargetIndex.mainIndex(postImporterQueueTemplate.getFullQualifiedName())
              : TargetIndex.ordinalIndex(postImporterQueueTemplate.getFullQualifiedName(), ordinal);
      batchRequest.add(target, entry);
    }
    batchRequest.executeWithRefresh();
  }

  protected record RoutedDocument(String id, String routing) {}

  @DisabledIfSystemProperty(
      named = SearchDBExtension.TEST_INTEGRATION_OPENSEARCH_AWS_URL,
      matches = "^(?=\\s*\\S).*$",
      disabledReason = "Excluding from AWS OS IT CI")
  @Nested
  final class GetIncidentDocumentsTest {
    @Test
    void shouldReturnEmptyMap() {
      // given
      final var repository = createRepository();

      // when
      final var documents = repository.getIncidentDocuments(List.of("1"));

      // then
      assertThat(documents)
          .succeedsWithin(REQUEST_TIMEOUT)
          .asInstanceOf(InstanceOfAssertFactories.collection(IncidentDocument.class))
          .isEmpty();
    }

    @Test
    void shouldReturnIncidentDocuments() throws PersistenceException {
      // given
      final var repository = createRepository();
      final var expected = createIncident(1L);
      createIncident(2L);

      // when
      final var documents = repository.getIncidentDocuments(List.of("1"));

      // then
      assertThat(documents)
          .succeedsWithin(REQUEST_TIMEOUT)
          .asInstanceOf(InstanceOfAssertFactories.collection(IncidentDocument.class))
          .hasSize(1)
          .contains(new IncidentDocument("1", incidentTemplate.getFullQualifiedName(), expected));
    }

    @RegressionTest("https://github.com/camunda/camunda/issues/25968")
    void shouldReturnMoreThanOnePage() throws PersistenceException {
      // given
      final var repository = createRepository();
      final List<String> ids = new ArrayList<>();
      final List<IncidentDocument> expected = new ArrayList<>();
      for (int i = 0; i < 20; i++) {
        final var id = String.valueOf(i);
        final var entity = createIncident(i);
        ids.add(id);
        expected.add(new IncidentDocument(id, incidentTemplate.getFullQualifiedName(), entity));
      }

      // when
      final var documents = repository.getIncidentDocuments(ids);

      // then
      assertThat(documents)
          .succeedsWithin(REQUEST_TIMEOUT)
          .asInstanceOf(InstanceOfAssertFactories.collection(IncidentDocument.class))
          .hasSize(20)
          .containsExactlyInAnyOrderElementsOf(expected);
    }

    private IncidentEntity createIncident(final long key) throws PersistenceException {
      final var incident = newIncident(key);

      indexIncident(incident);
      return incident;
    }
  }

  @DisabledIfSystemProperty(
      named = SearchDBExtension.TEST_INTEGRATION_OPENSEARCH_AWS_URL,
      matches = "^(?=\\s*\\S).*$",
      disabledReason = "Excluding from AWS OS IT CI")
  @Nested
  final class GetPendingIncidentsBatchTest {
    @Test
    void shouldMatchAllIncidentIntentsToIncidentState() {
      final var repository = createRepository();

      for (final var intent : IncidentIntent.values()) {
        setupIncidentUpdates(1, 2, e -> e.setIntent(intent.name()).setKey((long) intent.value()));
      }

      final var newIncidentStates =
          repository
              .getPendingIncidentsBatch(IncidentQueueState.of(1L), IncidentIntent.values().length)
              .toCompletableFuture()
              .join()
              .newIncidentStates();

      for (final var intent : IncidentIntent.values()) {
        final var matchingIncidentState = newIncidentStates.get((long) intent.value());
        assertThat(matchingIncidentState).isNotNull();
        assertThat(matchingIncidentState).isEqualTo(IncidentState.createFrom(intent.name()));
      }
    }

    @Test
    void shouldGetOnlyNewUpdatesByPosition() throws PersistenceException {
      // given
      final var repository = createRepository();
      setupIncidentUpdates(1, 2);

      // when
      final var batch = repository.getPendingIncidentsBatch(IncidentQueueState.of(1L), 10);

      // then
      assertThat(batch)
          .succeedsWithin(REQUEST_TIMEOUT)
          .extracting(
              PendingIncidentUpdateBatch::highestPosition,
              PendingIncidentUpdateBatch::newIncidentStates)
          .containsExactly(2L, Map.of(2L, IncidentState.ACTIVE));
    }

    @Test
    void shouldKeepOnlyLatestUpdatePerKey() throws PersistenceException {
      // given
      final var repository = createRepository();
      setupIncidentUpdates(
          1,
          2L,
          e ->
              e.setKey(1L)
                  .setIntent(
                      e.getPosition() == 2
                          ? IncidentIntent.RESOLVED.name()
                          : IncidentIntent.CREATED.name()));

      // when
      final var batch = repository.getPendingIncidentsBatch(IncidentQueueState.of(1L), 10);

      // then
      assertThat(batch)
          .succeedsWithin(REQUEST_TIMEOUT)
          .returns(2L, PendingIncidentUpdateBatch::highestPosition)
          .extracting(PendingIncidentUpdateBatch::newIncidentStates)
          .asInstanceOf(InstanceOfAssertFactories.map(Long.class, IncidentState.class))
          .hasSize(1)
          .containsEntry(1L, IncidentState.RESOLVED);
    }

    @Test
    void shouldGetUpdates() throws PersistenceException {
      // given - incident 1 is resolved, incident 2 is created
      final var repository = createRepository();
      setupIncidentUpdates(
          1,
          2,
          e ->
              e.setIntent(
                  e.getKey() == 1
                      ? IncidentIntent.RESOLVED.name()
                      : IncidentIntent.CREATED.name()));

      // when
      final var batch = repository.getPendingIncidentsBatch(IncidentQueueState.none(), 10);

      // then
      assertThat(batch)
          .succeedsWithin(REQUEST_TIMEOUT)
          .extracting(PendingIncidentUpdateBatch::newIncidentStates)
          .asInstanceOf(InstanceOfAssertFactories.map(Long.class, IncidentState.class))
          .hasSize(2)
          .containsEntry(1L, IncidentState.RESOLVED)
          .containsEntry(2L, IncidentState.ACTIVE);
    }

    @Test
    void shouldGetByPartitionId() throws PersistenceException {
      // given - incident 1 on partition 1, incident 2 on partition 2
      final var repository = createRepository();
      setupIncidentUpdates(1, 2, e -> e.setPartitionId(Math.toIntExact(e.getKey())));

      // when
      final var batch = repository.getPendingIncidentsBatch(IncidentQueueState.none(), 10);

      // then
      assertThat(batch)
          .succeedsWithin(REQUEST_TIMEOUT)
          .extracting(
              PendingIncidentUpdateBatch::highestPosition,
              PendingIncidentUpdateBatch::newIncidentStates)
          .containsExactly(1L, Map.of(1L, IncidentState.ACTIVE));
    }

    @Test
    void shouldReturnEmptyBatch() {
      // given
      final var repository = createRepository();

      // when
      final var batch = repository.getPendingIncidentsBatch(IncidentQueueState.none(), 10);

      // then
      assertThat(batch)
          .succeedsWithin(REQUEST_TIMEOUT)
          .extracting(
              PendingIncidentUpdateBatch::highestPosition,
              PendingIncidentUpdateBatch::highestStorageOrdinalPositions,
              PendingIncidentUpdateBatch::newIncidentStates)
          .containsExactly(null, Collections.emptyMap(), Collections.emptyMap());
    }

    @Test
    void shouldUpdateLastIncidentUpdatePositionEvenIfBatchMakesNoUpdates() {
      // given
      final var metadata = new ExporterMetadata(new ObjectMapper());
      final var repository = createRepository();

      final var incidentNotifier = mock(IncidentNotifier.class);
      when(incidentNotifier.notifyAsync(anyList()))
          .thenReturn(CompletableFuture.completedFuture(null));

      // this is the expected state of the incident after the pending incident update
      final var sparseTree = "PI_1/FN_1/FNI_1";
      final var incident = newIncident(1L).setState(IncidentState.ACTIVE).setTreePath(sparseTree);
      indexIncident(incident);

      final var incidentUpdatePosition = 1L;
      setupIncidentUpdates(incidentUpdatePosition, incidentUpdatePosition);

      engineClient.createIndex(listViewTemplate, new IndexConfiguration());
      engineClient.createIndex(flowNodeInstanceTemplate, new IndexConfiguration());

      Awaitility.await()
          .until(
              () ->
                  engineClient.indexExists(listViewTemplate.getFullQualifiedName())
                      && engineClient.indexExists(flowNodeInstanceTemplate.getFullQualifiedName()));

      try (final var executor = Executors.newSingleThreadScheduledExecutor()) {
        // when
        final var incidentUpdateTask =
            new IncidentUpdateTask(
                metadata,
                repository,
                true,
                100,
                executor,
                incidentNotifier,
                mock(CamundaExporterMetrics.class),
                LOGGER);

        incidentUpdateTask.execute().toCompletableFuture().join();

        // then
        Awaitility.await()
            .until(
                () ->
                    metadata.getIncidentQueueState().getFromPositionOrStart()
                        == incidentUpdatePosition);
      }
    }
  }

  // Keys and positions are unique across all entries: keys because the batch keeps only the
  // latest update per key, positions because log positions are unique per partition regardless
  // of ordinal.
  @DisabledIfSystemProperty(
      named = SearchDBExtension.TEST_INTEGRATION_OPENSEARCH_AWS_URL,
      matches = "^(?=\\s*\\S).*$",
      disabledReason = "Excluding from AWS OS IT CI")
  @Nested
  final class GetPendingIncidentsBatchWithOrdinalsTest {
    private static final @Nullable Integer NO_ORDINAL = null;
    private static final int ORDINAL = 3;
    private static final int OTHER_ORDINAL = 7;

    @Test
    void shouldFindUpdatesFromUnknownOrdinal() throws PersistenceException {
      // given - ORDINAL is not in the queue state, and its entries sit below the main position
      final var repository = createRepository();
      indexPendingUpdates(
          pendingUpdate(ORDINAL, 31L, 2L),
          pendingUpdate(ORDINAL, 32L, 3L),
          pendingUpdate(NO_ORDINAL, 1L, 4L),
          pendingUpdate(NO_ORDINAL, 2L, 6L));

      // when
      final var batch = repository.getPendingIncidentsBatch(IncidentQueueState.of(5L), 10);

      // then
      assertThat(batch)
          .succeedsWithin(REQUEST_TIMEOUT)
          .extracting(b -> b.newIncidentStates().keySet())
          .asInstanceOf(InstanceOfAssertFactories.collection(Long.class))
          .containsExactlyInAnyOrder(31L, 32L, 2L);
    }

    @Test
    void shouldUseFromPositionOfKnownOrdinal() throws PersistenceException {
      // given - the main position is lower than ORDINAL's, so falling back to it would
      // wrongly return ORDINAL's entries at positions 2 and 4
      final var repository = createRepository();
      indexPendingUpdates(
          pendingUpdate(ORDINAL, 31L, 2L),
          pendingUpdate(ORDINAL, 32L, 4L),
          pendingUpdate(ORDINAL, 33L, 5L),
          pendingUpdate(ORDINAL, 34L, 6L),
          pendingUpdate(NO_ORDINAL, 1L, 3L),
          pendingUpdate(NO_ORDINAL, 2L, 7L));

      // when
      final var batch =
          repository.getPendingIncidentsBatch(IncidentQueueState.of(1L, Map.of(ORDINAL, 4L)), 10);

      // then
      assertThat(batch)
          .succeedsWithin(REQUEST_TIMEOUT)
          .extracting(b -> b.newIncidentStates().keySet())
          .asInstanceOf(InstanceOfAssertFactories.collection(Long.class))
          .containsExactlyInAnyOrder(33L, 34L, 1L, 2L);
    }

    @Test
    void shouldNotApplyOrdinalPositionToMainIndex() throws PersistenceException {
      // given - ORDINAL's position is lower than the main one, so applying it to the main
      // index would wrongly return the main entry at position 2
      final var repository = createRepository();
      indexPendingUpdates(
          pendingUpdate(NO_ORDINAL, 1L, 2L),
          pendingUpdate(NO_ORDINAL, 2L, 6L),
          pendingUpdate(ORDINAL, 31L, 7L));

      // when
      final var batch =
          repository.getPendingIncidentsBatch(IncidentQueueState.of(5L, Map.of(ORDINAL, 1L)), 10);

      // then
      assertThat(batch)
          .succeedsWithin(REQUEST_TIMEOUT)
          .extracting(b -> b.newIncidentStates().keySet())
          .asInstanceOf(InstanceOfAssertFactories.collection(Long.class))
          .containsExactlyInAnyOrder(2L, 31L);
    }

    @Test
    void shouldTreatExplicitMainOrdinalAsMainIndex() throws PersistenceException {
      // given - entries explicitly marked with the main index ordinal must use the main
      // position, not be picked up from the start by the unknown ordinal clause
      final var repository = createRepository();
      indexPendingUpdates(
          pendingUpdate(StorageOrdinalRelated.MAIN_INDEX, 1L, 2L),
          pendingUpdate(NO_ORDINAL, 2L, 3L),
          pendingUpdate(StorageOrdinalRelated.MAIN_INDEX, 3L, 6L));

      // when
      final var batch = repository.getPendingIncidentsBatch(IncidentQueueState.of(5L), 10);

      // then
      assertThat(batch)
          .succeedsWithin(REQUEST_TIMEOUT)
          .returns(6L, PendingIncidentUpdateBatch::highestPosition)
          .returns(Map.of(), PendingIncidentUpdateBatch::highestStorageOrdinalPositions)
          .extracting(b -> b.newIncidentStates().keySet())
          .asInstanceOf(InstanceOfAssertFactories.collection(Long.class))
          .containsExactly(3L);
    }

    @Test
    void shouldReturnHighestPositionPerOrdinal() throws PersistenceException {
      // given - the storage ordinal of each entry has to be read back for its position to be
      // tracked separately from the main index
      final var repository = createRepository();
      indexPendingUpdates(
          pendingUpdate(NO_ORDINAL, 1L, 2L),
          pendingUpdate(ORDINAL, 31L, 3L),
          pendingUpdate(OTHER_ORDINAL, 71L, 4L),
          pendingUpdate(ORDINAL, 32L, 5L),
          pendingUpdate(NO_ORDINAL, 2L, 6L));

      // when
      final var batch = repository.getPendingIncidentsBatch(IncidentQueueState.none(), 10);

      // then
      assertThat(batch)
          .succeedsWithin(REQUEST_TIMEOUT)
          .returns(6L, PendingIncidentUpdateBatch::highestPosition)
          .returns(
              Map.of(ORDINAL, 5L, OTHER_ORDINAL, 4L),
              PendingIncidentUpdateBatch::highestStorageOrdinalPositions);
    }

    @Test
    void shouldNotReturnMainPositionWhenOnlyOrdinalEntriesArePending() throws PersistenceException {
      // given
      final var repository = createRepository();
      indexPendingUpdates(pendingUpdate(ORDINAL, 31L, 3L), pendingUpdate(ORDINAL, 32L, 5L));

      // when
      final var batch = repository.getPendingIncidentsBatch(IncidentQueueState.none(), 10);

      // then
      assertThat(batch)
          .succeedsWithin(REQUEST_TIMEOUT)
          .returns(null, PendingIncidentUpdateBatch::highestPosition)
          .returns(Map.of(ORDINAL, 5L), PendingIncidentUpdateBatch::highestStorageOrdinalPositions);
    }

    @Test
    void shouldCombineKnownUnknownAndMainEntries() throws PersistenceException {
      // given - main known at 10, ORDINAL known at 4, OTHER_ORDINAL unknown
      final var repository = createRepository();
      indexPendingUpdates(
          pendingUpdate(NO_ORDINAL, 1L, 9L),
          pendingUpdate(NO_ORDINAL, 2L, 11L),
          pendingUpdate(ORDINAL, 31L, 3L),
          pendingUpdate(ORDINAL, 32L, 5L),
          pendingUpdate(OTHER_ORDINAL, 71L, 2L));
      final var queueState = IncidentQueueState.of(10L, Map.of(ORDINAL, 4L));

      // when
      final var batch = repository.getPendingIncidentsBatch(queueState, 10);
      final var count = repository.getCountOfPendingIncidentUpdates(queueState);

      // then
      assertThat(batch)
          .succeedsWithin(REQUEST_TIMEOUT)
          .returns(11L, PendingIncidentUpdateBatch::highestPosition)
          .returns(
              Map.of(ORDINAL, 5L, OTHER_ORDINAL, 2L),
              PendingIncidentUpdateBatch::highestStorageOrdinalPositions)
          .extracting(b -> b.newIncidentStates().keySet())
          .asInstanceOf(InstanceOfAssertFactories.collection(Long.class))
          .containsExactlyInAnyOrder(2L, 32L, 71L);
      assertThat(count).succeedsWithin(REQUEST_TIMEOUT).isEqualTo(3);
    }
  }

  @DisabledIfSystemProperty(
      named = SearchDBExtension.TEST_INTEGRATION_OPENSEARCH_AWS_URL,
      matches = "^(?=\\s*\\S).*$",
      disabledReason = "Excluding from AWS OS IT CI")
  @Nested
  final class GetCountOfPendingIncidentUpdatesTest {

    @Test
    void shouldGetCountsByPosition() throws PersistenceException {
      // given
      final var repository = createRepository();
      setupIncidentUpdates(1, 3);

      // when
      final var countStart = repository.getCountOfPendingIncidentUpdates(IncidentQueueState.none());
      final var countPos1 = repository.getCountOfPendingIncidentUpdates(IncidentQueueState.of(1L));
      final var countPos2 = repository.getCountOfPendingIncidentUpdates(IncidentQueueState.of(2L));
      final var countPos3 = repository.getCountOfPendingIncidentUpdates(IncidentQueueState.of(3L));
      final var countPos4 = repository.getCountOfPendingIncidentUpdates(IncidentQueueState.of(4L));

      // then
      assertThat(countStart).succeedsWithin(REQUEST_TIMEOUT).isEqualTo(3);
      assertThat(countPos1).succeedsWithin(REQUEST_TIMEOUT).isEqualTo(2);
      assertThat(countPos2).succeedsWithin(REQUEST_TIMEOUT).isEqualTo(1);
      assertThat(countPos3).succeedsWithin(REQUEST_TIMEOUT).isEqualTo(0);
      assertThat(countPos4).succeedsWithin(REQUEST_TIMEOUT).isEqualTo(0);
    }
  }

  @DisabledIfSystemProperty(
      named = SearchDBExtension.TEST_INTEGRATION_OPENSEARCH_AWS_URL,
      matches = "^(?=\\s*\\S).*$",
      disabledReason = "Excluding from AWS OS IT CI")
  @Nested
  final class PendingIncidentWatermarkSkipRegressionIT {
    // The queue index is created with multiple shards (as in production) and with auto-refresh
    // disabled so the tests, rather than the search engine, decide exactly when a written entry
    // becomes searchable. This lets us deterministically reproduce a refresh-skew: at search time a
    // lower-position entry is not yet visible while a higher-position entry is, which is what a
    // lagging shard produces for the consumer. This test verifies the fix for
    // https://github.com/camunda/camunda/issues/56117 end to end: the repository force-refreshes
    // the queue write index before each batch read, so the lagging lower entry becomes visible and
    // is no longer skipped by the forward-only cursor, and its incident is not left stuck PENDING.
    private static final int QUEUE_SHARDS = 3;
    private static final long LOWER_POSITION = 1L;
    private static final long HIGHER_POSITION = 2L;
    private static final long LOWER_KEY = 1L;
    private static final long HIGHER_KEY = 2L;

    @RegressionTest("https://github.com/camunda/camunda/issues/56117")
    void shouldNotLeaveIncidentPendingWhenLowerPositionEntryLags() throws Exception {
      // given - two pending incidents, one per queue entry
      final var metadata = new ExporterMetadata(new ObjectMapper());
      final var repository = createRepository();
      final var incidentNotifier = mock(IncidentNotifier.class);
      when(incidentNotifier.notifyAsync(anyList()))
          .thenReturn(CompletableFuture.completedFuture(null));

      indexIncident(newIncident(LOWER_KEY));
      indexIncident(newIncident(HIGHER_KEY));

      // the task queries the list-view and flow-node indices, so they must exist
      engineClient.createIndex(listViewTemplate, new IndexConfiguration());
      engineClient.createIndex(flowNodeInstanceTemplate, new IndexConfiguration());
      Awaitility.await()
          .until(
              () ->
                  engineClient.indexExists(listViewTemplate.getFullQualifiedName())
                      && engineClient.indexExists(flowNodeInstanceTemplate.getFullQualifiedName()));

      // the higher-position entry is written and refreshed first, so it is searchable...
      createQueueIndexWithManualRefreshOnly();
      indexPendingUpdate(HIGHER_KEY, HIGHER_POSITION, true);
      // ...while the lower-position entry is written without a refresh, so it stays invisible,
      // exactly as a lagging shard would present it to the consumer at search time
      indexPendingUpdate(LOWER_KEY, LOWER_POSITION, false);

      // precondition - a plain search does not see the lagging lower entry; this is the per-shard
      // refresh skew that previously made the cursor advance past it and skip it forever
      Awaitility.await()
          .pollDelay(Duration.ofSeconds(2))
          .atMost(Duration.ofSeconds(3))
          .pollInterval(Duration.ofSeconds(1))
          .untilAsserted(
              () -> {
                assertThat(
                        search(
                            postImporterQueueTemplate.getFullQualifiedName(),
                            PostImporterQueueTemplate.KEY,
                            List.of(String.valueOf(HIGHER_KEY)),
                            PostImporterQueueEntity.class))
                    .hasSize(1);
                assertThat(
                        search(
                            postImporterQueueTemplate.getFullQualifiedName(),
                            PostImporterQueueTemplate.KEY,
                            List.of(String.valueOf(LOWER_KEY)),
                            PostImporterQueueEntity.class))
                    .isEmpty();
              });

      try (final var executor = Executors.newSingleThreadScheduledExecutor()) {
        final var task =
            new IncidentUpdateTask(
                metadata,
                repository,
                // apply with a sparse tree path so the batch processes without the process
                // instances being present in the list view
                true,
                100,
                executor,
                incidentNotifier,
                mock(CamundaExporterMetrics.class),
                LOGGER,
                // shorten the missing-data backoff vs. the default 5s; must be a whole second since
                // uncheckedThreadSleep passes the sub-second remainder to Thread.sleep's nanos arg
                Duration.ofSeconds(1));

        // when - a single run reads the batch; the repository force-refreshes the queue write index
        // first, so the lagging lower entry is visible and processed alongside the higher one
        task.execute().toCompletableFuture().join();
        Awaitility.await()
            .until(
                () -> metadata.getIncidentQueueState().getFromPositionOrStart() == HIGHER_POSITION);

        // then - both incidents transition out of PENDING; the lower one is not skipped
        final var incidents =
            search(
                incidentTemplate.getFullQualifiedName(),
                IncidentTemplate.KEY,
                List.of(String.valueOf(LOWER_KEY), String.valueOf(HIGHER_KEY)),
                IncidentEntity.class);
        assertThat(incidents)
            .hasSize(2)
            .allSatisfy(
                incident -> assertThat(incident.getState()).isEqualTo(IncidentState.ACTIVE));
        assertThat(metadata.getIncidentQueueState().getFromPositionOrStart())
            .isEqualTo(HIGHER_POSITION);
      }
    }

    private void createQueueIndexWithManualRefreshOnly() {
      final var config = new IndexConfiguration();
      config.setNumberOfShards(QUEUE_SHARDS);
      config.setNumberOfReplicas(0);
      // -1 disables periodic refresh: documents only become searchable on an explicit refresh
      config.setRefreshInterval("-1");
      engineClient.createIndex(postImporterQueueTemplate, config);
    }

    private void indexPendingUpdate(final long key, final long position, final boolean refresh)
        throws PersistenceException {
      final var entry =
          new PostImporterQueueEntity()
              .setActionType(PostImporterActionType.INCIDENT)
              .setIntent(IncidentIntent.CREATED.name())
              .setKey(key)
              .setPartitionId(PARTITION_ID)
              .setProcessInstanceKey(key)
              .setPosition(position);
      final var batchRequest = clientAdapter.createBatchRequest();
      batchRequest.add(
          TargetIndex.mainIndex(postImporterQueueTemplate.getFullQualifiedName()), entry);
      if (refresh) {
        batchRequest.executeWithRefresh();
      } else {
        batchRequest.execute();
      }
    }
  }

  @DisabledIfSystemProperty(
      named = SearchDBExtension.TEST_INTEGRATION_OPENSEARCH_AWS_URL,
      matches = "^(?=\\s*\\S).*$",
      disabledReason = "Excluding from AWS OS IT CI")
  @Nested
  final class PostImporterQueueRoutingIT {
    // The queue index is created with multiple shards, as in production. The handler routes each
    // entry by its partition id, so all entries of a single partition share the same routing value
    // and therefore co-locate on a single shard. That co-location is what removes the cross-shard
    // refresh skew of https://github.com/camunda/camunda/issues/56117 by construction: within one
    // shard a search can never observe a higher position without also seeing all lower positions.
    // This test verifies the write side end to end via the real handler: entries are persisted with
    // routing == partition id, and the incident consumer's unrouted read still sees them.
    private static final int QUEUE_SHARDS = 3;
    private static final int OTHER_PARTITION_ID = 2;

    @RegressionTest("https://github.com/camunda/camunda/issues/56117")
    void shouldRouteEntriesByPartitionIdAndKeepThemReadableByUnroutedConsumer() throws Exception {
      // given - a multi-shard queue index and the real handler writing into it
      createQueueIndexWithShards();
      final var handler =
          new PostImporterQueueFromIncidentHandler(
              postImporterQueueTemplate.getFullQualifiedName());
      final var batchRequest = clientAdapter.createBatchRequest();
      final var index = TargetIndex.mainIndex(handler.getIndexName());
      // when - the handler flushes several entries for two partitions across many positions
      // partition 1 (the consumer's partition): positions 1..5, keys 1..5
      for (long position = 1; position <= 5; position++) {
        handler.flush(index, newQueueEntry(position, position, PARTITION_ID), batchRequest);
      }
      // partition 2: positions 1..3, keys offset so they do not collide with partition 1
      for (long position = 1; position <= 3; position++) {
        handler.flush(
            index, newQueueEntry(100 + position, position, OTHER_PARTITION_ID), batchRequest);
      }
      batchRequest.executeWithRefresh();

      // then - every entry is stored with routing equal to its partition id, so a partition's
      // entries share a routing value and co-locate on a single shard
      assertThat(
              searchWithRouting(
                  postImporterQueueTemplate.getFullQualifiedName(),
                  PostImporterQueueTemplate.PARTITION_ID,
                  List.of(String.valueOf(PARTITION_ID))))
          .hasSize(5)
          .allSatisfy(doc -> assertThat(doc.routing()).isEqualTo(String.valueOf(PARTITION_ID)));
      assertThat(
              searchWithRouting(
                  postImporterQueueTemplate.getFullQualifiedName(),
                  PostImporterQueueTemplate.PARTITION_ID,
                  List.of(String.valueOf(OTHER_PARTITION_ID))))
          .hasSize(3)
          .allSatisfy(
              doc -> assertThat(doc.routing()).isEqualTo(String.valueOf(OTHER_PARTITION_ID)));

      // and (Elasticsearch only) - the partition's entries physically co-locate: a routed search is
      // served by a single shard and still returns all of the partition's entries
      assertRoutedEntriesAreColocatedOnSingleShard(
          postImporterQueueTemplate.getFullQualifiedName(),
          String.valueOf(PARTITION_ID),
          PostImporterQueueTemplate.PARTITION_ID,
          5);

      // and - the consumer's unrouted read still sees the routed entries of its partition and
      // advances the watermark to the highest position without skipping any
      final var repository = createRepository();
      final var batch =
          repository
              .getPendingIncidentsBatch(IncidentQueueState.none(), 10)
              .toCompletableFuture()
              .join();
      assertThat(batch.highestPosition()).isEqualTo(5L);
      assertThat(batch.newIncidentStates())
          .containsOnlyKeys(1L, 2L, 3L, 4L, 5L)
          .allSatisfy((key, state) -> assertThat(state).isEqualTo(IncidentState.ACTIVE));
    }

    private PostImporterQueueEntity newQueueEntry(
        final long key, final long position, final int partitionId) {
      return new PostImporterQueueEntity()
          .setId(key + "-" + IncidentIntent.CREATED)
          .setActionType(PostImporterActionType.INCIDENT)
          .setIntent(IncidentIntent.CREATED.name())
          .setKey(key)
          .setPartitionId(partitionId)
          .setProcessInstanceKey(key)
          .setPosition(position);
    }

    private void createQueueIndexWithShards() {
      final var config = new IndexConfiguration();
      config.setNumberOfShards(QUEUE_SHARDS);
      config.setNumberOfReplicas(0);
      engineClient.createIndex(postImporterQueueTemplate, config);
    }
  }

  @DisabledIfSystemProperty(
      named = SearchDBExtension.TEST_INTEGRATION_OPENSEARCH_AWS_URL,
      matches = "^(?=\\s*\\S).*$",
      disabledReason = "Excluding from AWS OS IT CI")
  @Nested
  final class BulkUpdateIT {
    @Test
    void shouldReportError() {
      // given
      final var repository = createRepository();
      final var bulk = new IncidentBulkUpdate();

      // when
      bulk.incidentRequests()
          .add(IncidentUpdate.id("2").index("doesn't-exist").state(IncidentState.ACTIVE).build());
      final var result = repository.bulkUpdate(bulk);

      // then
      assertThat(result)
          .failsWithin(REQUEST_TIMEOUT)
          .withThrowableThat()
          .withRootCauseExactlyInstanceOf(ExporterException.class)
          .withMessageContaining("Failed to update 1 item(s)");
    }

    @Test
    void shouldBulkUpdateIncidents() throws PersistenceException, IOException {
      // given
      final var repository = createRepository();
      final var bulk = new IncidentBulkUpdate();
      final var batchRequest = clientAdapter.createBatchRequest();
      batchRequest.addWithId(
          TargetIndex.mainIndex(incidentTemplate.getFullQualifiedName()),
          "1",
          new IncidentEntity()
              .setKey(1)
              .setState(IncidentState.PENDING)
              .setErrorMessage("failure"));
      batchRequest.addWithId(
          TargetIndex.mainIndex(incidentTemplate.getFullQualifiedName()),
          "2",
          new IncidentEntity().setKey(2).setState(IncidentState.ACTIVE).setErrorMessage("failure"));
      batchRequest.executeWithRefresh();

      // when
      bulk.incidentRequests()
          .add(
              IncidentUpdate.id("1")
                  .index(incidentTemplate.getFullQualifiedName())
                  .state(IncidentState.ACTIVE)
                  .build());
      bulk.incidentRequests()
          .add(
              IncidentUpdate.id("2")
                  .index(incidentTemplate.getFullQualifiedName())
                  .state(IncidentState.RESOLVED)
                  .build());
      final var result = repository.bulkUpdate(bulk);

      // then
      assertThat(result).succeedsWithin(REQUEST_TIMEOUT);
      final var incidents =
          search(
              incidentTemplate.getFullQualifiedName(),
              IncidentTemplate.KEY,
              List.of("1", "2"),
              IncidentEntity.class);
      assertThat(incidents)
          .hasSize(2)
          .extracting(IncidentEntity::getKey, IncidentEntity::getState)
          .containsExactlyInAnyOrder(
              Tuple.tuple(1L, IncidentState.ACTIVE), Tuple.tuple(2L, IncidentState.RESOLVED));
    }

    @Test
    void shouldBulkUpdateListView() throws PersistenceException, IOException {
      // given
      final var repository = createRepository();
      final var bulk = new NonIncidentBulkUpdate();
      final var batchRequest = clientAdapter.createBatchRequest();
      batchRequest.addWithId(
          TargetIndex.mainIndex(listViewTemplate.getFullQualifiedName()),
          "1",
          new ProcessInstanceForListViewEntity().setKey(1).setIncident(false));
      batchRequest.addWithId(
          TargetIndex.mainIndex(listViewTemplate.getFullQualifiedName()),
          "2",
          new ProcessInstanceForListViewEntity().setKey(2).setIncident(true));
      batchRequest.executeWithRefresh();

      // when
      bulk.listViewRequests()
          .add(
              ListViewInstanceUpdate.id("1")
                  .index(listViewTemplate.getFullQualifiedName())
                  .routing("1")
                  .hasIncident(true)
                  .build());
      bulk.listViewRequests()
          .add(
              ListViewInstanceUpdate.id("2")
                  .index(listViewTemplate.getFullQualifiedName())
                  .routing("2")
                  .hasIncident(false)
                  .build());
      final var result = repository.bulkUpdate(bulk);

      // then
      assertThat(result).succeedsWithin(REQUEST_TIMEOUT);

      refresh(listViewTemplate.getFullQualifiedName());

      final var processInstances =
          search(
              listViewTemplate.getFullQualifiedName(),
              ListViewTemplate.PROCESS_INSTANCE_KEY,
              List.of("1", "2"),
              ProcessInstanceForListViewEntity.class);
      assertThat(processInstances)
          .hasSize(2)
          .extracting(
              ProcessInstanceForListViewEntity::getKey,
              ProcessInstanceForListViewEntity::isIncident)
          .containsExactlyInAnyOrder(Tuple.tuple(1L, true), Tuple.tuple(2L, false));
    }

    @Test
    void shouldBulkUpdateFlowNodeInstances() throws PersistenceException, IOException {
      // given
      final var repository = createRepository();
      final var bulk = new NonIncidentBulkUpdate();
      final var batchRequest = clientAdapter.createBatchRequest();
      batchRequest.addWithId(
          TargetIndex.mainIndex(flowNodeInstanceTemplate.getFullQualifiedName()),
          "1",
          new FlowNodeInstanceEntity().setKey(1).setIncident(false));
      batchRequest.addWithId(
          TargetIndex.mainIndex(flowNodeInstanceTemplate.getFullQualifiedName()),
          "2",
          new FlowNodeInstanceEntity().setKey(2).setIncident(false));
      batchRequest.executeWithRefresh();

      // when
      bulk.flowNodeInstanceRequests()
          .add(
              FlowNodeInstanceUpdate.id("1")
                  .index(flowNodeInstanceTemplate.getFullQualifiedName())
                  .hasIncident(true)
                  .build());
      bulk.flowNodeInstanceRequests()
          .add(
              FlowNodeInstanceUpdate.id("2")
                  .index(flowNodeInstanceTemplate.getFullQualifiedName())
                  .hasIncident(false)
                  .build());
      final var result = repository.bulkUpdate(bulk);

      // then
      assertThat(result).succeedsWithin(REQUEST_TIMEOUT);

      refresh(flowNodeInstanceTemplate.getFullQualifiedName());

      final var flowNodes =
          search(
              flowNodeInstanceTemplate.getFullQualifiedName(),
              FlowNodeInstanceTemplate.KEY,
              List.of("1", "2"),
              FlowNodeInstanceEntity.class);
      assertThat(flowNodes)
          .hasSize(2)
          .extracting(FlowNodeInstanceEntity::getKey, FlowNodeInstanceEntity::isIncident)
          .containsExactlyInAnyOrder(Tuple.tuple(1L, true), Tuple.tuple(2L, false));
    }
  }

  @DisabledIfSystemProperty(
      named = SearchDBExtension.TEST_INTEGRATION_OPENSEARCH_AWS_URL,
      matches = "^(?=\\s*\\S).*$",
      disabledReason = "Excluding from AWS OS IT CI")
  @Nested
  final class AnalyzeTreePathIT {
    @Test
    void shouldAnalyzeTreePath() {
      // given
      final var repository = createRepository();
      final var treePath =
          new TreePath()
              .startTreePath(1)
              .appendFlowNode("call")
              .appendFlowNodeInstance(2)
              .appendProcessInstance(3)
              .appendFlowNode("task")
              .appendFlowNodeInstance(4)
              .toString();
      engineClient.createIndex(listViewTemplate, new IndexConfiguration());

      // when
      final var terms = repository.analyzeTreePath(treePath);

      // then
      assertThat(terms)
          .succeedsWithin(REQUEST_TIMEOUT)
          .asInstanceOf(InstanceOfAssertFactories.list(String.class))
          .containsExactlyInAnyOrder(
              "PI_1",
              "PI_1/FN_call",
              "PI_1/FN_call/FNI_2",
              "PI_1/FN_call/FNI_2/PI_3",
              "PI_1/FN_call/FNI_2/PI_3/FN_task",
              "PI_1/FN_call/FNI_2/PI_3/FN_task/FNI_4");
    }

    @Test
    void shouldAnalyzeTreePathWhenHavingDatedIndices() {
      // given
      final var repository = createRepository();
      final var treePath =
          new TreePath()
              .startTreePath(1)
              .appendFlowNode("call")
              .appendFlowNodeInstance(2)
              .appendProcessInstance(3)
              .appendFlowNode("task")
              .appendFlowNodeInstance(4)
              .toString();
      engineClient.createIndex(listViewTemplate, new IndexConfiguration());
      engineClient.createIndex(createDatedIndex(listViewTemplate), new IndexConfiguration());

      // when
      final var terms = repository.analyzeTreePath(treePath);

      // then
      assertThat(terms)
          .succeedsWithin(REQUEST_TIMEOUT)
          .asInstanceOf(InstanceOfAssertFactories.list(String.class))
          .containsExactlyInAnyOrder(
              "PI_1",
              "PI_1/FN_call",
              "PI_1/FN_call/FNI_2",
              "PI_1/FN_call/FNI_2/PI_3",
              "PI_1/FN_call/FNI_2/PI_3/FN_task",
              "PI_1/FN_call/FNI_2/PI_3/FN_task/FNI_4");
    }

    private IndexDescriptor createDatedIndex(final IndexDescriptor source) {
      final LocalDate date = LocalDate.now().minusDays(1);
      final DateTimeFormatter formatter = DateTimeFormatter.ofPattern("yyyy-MM-dd");
      final String suffix = date.format(formatter);
      return new IndexDescriptor() {
        @Override
        public String getFullQualifiedName() {
          return source.getFullQualifiedName() + "-" + suffix;
        }

        @Override
        public String getAlias() {
          return source.getAlias();
        }

        @Override
        public String getIndexName() {
          return getFullQualifiedName() + "alias";
        }

        @Override
        public String getComponentName() {
          return source.getComponentName();
        }

        @Override
        public String getMappingsClasspathFilename() {
          return source.getMappingsClasspathFilename();
        }

        @Override
        public String getAllVersionsIndexNameRegexPattern() {
          return getFullQualifiedName() + "*";
        }

        @Override
        public String getIndexNameWithoutVersion() {
          return source.getIndexNameWithoutVersion();
        }

        @Override
        public String getVersion() {
          return source.getVersion();
        }
      };
    }
  }

  @DisabledIfSystemProperty(
      named = SearchDBExtension.TEST_INTEGRATION_OPENSEARCH_AWS_URL,
      matches = "^(?=\\s*\\S).*$",
      disabledReason = "Excluding from AWS OS IT CI")
  @Nested
  final class WasProcessInstanceDeletedIT {
    @Test
    void shouldReturnNotDeletedIfDifferentKey() throws PersistenceException {
      // given
      final var repository = createRepository();
      final var batchRequest = clientAdapter.createBatchRequest();
      batchRequest.add(
          TargetIndex.mainIndex(operationTemplate.getFullQualifiedName()),
          new OperationEntity()
              .setProcessInstanceKey(2L)
              .setType(OperationType.DELETE_PROCESS_INSTANCE)
              .setState(OperationState.COMPLETED));
      batchRequest.executeWithRefresh();

      // when
      final var wasDeleted = repository.deletedProcessInstances(Set.of(1L));

      // then
      assertThat(wasDeleted).succeedsWithin(REQUEST_TIMEOUT).isEqualTo(Set.of());
    }

    @Test
    void shouldReturnNotDeletedIfDifferentType() throws PersistenceException {
      // given
      final var repository = createRepository();
      final var batchRequest = clientAdapter.createBatchRequest();
      batchRequest.add(
          TargetIndex.mainIndex(operationTemplate.getFullQualifiedName()),
          new OperationEntity()
              .setProcessInstanceKey(2L)
              .setType(OperationType.CANCEL_PROCESS_INSTANCE)
              .setState(OperationState.COMPLETED));
      batchRequest.executeWithRefresh();

      // when
      final var wasDeleted = repository.deletedProcessInstances(Set.of(1L));

      // then
      assertThat(wasDeleted).succeedsWithin(REQUEST_TIMEOUT).isEqualTo(Set.of());
    }

    @ParameterizedTest
    @EnumSource(
        value = OperationState.class,
        names = {"SENT", "COMPLETED"},
        mode = Mode.EXCLUDE)
    void shouldReturnNotDeletedIfDifferentState(final OperationState state)
        throws PersistenceException {
      // given
      final var repository = createRepository();
      final var batchRequest = clientAdapter.createBatchRequest();
      batchRequest.add(
          TargetIndex.mainIndex(operationTemplate.getFullQualifiedName()),
          new OperationEntity()
              .setProcessInstanceKey(1L)
              .setType(OperationType.DELETE_PROCESS_INSTANCE)
              .setState(state));
      batchRequest.executeWithRefresh();

      // when
      final var wasDeleted = repository.deletedProcessInstances(Set.of());

      // then
      assertThat(wasDeleted).succeedsWithin(REQUEST_TIMEOUT).isEqualTo(Set.of());
    }

    @ParameterizedTest
    @EnumSource(
        value = OperationState.class,
        names = {"SENT", "COMPLETED"},
        mode = Mode.INCLUDE)
    void shouldReturnDeleted(final OperationState state) throws PersistenceException {
      // given
      final var repository = createRepository();
      final var batchRequest = clientAdapter.createBatchRequest();
      batchRequest.add(
          TargetIndex.mainIndex(operationTemplate.getFullQualifiedName()),
          new OperationEntity()
              .setProcessInstanceKey(1L)
              .setType(OperationType.DELETE_PROCESS_INSTANCE)
              .setState(state));
      batchRequest.executeWithRefresh();

      // when
      final var wasDeleted = repository.deletedProcessInstances(Set.of(1L));

      // then
      assertThat(wasDeleted).succeedsWithin(REQUEST_TIMEOUT).isEqualTo(Set.of(1L));
    }
  }

  @DisabledIfSystemProperty(
      named = SearchDBExtension.TEST_INTEGRATION_OPENSEARCH_AWS_URL,
      matches = "^(?=\\s*\\S).*$",
      disabledReason = "Excluding from AWS OS IT CI")
  @Nested
  final class GetFlowNodesInListViewIT {
    @Test
    void shouldGetFlowNodes() throws PersistenceException {
      // given
      final var repository = createRepository();
      final var batchRequest = clientAdapter.createBatchRequest();
      batchRequest.addWithRouting(
          TargetIndex.mainIndex(listViewTemplate.getFullQualifiedName()),
          createFlowNodeInstance(ListViewTemplate.ACTIVITIES_JOIN_RELATION).setId("1"),
          "0");
      batchRequest.addWithRouting(
          TargetIndex.mainIndex(listViewTemplate.getFullQualifiedName()),
          createFlowNodeInstance(ListViewTemplate.ACTIVITIES_JOIN_RELATION).setId("2"),
          "0");
      batchRequest.executeWithRefresh();

      // when
      final var flowNodes = repository.getFlowNodesInListView(List.of("1", "2"));

      // then
      assertThat(flowNodes)
          .succeedsWithin(REQUEST_TIMEOUT)
          .asInstanceOf(InstanceOfAssertFactories.collection(Document.class))
          .containsExactlyInAnyOrder(
              new Document("1", listViewTemplate.getFullQualifiedName()),
              new Document("2", listViewTemplate.getFullQualifiedName()));
    }

    @Test
    void shouldNotGetNonFlowNodes() throws PersistenceException {
      // given
      final var repository = createRepository();
      final var batchRequest = clientAdapter.createBatchRequest();
      batchRequest.addWithRouting(
          TargetIndex.mainIndex(listViewTemplate.getFullQualifiedName()),
          createFlowNodeInstance(ListViewTemplate.ACTIVITIES_JOIN_RELATION).setId("1"),
          "0");
      batchRequest.addWithRouting(
          TargetIndex.mainIndex(listViewTemplate.getFullQualifiedName()),
          createFlowNodeInstance(ListViewTemplate.PROCESS_INSTANCE_JOIN_RELATION).setId("2"),
          "0");
      batchRequest.executeWithRefresh();

      // when
      final var flowNodes = repository.getFlowNodesInListView(List.of("1", "2"));

      // then
      assertThat(flowNodes)
          .succeedsWithin(REQUEST_TIMEOUT)
          .asInstanceOf(InstanceOfAssertFactories.collection(Document.class))
          .containsExactly(new Document("1", listViewTemplate.getFullQualifiedName()));
    }

    @Test
    void shouldNotGetFlowNodesWithOtherKeys() throws PersistenceException {
      // given
      final var repository = createRepository();
      final var batchRequest = clientAdapter.createBatchRequest();
      batchRequest.addWithRouting(
          TargetIndex.mainIndex(listViewTemplate.getFullQualifiedName()),
          createFlowNodeInstance(ListViewTemplate.ACTIVITIES_JOIN_RELATION).setId("1"),
          "0");
      batchRequest.addWithRouting(
          TargetIndex.mainIndex(listViewTemplate.getFullQualifiedName()),
          createFlowNodeInstance(ListViewTemplate.ACTIVITIES_JOIN_RELATION).setId("2"),
          "0");
      batchRequest.executeWithRefresh();

      // when
      final var flowNodes = repository.getFlowNodesInListView(List.of("1"));

      // then
      assertThat(flowNodes)
          .succeedsWithin(REQUEST_TIMEOUT)
          .asInstanceOf(InstanceOfAssertFactories.collection(Document.class))
          .containsExactly(new Document("1", listViewTemplate.getFullQualifiedName()));
    }

    private FlowNodeInstanceForListViewEntity createFlowNodeInstance(final String joinRelation) {
      final var entity = new FlowNodeInstanceForListViewEntity();
      entity.setJoinRelation(new ListViewJoinRelation(joinRelation).setParent(0L));
      return entity;
    }
  }

  @DisabledIfSystemProperty(
      named = SearchDBExtension.TEST_INTEGRATION_OPENSEARCH_AWS_URL,
      matches = "^(?=\\s*\\S).*$",
      disabledReason = "Excluding from AWS OS IT CI")
  @Nested
  final class GetFlowNodeInstancesIT {
    @Test
    void shouldGetFlowNodes() throws PersistenceException {
      // given
      final var repository = createRepository();
      final var batchRequest = clientAdapter.createBatchRequest();
      batchRequest.addWithId(
          TargetIndex.mainIndex(flowNodeInstanceTemplate.getFullQualifiedName()),
          "1",
          new FlowNodeInstanceEntity());
      batchRequest.addWithId(
          TargetIndex.mainIndex(flowNodeInstanceTemplate.getFullQualifiedName()),
          "2",
          new FlowNodeInstanceEntity());
      batchRequest.executeWithRefresh();

      // when
      final var flowNodes = repository.getFlowNodeInstances(List.of("1", "2"));

      // then
      assertThat(flowNodes)
          .succeedsWithin(REQUEST_TIMEOUT)
          .asInstanceOf(InstanceOfAssertFactories.collection(Document.class))
          .containsExactlyInAnyOrder(
              new Document("1", flowNodeInstanceTemplate.getFullQualifiedName()),
              new Document("2", flowNodeInstanceTemplate.getFullQualifiedName()));
    }

    @Test
    void shouldNotGetFlowNodesWithOtherKeys() throws PersistenceException {
      // given
      final var repository = createRepository();
      final var batchRequest = clientAdapter.createBatchRequest();
      batchRequest.addWithId(
          TargetIndex.mainIndex(flowNodeInstanceTemplate.getFullQualifiedName()),
          "1",
          new FlowNodeInstanceEntity());
      batchRequest.addWithId(
          TargetIndex.mainIndex(flowNodeInstanceTemplate.getFullQualifiedName()),
          "2",
          new FlowNodeInstanceEntity());
      batchRequest.executeWithRefresh();

      // when
      final var flowNodes = repository.getFlowNodeInstances(List.of("1"));

      // then
      assertThat(flowNodes)
          .succeedsWithin(REQUEST_TIMEOUT)
          .asInstanceOf(InstanceOfAssertFactories.collection(Document.class))
          .containsExactly(new Document("1", flowNodeInstanceTemplate.getFullQualifiedName()));
    }
  }

  @DisabledIfSystemProperty(
      named = SearchDBExtension.TEST_INTEGRATION_OPENSEARCH_AWS_URL,
      matches = "^(?=\\s*\\S).*$",
      disabledReason = "Excluding from AWS OS IT CI")
  @Nested
  final class GetActiveIncidentsTest {
    @Test
    void shouldGetActiveIncidentsWithSharedPath() throws PersistenceException {
      // given
      final var repository = createRepository();
      final var batchRequest = clientAdapter.createBatchRequest();
      batchRequest.addWithId(
          TargetIndex.mainIndex(incidentTemplate.getFullQualifiedName()),
          "7",
          newIncident(7).setState(IncidentState.ACTIVE).setTreePath("PI_1/FNI_2"));
      batchRequest.addWithId(
          TargetIndex.mainIndex(incidentTemplate.getFullQualifiedName()),
          "8",
          newIncident(8).setState(IncidentState.ACTIVE).setTreePath("PI_1/FNI_2/PI_3/FNI_4"));
      batchRequest.addWithId(
          TargetIndex.mainIndex(incidentTemplate.getFullQualifiedName()),
          "9",
          newIncident(9).setState(IncidentState.ACTIVE).setTreePath("PI_5/FNI_6"));
      batchRequest.executeWithRefresh();

      // when
      final var incidents = repository.getActiveIncidentsByTreePaths(List.of("PI_1"));

      // then
      assertThat(incidents)
          .succeedsWithin(Duration.ofSeconds(10))
          .asInstanceOf(InstanceOfAssertFactories.collection(ActiveIncident.class))
          .containsExactlyInAnyOrder(
              new ActiveIncident("8", "PI_1/FNI_2/PI_3/FNI_4"),
              new ActiveIncident("7", "PI_1/FNI_2"));
    }

    @Test
    void shouldNotReturnInactiveIncidents() throws PersistenceException {
      // given
      final var repository = createRepository();
      final var batchRequest = clientAdapter.createBatchRequest();
      batchRequest.addWithId(
          TargetIndex.mainIndex(incidentTemplate.getFullQualifiedName()),
          "7",
          newIncident(7).setState(IncidentState.ACTIVE).setTreePath("PI_1/FNI_2"));
      batchRequest.addWithId(
          TargetIndex.mainIndex(incidentTemplate.getFullQualifiedName()),
          "8",
          newIncident(8).setState(IncidentState.PENDING).setTreePath("PI_1/FNI_3"));
      batchRequest.addWithId(
          TargetIndex.mainIndex(incidentTemplate.getFullQualifiedName()),
          "9",
          newIncident(9).setState(IncidentState.RESOLVED).setTreePath("PI_1/FNI_4"));
      batchRequest.executeWithRefresh();

      // when
      final var incidents = repository.getActiveIncidentsByTreePaths(List.of("PI_1"));

      // then
      assertThat(incidents)
          .succeedsWithin(Duration.ofSeconds(10))
          .asInstanceOf(InstanceOfAssertFactories.collection(ActiveIncident.class))
          .containsExactlyInAnyOrder(new ActiveIncident("7", "PI_1/FNI_2"));
    }

    @Test
    void shouldGetActiveIncidents() throws PersistenceException {
      // given
      final var repository = createRepository();
      final var batchRequest = clientAdapter.createBatchRequest();
      batchRequest.addWithId(
          TargetIndex.mainIndex(incidentTemplate.getFullQualifiedName()),
          "7",
          newIncident(7).setState(IncidentState.ACTIVE).setTreePath("PI_1/FNI_2/PI_7"));
      batchRequest.addWithId(
          TargetIndex.mainIndex(incidentTemplate.getFullQualifiedName()),
          "8",
          newIncident(8).setState(IncidentState.ACTIVE).setTreePath("PI_3/FNI_4"));
      batchRequest.addWithId(
          TargetIndex.mainIndex(incidentTemplate.getFullQualifiedName()),
          "9",
          newIncident(9).setState(IncidentState.ACTIVE).setTreePath("PI_5/FNI_6"));
      batchRequest.executeWithRefresh();

      // when
      final var incidents =
          repository.getActiveIncidentsByTreePaths(List.of("PI_1/FNI_2", "PI_3/FNI_4"));

      // then
      assertThat(incidents)
          .succeedsWithin(Duration.ofSeconds(10))
          .asInstanceOf(InstanceOfAssertFactories.collection(ActiveIncident.class))
          .containsExactlyInAnyOrder(
              new ActiveIncident("8", "PI_3/FNI_4"), new ActiveIncident("7", "PI_1/FNI_2/PI_7"));
    }
  }

  @DisabledIfSystemProperty(
      named = SearchDBExtension.TEST_INTEGRATION_OPENSEARCH_AWS_URL,
      matches = "^(?=\\s*\\S).*$",
      disabledReason = "Excluding from AWS OS IT CI")
  @Nested
  final class GetProcessInstancesIT {
    @Test
    void shouldGetProcessInstances() throws PersistenceException {
      // given
      final var repository = createRepository();
      final var batchRequest = clientAdapter.createBatchRequest();
      batchRequest.addWithId(
          TargetIndex.mainIndex(listViewTemplate.getFullQualifiedName()),
          "1",
          new ProcessInstanceForListViewEntity().setKey(1).setTreePath("PI_1"));
      batchRequest.addWithId(
          TargetIndex.mainIndex(listViewTemplate.getFullQualifiedName()),
          "2",
          new ProcessInstanceForListViewEntity().setKey(2).setTreePath("PI_2"));
      batchRequest.executeWithRefresh();

      // when
      final var processInstances = repository.getProcessInstances(List.of("1", "2"));

      // then
      assertThat(processInstances)
          .succeedsWithin(REQUEST_TIMEOUT)
          .asInstanceOf(InstanceOfAssertFactories.collection(ProcessInstanceDocument.class))
          .containsExactlyInAnyOrder(
              new ProcessInstanceDocument("1", listViewTemplate.getFullQualifiedName(), 1, "PI_1"),
              new ProcessInstanceDocument("2", listViewTemplate.getFullQualifiedName(), 2, "PI_2"));
    }

    @Test
    void shouldNotGetProcessInstancesWithOtherKeys() throws PersistenceException {
      // given
      final var repository = createRepository();
      final var batchRequest = clientAdapter.createBatchRequest();
      batchRequest.addWithId(
          TargetIndex.mainIndex(listViewTemplate.getFullQualifiedName()),
          "1",
          new ProcessInstanceForListViewEntity().setKey(1).setTreePath("PI_1"));
      batchRequest.addWithId(
          TargetIndex.mainIndex(listViewTemplate.getFullQualifiedName()),
          "2",
          new ProcessInstanceForListViewEntity().setKey(2).setTreePath("PI_2"));
      batchRequest.executeWithRefresh();

      // when
      final var processInstances = repository.getProcessInstances(List.of("1"));

      // then
      assertThat(processInstances)
          .succeedsWithin(REQUEST_TIMEOUT)
          .asInstanceOf(InstanceOfAssertFactories.collection(ProcessInstanceDocument.class))
          .containsExactly(
              new ProcessInstanceDocument("1", listViewTemplate.getFullQualifiedName(), 1, "PI_1"));
    }

    @Test
    void shouldNotGetWrongJoinRelation() throws PersistenceException {
      // given
      final var repository = createRepository();
      final var batchRequest = clientAdapter.createBatchRequest();
      final var flowNode = new FlowNodeInstanceForListViewEntity().setKey(2).setId("2");
      flowNode.getJoinRelation().setParent(1L);
      batchRequest.addWithId(
          TargetIndex.mainIndex(listViewTemplate.getFullQualifiedName()),
          "1",
          new ProcessInstanceForListViewEntity().setKey(1).setTreePath("PI_1"));
      batchRequest.addWithRouting(
          TargetIndex.mainIndex(listViewTemplate.getFullQualifiedName()), flowNode, "1");
      batchRequest.executeWithRefresh();

      // when
      final var processInstances = repository.getProcessInstances(List.of("1", "2"));

      // then
      assertThat(processInstances)
          .succeedsWithin(REQUEST_TIMEOUT)
          .asInstanceOf(InstanceOfAssertFactories.collection(ProcessInstanceDocument.class))
          .containsExactly(
              new ProcessInstanceDocument("1", listViewTemplate.getFullQualifiedName(), 1, "PI_1"));
    }
  }
}

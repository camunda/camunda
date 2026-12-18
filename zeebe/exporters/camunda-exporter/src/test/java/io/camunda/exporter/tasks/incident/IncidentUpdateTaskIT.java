/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.exporter.tasks.incident;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;

import io.camunda.exporter.ExporterMetadata;
import io.camunda.exporter.ExporterResourceProvider;
import io.camunda.exporter.config.ConnectionTypes;
import io.camunda.exporter.config.ExporterConfiguration;
import io.camunda.exporter.notifier.IncidentNotifier;
import io.camunda.exporter.tasks.BackgroundTaskIT;
import io.camunda.search.test.utils.SearchClientAdapter;
import io.camunda.search.test.utils.TestObjectMapper;
import io.camunda.webapps.schema.descriptors.IndexDescriptor;
import io.camunda.webapps.schema.descriptors.IndexTemplateDescriptor;
import io.camunda.webapps.schema.descriptors.template.FlowNodeInstanceTemplate;
import io.camunda.webapps.schema.descriptors.template.IncidentTemplate;
import io.camunda.webapps.schema.descriptors.template.ListViewTemplate;
import io.camunda.webapps.schema.descriptors.template.OperationTemplate;
import io.camunda.webapps.schema.descriptors.template.PostImporterQueueTemplate;
import io.camunda.webapps.schema.entities.ExporterEntity;
import io.camunda.webapps.schema.entities.flownode.FlowNodeInstanceEntity;
import io.camunda.webapps.schema.entities.incident.IncidentEntity;
import io.camunda.webapps.schema.entities.incident.IncidentState;
import io.camunda.webapps.schema.entities.listview.FlowNodeInstanceForListViewEntity;
import io.camunda.webapps.schema.entities.listview.ProcessInstanceForListViewEntity;
import io.camunda.webapps.schema.entities.post.PostImporterActionType;
import io.camunda.webapps.schema.entities.post.PostImporterQueueEntity;
import io.camunda.zeebe.exporter.api.ExporterException;
import java.io.IOException;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.TestTemplate;
import org.mockito.ArgumentCaptor;

class IncidentUpdateTaskIT extends BackgroundTaskIT<IncidentUpdateTask> {
  private static final int BATCH_SIZE = 10;
  private static final int STORAGE_ORDINAL = 3;
  private static final int OTHER_STORAGE_ORDINAL = 7;

  private ExporterMetadata exporterMetadata;
  private volatile long exportedPosition;
  private IncidentNotifier incidentNotifier;
  private ErrorInjectingIncidentUpdateRepository errorInjectingRepository;

  @Override
  @BeforeEach
  protected void setup() {
    super.setup();
    incidentNotifier = mock(IncidentNotifier.class);
    exporterMetadata = new ExporterMetadata(TestObjectMapper.objectMapper());
    exportedPosition = Long.MAX_VALUE;
    errorInjectingRepository = new ErrorInjectingIncidentUpdateRepository();
  }

  @Override
  @TestTemplate
  protected void shouldExecuteWithoutErrorsWhenNothingToDo(
      final ExporterConfiguration config, final SearchClientAdapter ignored) throws Exception {
    super.shouldExecuteWithoutErrorsWhenNothingToDo(config, ignored);

    assertThat(exporterMetadata.getIncidentQueueState()).isEqualTo(IncidentQueueState.none());
    verify(incidentNotifier).close();
    verifyNoMoreInteractions(incidentNotifier);
  }

  @Override
  protected IncidentUpdateTask createBackgroundTask(
      final ExporterConfiguration config, final ExporterResourceProvider resourceProvider) {
    final var repository = createIncidentUpdateRepository(config, resourceProvider);
    errorInjectingRepository.setRealUpdateRepository(repository);

    return new IncidentUpdateTask(
        exporterMetadata,
        errorInjectingRepository,
        false,
        BATCH_SIZE,
        executor,
        incidentNotifier,
        exporterMetrics,
        LOGGER,
        Duration.ofSeconds(1));
  }

  @TestTemplate
  void shouldThrowExceptionWhenIncidentsToUpdateAreNotFound(
      final ExporterConfiguration config, final SearchClientAdapter client) throws Exception {
    withTask(
        config,
        (job, resources) -> {
          final var postImporterTemplate =
              resources.getIndexTemplateDescriptor(PostImporterQueueTemplate.class);

          final PostImporterQueueEntity queueEntity =
              newPostImporterQueue().setIntent("CREATED").setKey(9999L).setPosition(1L);

          store(postImporterTemplate, client, queueEntity);
          client.refresh(postImporterTemplate.getFullQualifiedName());

          // when
          final var updated = job.execute();

          // then
          assertThat(updated)
              .failsWithin(EXECUTE_TIMEOUT)
              .withThrowableThat()
              .withRootCauseInstanceOf(ExporterException.class)
              .withMessageContaining(
                  "Failed to fetch incidents associated with post-export updates")
              .withMessageContaining("Missing incident IDs: [[9999]]");

          assertThat(exporterMetadata.getIncidentQueueState()).isEqualTo(IncidentQueueState.none());
          verifyNoInteractions(incidentNotifier);
        });
  }

  @TestTemplate
  void shouldExecuteWithoutErrorsButNotUpdatePositionWhenProcessInstanceNotFound(
      final ExporterConfiguration config, final SearchClientAdapter client) throws Exception {
    withTask(
        config,
        (job, resources) -> {
          final var incidentTemplate = resources.getIndexTemplateDescriptor(IncidentTemplate.class);

          final IncidentEntity incidentEntity =
              newIncident().setProcessInstanceKey(9999L).setFlowNodeInstanceKey(9999L);

          store(incidentTemplate, client, incidentEntity);
          client.refresh(incidentTemplate.getFullQualifiedName());

          final var postImporterTemplate =
              resources.getIndexTemplateDescriptor(PostImporterQueueTemplate.class);

          final PostImporterQueueEntity queueEntity =
              newPostImporterQueue()
                  .setIntent("CREATED")
                  .setKey(incidentEntity.getKey())
                  .setPosition(1L);

          store(postImporterTemplate, client, queueEntity);
          client.refresh(postImporterTemplate.getFullQualifiedName());

          // when
          final var updated = job.execute();

          // then
          assertThat(updated).succeedsWithin(EXECUTE_TIMEOUT).isEqualTo(1);

          assertThat(exporterMetadata.getIncidentQueueState()).isEqualTo(IncidentQueueState.none());
          verifyNoInteractions(incidentNotifier);
        });
  }

  @TestTemplate
  void shouldThrowExceptionWhenFlowNodeInstanceToUpdateAreNotFound(
      final ExporterConfiguration config, final SearchClientAdapter client) throws Exception {
    withTask(
        config,
        (job, resources) -> {
          final var listViewTemplate = resources.getIndexTemplateDescriptor(ListViewTemplate.class);

          final ProcessInstanceForListViewEntity processInstance = newProcessInstance();
          store(listViewTemplate, client, processInstance);
          client.refresh(listViewTemplate.getFullQualifiedName());

          final var incidentTemplate = resources.getIndexTemplateDescriptor(IncidentTemplate.class);

          final IncidentEntity incidentEntity =
              newIncident()
                  .setProcessInstanceKey(processInstance.getKey())
                  .setFlowNodeInstanceKey(9999L);

          store(incidentTemplate, client, incidentEntity);
          client.refresh(incidentTemplate.getFullQualifiedName());

          final var postImporterTemplate =
              resources.getIndexTemplateDescriptor(PostImporterQueueTemplate.class);

          final PostImporterQueueEntity queueEntity =
              newPostImporterQueue()
                  .setIntent("CREATED")
                  .setKey(incidentEntity.getKey())
                  .setPosition(1L);

          store(postImporterTemplate, client, queueEntity);
          client.refresh(postImporterTemplate.getFullQualifiedName());

          // when
          final var updated = job.execute();

          // then
          assertThat(updated)
              .failsWithin(EXECUTE_TIMEOUT)
              .withThrowableThat()
              .withRootCauseInstanceOf(ExporterException.class)
              .withMessageContaining("Flow node instance 9999 affected by incident")
              .withMessageContaining(
                  "cannot be updated because there is no document for it in the list view index yet")
              .withMessageContaining(" this will be retried later");

          assertThat(exporterMetadata.getIncidentQueueState()).isEqualTo(IncidentQueueState.none());
          verifyNoInteractions(incidentNotifier);
        });
  }

  @TestTemplate
  void shouldUpdateRelevantEntities(
      final ExporterConfiguration config, final SearchClientAdapter client) throws Exception {
    withTask(
        config,
        (job, resources) -> {
          final var listViewTemplate = resources.getIndexTemplateDescriptor(ListViewTemplate.class);

          final ProcessInstanceForListViewEntity processInstance = newProcessInstance();
          processInstance.setTreePath(
              String.format("PI_%d/FN_callActivity1", processInstance.getKey()));
          store(listViewTemplate, client, processInstance);

          final FlowNodeInstanceForListViewEntity listViewFlowNodeInstance =
              newFlowNodeInstanceForListViewEntity()
                  .setProcessInstanceKey(processInstance.getKey())
                  .setRootProcessInstanceKey(processInstance.getKey());
          listViewFlowNodeInstance.getJoinRelation().setParent(processInstance.getKey());
          store(listViewTemplate, client, processInstance, listViewFlowNodeInstance);

          final var flowNodeInstanceTemplate =
              resources.getIndexTemplateDescriptor(FlowNodeInstanceTemplate.class);

          final FlowNodeInstanceEntity flowNodeInstance =
              newFlowNodeInstanceEntity(listViewFlowNodeInstance.getKey())
                  .setProcessInstanceKey(processInstance.getKey())
                  .setRootProcessInstanceKey(processInstance.getKey());
          store(flowNodeInstanceTemplate, client, flowNodeInstance);

          client.refresh(listViewTemplate.getFullQualifiedName());
          client.refresh(flowNodeInstanceTemplate.getFullQualifiedName());

          final var incidentTemplate = resources.getIndexTemplateDescriptor(IncidentTemplate.class);

          final IncidentEntity incidentEntity =
              newIncident()
                  .setProcessInstanceKey(processInstance.getKey())
                  .setFlowNodeInstanceKey(flowNodeInstance.getKey());

          store(incidentTemplate, client, incidentEntity);
          client.refresh(incidentTemplate.getFullQualifiedName());

          final var postImporterTemplate =
              resources.getIndexTemplateDescriptor(PostImporterQueueTemplate.class);

          final PostImporterQueueEntity queueEntity =
              newPostImporterQueue()
                  .setIntent("CREATED")
                  .setKey(incidentEntity.getKey())
                  .setPosition(1L);

          store(postImporterTemplate, client, queueEntity);
          client.refresh(postImporterTemplate.getFullQualifiedName());

          // when
          final var updated = job.execute();

          // then
          assertThat(updated).succeedsWithin(EXECUTE_TIMEOUT).isEqualTo(4);

          client.refresh(testPrefix);

          final var updatedProcessInstance =
              getFromIndex(listViewTemplate, client, processInstance);
          assertThat(updatedProcessInstance.isIncident()).isTrue();

          final var updatedListViewFlowNodeInstance =
              getChildFromIndex(
                  listViewTemplate, client, processInstance, listViewFlowNodeInstance);
          assertThat(updatedListViewFlowNodeInstance.isIncident()).isTrue();

          final var updatedFlowNodeInstance =
              getFromIndex(flowNodeInstanceTemplate, client, flowNodeInstance);
          assertThat(updatedFlowNodeInstance.isIncident()).isTrue();

          final var updatedIncident = getFromIndex(incidentTemplate, client, incidentEntity);
          assertThat(updatedIncident.getTreePath())
              .isEqualTo(
                  String.format(
                      "%s/FNI_%d", processInstance.getTreePath(), flowNodeInstance.getKey()));
          assertThat(updatedIncident.getState()).isEqualTo(IncidentState.ACTIVE);

          assertThat(exporterMetadata.getIncidentQueueState()).isEqualTo(IncidentQueueState.of(1L));
          verifyIncidentNotificationsSent(incidentEntity);

          verify(exporterMetrics).recordIncidentUpdatesProcessed(1);
          verify(exporterMetrics).recordIncidentUpdatesDocumentsUpdated(4);
          verify(exporterMetrics, never()).recordIncidentUpdatesDuplicateIncidents(anyInt());
        });
  }

  @TestTemplate
  void shouldUpdateRelevantEntitiesAndCreateSparseTreePath(
      final ExporterConfiguration config, final SearchClientAdapter client) throws Exception {
    withTask(
        config,
        (job, resources) -> {
          final var listViewTemplate = resources.getIndexTemplateDescriptor(ListViewTemplate.class);

          final ProcessInstanceForListViewEntity processInstance = newProcessInstance();
          store(listViewTemplate, client, processInstance);

          final FlowNodeInstanceForListViewEntity listViewFlowNodeInstance =
              newFlowNodeInstanceForListViewEntity()
                  .setProcessInstanceKey(processInstance.getKey())
                  .setRootProcessInstanceKey(processInstance.getKey());
          listViewFlowNodeInstance.getJoinRelation().setParent(processInstance.getKey());
          store(listViewTemplate, client, processInstance, listViewFlowNodeInstance);

          final var flowNodeInstanceTemplate =
              resources.getIndexTemplateDescriptor(FlowNodeInstanceTemplate.class);

          final FlowNodeInstanceEntity flowNodeInstance =
              newFlowNodeInstanceEntity(listViewFlowNodeInstance.getKey())
                  .setProcessInstanceKey(processInstance.getKey())
                  .setRootProcessInstanceKey(processInstance.getKey());
          store(flowNodeInstanceTemplate, client, flowNodeInstance);

          client.refresh(listViewTemplate.getFullQualifiedName());
          client.refresh(flowNodeInstanceTemplate.getFullQualifiedName());

          final var incidentTemplate = resources.getIndexTemplateDescriptor(IncidentTemplate.class);

          final IncidentEntity incidentEntity =
              newIncident()
                  .setProcessInstanceKey(processInstance.getKey())
                  .setFlowNodeInstanceKey(flowNodeInstance.getKey());

          store(incidentTemplate, client, incidentEntity);
          client.refresh(incidentTemplate.getFullQualifiedName());

          final var postImporterTemplate =
              resources.getIndexTemplateDescriptor(PostImporterQueueTemplate.class);

          final PostImporterQueueEntity queueEntity =
              newPostImporterQueue()
                  .setIntent("CREATED")
                  .setKey(incidentEntity.getKey())
                  .setPosition(1L);

          store(postImporterTemplate, client, queueEntity);
          client.refresh(postImporterTemplate.getFullQualifiedName());

          // when
          final var updated = job.execute();

          // then
          assertThat(updated).succeedsWithin(EXECUTE_TIMEOUT).isEqualTo(4);

          client.refresh(testPrefix);

          final var updatedProcessInstance =
              getFromIndex(listViewTemplate, client, processInstance);
          assertThat(updatedProcessInstance.isIncident()).isTrue();

          final var updatedListViewFlowNodeInstance =
              getChildFromIndex(
                  listViewTemplate, client, processInstance, listViewFlowNodeInstance);
          assertThat(updatedListViewFlowNodeInstance.isIncident()).isTrue();

          final var updatedFlowNodeInstance =
              getFromIndex(flowNodeInstanceTemplate, client, flowNodeInstance);
          assertThat(updatedFlowNodeInstance.isIncident()).isTrue();

          final String sparseTreePath =
              String.format("PI_%d/FNI_%d", processInstance.getKey(), flowNodeInstance.getKey());
          final var updatedIncident = getFromIndex(incidentTemplate, client, incidentEntity);
          assertThat(updatedIncident.getTreePath()).isEqualTo(sparseTreePath);
          assertThat(updatedIncident.getState()).isEqualTo(IncidentState.ACTIVE);

          assertThat(exporterMetadata.getIncidentQueueState()).isEqualTo(IncidentQueueState.of(1L));
          verifyIncidentNotificationsSent(incidentEntity);

          verify(exporterMetrics).recordIncidentUpdatesProcessed(1);
          verify(exporterMetrics).recordIncidentUpdatesDocumentsUpdated(4);
          verify(exporterMetrics, never()).recordIncidentUpdatesDuplicateIncidents(anyInt());
        });
  }

  @TestTemplate
  void shouldUpdateRelevantEntitiesWhenIncidentIsProcessInstanceLevel(
      final ExporterConfiguration config, final SearchClientAdapter client) throws Exception {
    withTask(
        config,
        (job, resources) -> {
          final var listViewTemplate = resources.getIndexTemplateDescriptor(ListViewTemplate.class);

          final ProcessInstanceForListViewEntity processInstance = newProcessInstance();
          processInstance.setTreePath(String.format("PI_%d", processInstance.getKey()));
          store(listViewTemplate, client, processInstance);

          client.refresh(listViewTemplate.getFullQualifiedName());

          final var incidentTemplate = resources.getIndexTemplateDescriptor(IncidentTemplate.class);

          final IncidentEntity incidentEntity =
              newIncident()
                  .setProcessInstanceKey(processInstance.getKey())
                  .setFlowNodeInstanceKey(processInstance.getKey());

          store(incidentTemplate, client, incidentEntity);
          client.refresh(incidentTemplate.getFullQualifiedName());

          final var postImporterTemplate =
              resources.getIndexTemplateDescriptor(PostImporterQueueTemplate.class);

          final PostImporterQueueEntity queueEntity =
              newPostImporterQueue()
                  .setIntent("CREATED")
                  .setKey(incidentEntity.getKey())
                  .setPosition(1L);

          store(postImporterTemplate, client, queueEntity);
          client.refresh(postImporterTemplate.getFullQualifiedName());

          // when
          final var updated = job.execute();

          // then
          assertThat(updated).succeedsWithin(EXECUTE_TIMEOUT).isEqualTo(2);

          client.refresh(testPrefix);

          final var updatedProcessInstance =
              getFromIndex(listViewTemplate, client, processInstance);
          assertThat(updatedProcessInstance.isIncident()).isTrue();

          final var updatedIncident = getFromIndex(incidentTemplate, client, incidentEntity);
          assertThat(updatedIncident.getState()).isEqualTo(IncidentState.ACTIVE);
          assertThat(updatedIncident.getTreePath())
              .isEqualTo(
                  String.format(
                      "%s/FNI_%d", processInstance.getTreePath(), processInstance.getKey()));

          assertThat(exporterMetadata.getIncidentQueueState()).isEqualTo(IncidentQueueState.of(1L));
          verifyIncidentNotificationsSent(updatedIncident);

          verify(exporterMetrics).recordIncidentUpdatesProcessed(1);
          verify(exporterMetrics).recordIncidentUpdatesDocumentsUpdated(2);
          verify(exporterMetrics, never()).recordIncidentUpdatesDuplicateIncidents(anyInt());
        });
  }

  @TestTemplate
  void shouldTrackStorageOrdinalPositionsAcrossRuns(
      final ExporterConfiguration config, final SearchClientAdapter client) throws Exception {
    withTask(
        config,
        (job, resources) -> {
          // given - one pending update in the main queue index and one in each of two ordinal
          // queue indices
          final var incidentTemplate = resources.getIndexTemplateDescriptor(IncidentTemplate.class);
          final var postImporterTemplate =
              resources.getIndexTemplateDescriptor(PostImporterQueueTemplate.class);
          final var mainIncident = storeProcessInstanceLevelIncident(resources, client);
          final var ordinalIncident = storeProcessInstanceLevelIncident(resources, client);
          final var otherOrdinalIncident = storeProcessInstanceLevelIncident(resources, client);

          store(postImporterTemplate, client, newPendingIncidentUpdate(mainIncident, 2L));
          store(
              postImporterTemplate,
              STORAGE_ORDINAL,
              client,
              newPendingIncidentUpdate(ordinalIncident, 3L).setStorageOrdinal(STORAGE_ORDINAL));
          store(
              postImporterTemplate,
              OTHER_STORAGE_ORDINAL,
              client,
              newPendingIncidentUpdate(otherOrdinalIncident, 4L)
                  .setStorageOrdinal(OTHER_STORAGE_ORDINAL));
          client.refresh(testPrefix);

          // when
          final var firstRun = job.execute();

          // then - every update is applied and each position is tracked separately
          assertThat(firstRun).succeedsWithin(EXECUTE_TIMEOUT).isEqualTo(6);
          client.refresh(testPrefix);
          for (final var incident : List.of(mainIncident, ordinalIncident, otherOrdinalIncident)) {
            assertThat(getFromIndex(incidentTemplate, client, incident).getState())
                .isEqualTo(IncidentState.ACTIVE);
          }
          final var expectedState =
              IncidentQueueState.of(2L, Map.of(STORAGE_ORDINAL, 3L, OTHER_STORAGE_ORDINAL, 4L));
          assertThat(exporterMetadata.getIncidentQueueState()).isEqualTo(expectedState);

          // when - nothing new has been queued
          final var secondRun = job.execute();

          // then - the tracked positions exclude everything already applied
          assertThat(secondRun).succeedsWithin(EXECUTE_TIMEOUT).isEqualTo(0);
          assertThat(exporterMetadata.getIncidentQueueState()).isEqualTo(expectedState);
        });
  }

  @TestTemplate
  void shouldApplyLowerPositionUpdateFromStorageOrdinalNotSeenBefore(
      final ExporterConfiguration config, final SearchClientAdapter client) throws Exception {
    withTask(
        config,
        (job, resources) -> {
          // given - the main index and one ordinal have already moved past position 5
          final var incidentTemplate = resources.getIndexTemplateDescriptor(IncidentTemplate.class);
          final var postImporterTemplate =
              resources.getIndexTemplateDescriptor(PostImporterQueueTemplate.class);
          final var mainIncident = storeProcessInstanceLevelIncident(resources, client);
          final var ordinalIncident = storeProcessInstanceLevelIncident(resources, client);

          store(postImporterTemplate, client, newPendingIncidentUpdate(mainIncident, 10L));
          store(
              postImporterTemplate,
              STORAGE_ORDINAL,
              client,
              newPendingIncidentUpdate(ordinalIncident, 11L).setStorageOrdinal(STORAGE_ORDINAL));
          client.refresh(testPrefix);
          assertThat(job.execute()).succeedsWithin(EXECUTE_TIMEOUT).isEqualTo(4);
          assertThat(exporterMetadata.getIncidentQueueState())
              .isEqualTo(IncidentQueueState.of(10L, Map.of(STORAGE_ORDINAL, 11L)));

          // an update for an ordinal that has not been seen yet becomes visible, below the
          // positions already tracked
          final var laggingIncident = storeProcessInstanceLevelIncident(resources, client);
          store(
              postImporterTemplate,
              OTHER_STORAGE_ORDINAL,
              client,
              newPendingIncidentUpdate(laggingIncident, 5L)
                  .setStorageOrdinal(OTHER_STORAGE_ORDINAL));
          client.refresh(testPrefix);

          // when
          final var updated = job.execute();

          // then - it is applied rather than skipped, and its ordinal is tracked from now on
          assertThat(updated).succeedsWithin(EXECUTE_TIMEOUT).isEqualTo(2);
          client.refresh(testPrefix);
          assertThat(getFromIndex(incidentTemplate, client, laggingIncident).getState())
              .isEqualTo(IncidentState.ACTIVE);
          assertThat(exporterMetadata.getIncidentQueueState())
              .isEqualTo(
                  IncidentQueueState.of(
                      10L, Map.of(STORAGE_ORDINAL, 11L, OTHER_STORAGE_ORDINAL, 5L)));
        });
  }

  @TestTemplate
  void shouldNotUpdateIncidentAboveExportedPositionUntilItIsExported(
      final ExporterConfiguration config, final SearchClientAdapter client) throws Exception {
    withTask(
        config,
        (job, resources) -> {
          // given
          final var listViewTemplate = resources.getIndexTemplateDescriptor(ListViewTemplate.class);
          final ProcessInstanceForListViewEntity processInstance = newProcessInstance();
          processInstance.setTreePath(String.format("PI_%d", processInstance.getKey()));
          store(listViewTemplate, client, processInstance);

          final var incidentTemplate = resources.getIndexTemplateDescriptor(IncidentTemplate.class);
          final IncidentEntity incidentEntity =
              newIncident()
                  .setProcessInstanceKey(processInstance.getKey())
                  .setFlowNodeInstanceKey(processInstance.getKey())
                  .setState(IncidentState.PENDING);
          store(incidentTemplate, client, incidentEntity);

          final var postImporterTemplate =
              resources.getIndexTemplateDescriptor(PostImporterQueueTemplate.class);
          store(
              postImporterTemplate,
              client,
              newPostImporterQueue()
                  .setIntent("CREATED")
                  .setKey(incidentEntity.getKey())
                  .setPosition(5L));
          client.refresh(testPrefix);

          // when
          exportedPosition = 4L;
          final var updatedBeforeExport = job.execute();

          // then
          assertThat(updatedBeforeExport).succeedsWithin(EXECUTE_TIMEOUT).isEqualTo(0);
          assertThat(exporterMetadata.getIncidentQueueState()).isEqualTo(IncidentQueueState.none());
          client.refresh(testPrefix);
          assertThat(getFromIndex(incidentTemplate, client, incidentEntity).getState())
              .isEqualTo(IncidentState.PENDING);

          // when
          exportedPosition = 5L;
          final var updatedAfterExport = job.execute();

          // then
          assertThat(updatedAfterExport).succeedsWithin(EXECUTE_TIMEOUT).isEqualTo(2);
          assertThat(exporterMetadata.getIncidentQueueState()).isEqualTo(IncidentQueueState.of(5L));
          client.refresh(testPrefix);
          assertThat(getFromIndex(incidentTemplate, client, incidentEntity).getState())
              .isEqualTo(IncidentState.ACTIVE);
        });
  }

  @TestTemplate
  void shouldUpdateRelevantEntitiesForResolvedIncident(
      final ExporterConfiguration config, final SearchClientAdapter client) throws Exception {
    withTask(
        config,
        (job, resources) -> {
          final var listViewTemplate = resources.getIndexTemplateDescriptor(ListViewTemplate.class);

          final ProcessInstanceForListViewEntity processInstance = newProcessInstance();
          processInstance
              .setTreePath(String.format("PI_%d/FN_callActivity1", processInstance.getKey()))
              .setIncident(true);
          store(listViewTemplate, client, processInstance);

          final FlowNodeInstanceForListViewEntity listViewFlowNodeInstance =
              newFlowNodeInstanceForListViewEntity()
                  .setProcessInstanceKey(processInstance.getKey())
                  .setRootProcessInstanceKey(processInstance.getKey())
                  .setIncident(true);
          listViewFlowNodeInstance.getJoinRelation().setParent(processInstance.getKey());
          store(listViewTemplate, client, processInstance, listViewFlowNodeInstance);

          final var flowNodeInstanceTemplate =
              resources.getIndexTemplateDescriptor(FlowNodeInstanceTemplate.class);

          final FlowNodeInstanceEntity flowNodeInstance =
              newFlowNodeInstanceEntity(listViewFlowNodeInstance.getKey())
                  .setProcessInstanceKey(processInstance.getKey())
                  .setRootProcessInstanceKey(processInstance.getKey())
                  .setIncident(true);
          store(flowNodeInstanceTemplate, client, flowNodeInstance);

          client.refresh(listViewTemplate.getFullQualifiedName());
          client.refresh(flowNodeInstanceTemplate.getFullQualifiedName());

          final var incidentTemplate = resources.getIndexTemplateDescriptor(IncidentTemplate.class);

          final IncidentEntity incidentEntity =
              newIncident()
                  .setState(IncidentState.ACTIVE)
                  .setErrorMessage("An error happened")
                  .setProcessInstanceKey(processInstance.getKey())
                  .setFlowNodeInstanceKey(flowNodeInstance.getKey())
                  .setTreePath(
                      String.format(
                          "%s/FNI_%d", processInstance.getTreePath(), flowNodeInstance.getKey()));

          store(incidentTemplate, client, incidentEntity);
          client.refresh(incidentTemplate.getFullQualifiedName());

          final var postImporterTemplate =
              resources.getIndexTemplateDescriptor(PostImporterQueueTemplate.class);

          final PostImporterQueueEntity queueEntity =
              newPostImporterQueue()
                  .setIntent("RESOLVED")
                  .setKey(incidentEntity.getKey())
                  .setPosition(1L);

          store(postImporterTemplate, client, queueEntity);
          client.refresh(postImporterTemplate.getFullQualifiedName());

          // when
          final var updated = job.execute();

          // then
          assertThat(updated).succeedsWithin(EXECUTE_TIMEOUT).isEqualTo(4);

          client.refresh(testPrefix);

          final var updatedProcessInstance =
              getFromIndex(listViewTemplate, client, processInstance);
          assertThat(updatedProcessInstance.isIncident()).isFalse();

          final var updatedListViewFlowNodeInstance =
              getChildFromIndex(
                  listViewTemplate, client, processInstance, listViewFlowNodeInstance);
          assertThat(updatedListViewFlowNodeInstance.isIncident()).isFalse();

          final var updatedFlowNodeInstance =
              getFromIndex(flowNodeInstanceTemplate, client, flowNodeInstance);
          assertThat(updatedFlowNodeInstance.isIncident()).isFalse();

          final var updatedIncident = getFromIndex(incidentTemplate, client, incidentEntity);
          assertThat(updatedIncident.getState()).isEqualTo(IncidentState.RESOLVED);

          assertThat(exporterMetadata.getIncidentQueueState()).isEqualTo(IncidentQueueState.of(1L));
          verifyNoInteractions(incidentNotifier);

          verify(exporterMetrics).recordIncidentUpdatesProcessed(1);
          verify(exporterMetrics).recordIncidentUpdatesDocumentsUpdated(4);
          verify(exporterMetrics, never()).recordIncidentUpdatesDuplicateIncidents(anyInt());
        });
  }

  @TestTemplate
  void shouldResolveIncidentButNotUnsetFlagsWhenOtherIncidentsStillActive(
      final ExporterConfiguration config, final SearchClientAdapter client) throws Exception {
    withTask(
        config,
        (job, resources) -> {
          final var listViewTemplate = resources.getIndexTemplateDescriptor(ListViewTemplate.class);

          final ProcessInstanceForListViewEntity processInstance = newProcessInstance();
          processInstance
              .setTreePath(String.format("PI_%d/FN_callActivity1", processInstance.getKey()))
              .setIncident(true);
          store(listViewTemplate, client, processInstance);

          final FlowNodeInstanceForListViewEntity listViewFlowNodeInstance =
              newFlowNodeInstanceForListViewEntity()
                  .setProcessInstanceKey(processInstance.getKey())
                  .setRootProcessInstanceKey(processInstance.getKey())
                  .setIncident(true);
          listViewFlowNodeInstance.getJoinRelation().setParent(processInstance.getKey());
          store(listViewTemplate, client, processInstance, listViewFlowNodeInstance);

          final var flowNodeInstanceTemplate =
              resources.getIndexTemplateDescriptor(FlowNodeInstanceTemplate.class);

          final FlowNodeInstanceEntity flowNodeInstance =
              newFlowNodeInstanceEntity(listViewFlowNodeInstance.getKey())
                  .setProcessInstanceKey(processInstance.getKey())
                  .setRootProcessInstanceKey(processInstance.getKey())
                  .setIncident(true);
          store(flowNodeInstanceTemplate, client, flowNodeInstance);

          client.refresh(listViewTemplate.getFullQualifiedName());
          client.refresh(flowNodeInstanceTemplate.getFullQualifiedName());

          final var incidentTemplate = resources.getIndexTemplateDescriptor(IncidentTemplate.class);

          final IncidentEntity activeIncidentEntity =
              newIncident()
                  .setState(IncidentState.ACTIVE)
                  .setErrorMessage("An error happened")
                  .setProcessInstanceKey(processInstance.getKey())
                  .setFlowNodeInstanceKey(flowNodeInstance.getKey())
                  .setTreePath(
                      String.format(
                          "%s/FNI_%d", processInstance.getTreePath(), flowNodeInstance.getKey()));

          store(incidentTemplate, client, activeIncidentEntity);

          final IncidentEntity resolvedIncidentEntity =
              newIncident()
                  .setState(IncidentState.ACTIVE)
                  .setErrorMessage("An error happened")
                  .setProcessInstanceKey(processInstance.getKey())
                  .setFlowNodeInstanceKey(flowNodeInstance.getKey())
                  .setTreePath(
                      String.format(
                          "%s/FNI_%d", processInstance.getTreePath(), flowNodeInstance.getKey()));

          store(incidentTemplate, client, resolvedIncidentEntity);
          client.refresh(incidentTemplate.getFullQualifiedName());

          final var postImporterTemplate =
              resources.getIndexTemplateDescriptor(PostImporterQueueTemplate.class);

          final PostImporterQueueEntity queueEntity =
              newPostImporterQueue()
                  .setIntent("RESOLVED")
                  .setKey(resolvedIncidentEntity.getKey())
                  .setPosition(1L);

          store(postImporterTemplate, client, queueEntity);
          client.refresh(postImporterTemplate.getFullQualifiedName());

          // when
          final var updated = job.execute();

          // then
          assertThat(updated).succeedsWithin(EXECUTE_TIMEOUT).isEqualTo(1);

          client.refresh(testPrefix);

          // still have an active incident, so the flags are not unset
          final var updatedProcessInstance =
              getFromIndex(listViewTemplate, client, processInstance);
          assertThat(updatedProcessInstance.isIncident()).isTrue();

          final var updatedListViewFlowNodeInstance =
              getChildFromIndex(
                  listViewTemplate, client, processInstance, listViewFlowNodeInstance);
          assertThat(updatedListViewFlowNodeInstance.isIncident()).isTrue();

          final var updatedFlowNodeInstance =
              getFromIndex(flowNodeInstanceTemplate, client, flowNodeInstance);
          assertThat(updatedFlowNodeInstance.isIncident()).isTrue();

          // but the incident itself will have been marked as resolved
          final var updatedResolvedIncident =
              getFromIndex(incidentTemplate, client, resolvedIncidentEntity);
          assertThat(updatedResolvedIncident.getState()).isEqualTo(IncidentState.RESOLVED);

          final var updatedActiveIncident =
              getFromIndex(incidentTemplate, client, activeIncidentEntity);
          assertThat(updatedActiveIncident.getState()).isEqualTo(IncidentState.ACTIVE);
          assertThat(updatedActiveIncident.getTreePath()).isNotNull();

          assertThat(exporterMetadata.getIncidentQueueState()).isEqualTo(IncidentQueueState.of(1L));
          verifyNoInteractions(incidentNotifier);

          verify(exporterMetrics).recordIncidentUpdatesProcessed(1);
          verify(exporterMetrics).recordIncidentUpdatesDocumentsUpdated(1);
          verify(exporterMetrics, never()).recordIncidentUpdatesDuplicateIncidents(anyInt());
        });
  }

  @TestTemplate
  void shouldResolveIncidentButNotChangeTreePath(
      final ExporterConfiguration config, final SearchClientAdapter client) throws Exception {
    withTask(
        config,
        (job, resources) -> {
          final var listViewTemplate = resources.getIndexTemplateDescriptor(ListViewTemplate.class);

          final ProcessInstanceForListViewEntity processInstance = newProcessInstance();
          processInstance.setTreePath(String.format("PI_%d", processInstance.getKey()));
          store(listViewTemplate, client, processInstance);

          client.refresh(listViewTemplate.getFullQualifiedName());

          final var incidentTemplate = resources.getIndexTemplateDescriptor(IncidentTemplate.class);

          final IncidentEntity incidentEntity =
              newIncident()
                  .setProcessInstanceKey(processInstance.getKey())
                  .setFlowNodeInstanceKey(processInstance.getKey())
                  .setTreePath(processInstance.getTreePath());

          store(incidentTemplate, client, incidentEntity);
          client.refresh(incidentTemplate.getFullQualifiedName());

          final var postImporterTemplate =
              resources.getIndexTemplateDescriptor(PostImporterQueueTemplate.class);

          final PostImporterQueueEntity queueEntity =
              newPostImporterQueue()
                  .setIntent("RESOLVED")
                  .setKey(incidentEntity.getKey())
                  .setPosition(1L);

          store(postImporterTemplate, client, queueEntity);
          client.refresh(postImporterTemplate.getFullQualifiedName());

          // when
          final var updated = job.execute();

          // then
          assertThat(updated).succeedsWithin(EXECUTE_TIMEOUT).isEqualTo(1);

          client.refresh(testPrefix);

          final var updatedProcessInstance =
              getFromIndex(listViewTemplate, client, processInstance);
          assertThat(updatedProcessInstance.isIncident()).isFalse();

          final var updatedIncident = getFromIndex(incidentTemplate, client, incidentEntity);
          assertThat(updatedIncident.getState()).isEqualTo(IncidentState.RESOLVED);
          assertThat(updatedIncident.getTreePath())
              .isEqualTo(
                  processInstance.getTreePath()); // tree path is not changed by RESOLVED update

          assertThat(exporterMetadata.getIncidentQueueState()).isEqualTo(IncidentQueueState.of(1L));
          verify(exporterMetrics).recordIncidentUpdatesProcessed(1);
          verify(exporterMetrics).recordIncidentUpdatesDocumentsUpdated(1);
          verify(exporterMetrics, never()).recordIncidentUpdatesDuplicateIncidents(anyInt());
        });
  }

  // regression test for https://github.com/camunda/camunda/issues/54279
  @TestTemplate
  void shouldClearStaleIncidentFlagWhenCreatedAndResolvedInSameBatch(
      final ExporterConfiguration config, final SearchClientAdapter client) throws Exception {
    withTask(
        config,
        (job, resources) -> {
          final var listViewTemplate = resources.getIndexTemplateDescriptor(ListViewTemplate.class);
          final var incidentTemplate = resources.getIndexTemplateDescriptor(IncidentTemplate.class);
          final var postImporterTemplate =
              resources.getIndexTemplateDescriptor(PostImporterQueueTemplate.class);

          // the incident document is still PENDING: the CREATED update will be dropped because
          // RESOLVED is present in the same batch, so it never transitions to ACTIVE
          final var key = ID_GENERATOR.getAndIncrement();
          final IncidentEntity incidentEntity =
              newIncident(key)
                  .setState(IncidentState.PENDING)
                  .setErrorMessage("An error happened")
                  .setProcessInstanceKey(key)
                  .setFlowNodeInstanceKey(key)
                  .setFlowNodeId(String.valueOf(key));
          store(incidentTemplate, client, incidentEntity);
          client.refresh(incidentTemplate.getFullQualifiedName());

          // the process instance is already displaying an incident (incident=true) in the list
          // view
          final ProcessInstanceForListViewEntity processInstance =
              newProcessInstance(key).setTreePath("PI_" + key).setIncident(true);
          store(listViewTemplate, client, processInstance);
          client.refresh(listViewTemplate.getFullQualifiedName());

          // a CREATED + RESOLVED pair for the same incident in the same post-importer-queue batch
          store(
              postImporterTemplate,
              client,
              newPostImporterQueue("queue-1")
                  .setIntent("CREATED")
                  .setKey(key)
                  .setProcessInstanceKey(key)
                  .setPosition(1L));
          store(
              postImporterTemplate,
              client,
              newPostImporterQueue("queue-2")
                  .setIntent("RESOLVED")
                  .setKey(key)
                  .setProcessInstanceKey(key)
                  .setPosition(2L));
          client.refresh(postImporterTemplate.getFullQualifiedName());

          // when
          final var updated = job.execute();

          // then - the task advances the position unconditionally past the whole batch
          assertThat(updated).succeedsWithin(EXECUTE_TIMEOUT);
          assertThat(exporterMetadata.getIncidentQueueState()).isEqualTo(IncidentQueueState.of(2L));

          client.refresh(testPrefix);

          // the incident document is updated to RESOLVED
          final var updatedIncident = getFromIndex(incidentTemplate, client, incidentEntity);
          assertThat(updatedIncident.getState()).isEqualTo(IncidentState.RESOLVED);

          // the list-view process instance must no longer be marked as having an incident,
          // otherwise operate-list-view-* stays permanently inconsistent with the now-RESOLVED
          // incident document
          final var updatedProcessInstance =
              getFromIndex(listViewTemplate, client, processInstance);
          assertThat(updatedProcessInstance.isIncident()).isFalse();

          verifyNoInteractions(incidentNotifier);
        });
  }

  // https://github.com/camunda/camunda/issues/57255
  // we would not normally expect duplicate incidents to be present, but if they are,
  // we should still be able to update the relevant entities still without getting stuck.
  @TestTemplate
  void shouldHandleDuplicateIncidentsWhenUpdating(
      final ExporterConfiguration config, final SearchClientAdapter client) throws Exception {
    withTask(
        config,
        (job, resources) -> {
          final var listViewTemplate = resources.getIndexTemplateDescriptor(ListViewTemplate.class);

          final ProcessInstanceForListViewEntity processInstance = newProcessInstance();
          processInstance.setTreePath(String.format("PI_%d", processInstance.getKey()));
          store(listViewTemplate, client, processInstance);

          client.refresh(listViewTemplate.getFullQualifiedName());

          final FlowNodeInstanceForListViewEntity listViewFlowNodeInstance =
              newFlowNodeInstanceForListViewEntity()
                  .setProcessInstanceKey(processInstance.getKey())
                  .setRootProcessInstanceKey(processInstance.getKey());
          listViewFlowNodeInstance.getJoinRelation().setParent(processInstance.getKey());
          store(listViewTemplate, client, processInstance, listViewFlowNodeInstance);

          final var flowNodeInstanceTemplate =
              resources.getIndexTemplateDescriptor(FlowNodeInstanceTemplate.class);

          final FlowNodeInstanceEntity flowNodeInstance =
              newFlowNodeInstanceEntity(listViewFlowNodeInstance.getKey())
                  .setProcessInstanceKey(processInstance.getKey())
                  .setRootProcessInstanceKey(processInstance.getKey());
          store(flowNodeInstanceTemplate, client, flowNodeInstance);

          client.refresh(listViewTemplate.getFullQualifiedName());
          client.refresh(flowNodeInstanceTemplate.getFullQualifiedName());

          final var incidentTemplate = resources.getIndexTemplateDescriptor(IncidentTemplate.class);

          final IncidentEntity incidentEntity1 =
              newIncident()
                  .setProcessInstanceKey(processInstance.getKey())
                  .setFlowNodeInstanceKey(flowNodeInstance.getKey());

          final IncidentEntity incidentEntity2 =
              newIncident()
                  .setProcessInstanceKey(processInstance.getKey())
                  .setFlowNodeInstanceKey(flowNodeInstance.getKey());

          final IncidentEntity incidentEntity3 =
              newIncident()
                  .setProcessInstanceKey(processInstance.getKey())
                  .setFlowNodeInstanceKey(flowNodeInstance.getKey());

          // duplicate incident in main + multiple dated indexes
          store(incidentTemplate, client, incidentEntity1);
          storeDuplicates(incidentTemplate, client, incidentEntity1, "2026-07-12", "2026-07-13");
          store(incidentTemplate, client, incidentEntity2);
          store(incidentTemplate, client, incidentEntity3);
          client.refresh(incidentTemplate.getFullQualifiedName() + "*");

          final var postImporterTemplate =
              resources.getIndexTemplateDescriptor(PostImporterQueueTemplate.class);

          long position = 1L;
          for (final var incident : List.of(incidentEntity1, incidentEntity2, incidentEntity3)) {
            store(
                postImporterTemplate,
                client,
                newPostImporterQueue("queue-" + position)
                    .setIntent("CREATED")
                    .setKey(incident.getKey())
                    .setPosition(position));
            position++;
          }
          client.refresh(postImporterTemplate.getFullQualifiedName());

          // when
          final var updated = job.execute();

          // then
          assertThat(updated).succeedsWithin(EXECUTE_TIMEOUT).isEqualTo(8);

          client.refresh(testPrefix);

          final var updatedProcessInstance =
              getFromIndex(listViewTemplate, client, processInstance);
          assertThat(updatedProcessInstance.isIncident()).isTrue();

          final var updatedListViewFlowNodeInstance =
              getChildFromIndex(
                  listViewTemplate, client, processInstance, listViewFlowNodeInstance);
          assertThat(updatedListViewFlowNodeInstance.isIncident()).isTrue();

          final var updatedFlowNodeInstance =
              getFromIndex(flowNodeInstanceTemplate, client, flowNodeInstance);
          assertThat(updatedFlowNodeInstance.isIncident()).isTrue();

          final var updatedIncident1 = getFromIndex(incidentTemplate, client, incidentEntity1);
          assertThat(updatedIncident1.getState()).isEqualTo(IncidentState.ACTIVE);
          assertThat(updatedIncident1.getTreePath())
              .isEqualTo(
                  String.format(
                      "%s/FNI_%d", processInstance.getTreePath(), flowNodeInstance.getKey()));

          final var updatedIncident1Dup1 =
              getFromIndex(incidentTemplate, client, incidentEntity1, "2026-07-12");
          assertThat(updatedIncident1Dup1.getState()).isEqualTo(IncidentState.ACTIVE);
          assertThat(updatedIncident1Dup1.getTreePath())
              .isEqualTo(
                  String.format(
                      "%s/FNI_%d", processInstance.getTreePath(), flowNodeInstance.getKey()));

          final var updatedIncident1Dup2 =
              getFromIndex(incidentTemplate, client, incidentEntity1, "2026-07-13");
          assertThat(updatedIncident1Dup2.getState()).isEqualTo(IncidentState.ACTIVE);
          assertThat(updatedIncident1Dup2.getTreePath())
              .isEqualTo(
                  String.format(
                      "%s/FNI_%d", processInstance.getTreePath(), flowNodeInstance.getKey()));

          final var updatedIncident2 = getFromIndex(incidentTemplate, client, incidentEntity2);
          assertThat(updatedIncident2.getState()).isEqualTo(IncidentState.ACTIVE);
          assertThat(updatedIncident2.getTreePath())
              .isEqualTo(
                  String.format(
                      "%s/FNI_%d", processInstance.getTreePath(), flowNodeInstance.getKey()));

          final var updatedIncident3 = getFromIndex(incidentTemplate, client, incidentEntity3);
          assertThat(updatedIncident3.getState()).isEqualTo(IncidentState.ACTIVE);
          assertThat(updatedIncident3.getTreePath())
              .isEqualTo(
                  String.format(
                      "%s/FNI_%d", processInstance.getTreePath(), flowNodeInstance.getKey()));

          assertThat(exporterMetadata.getIncidentQueueState()).isEqualTo(IncidentQueueState.of(3L));

          // despite duplicates we should only send one notification per incident key
          verifyIncidentNotificationsSent(updatedIncident1, updatedIncident2, updatedIncident3);

          verify(exporterMetrics).recordIncidentUpdatesProcessed(3);
          verify(exporterMetrics).recordIncidentUpdatesDocumentsUpdated(8);
          verify(exporterMetrics).recordIncidentUpdatesDuplicateIncidents(2);
          verify(exporterMetrics, never()).recordIncidentUpdatesDuplicateProcessInstances(anyInt());
          verify(exporterMetrics, never())
              .recordIncidentUpdatesDuplicateFlowNodeInstances(anyInt());
        });
  }

  @TestTemplate
  void shouldHandleDuplicateProcessInstanceAndFlowNodesWhenUpdating(
      final ExporterConfiguration config, final SearchClientAdapter client) throws Exception {
    withTask(
        config,
        (job, resources) -> {
          final var listViewTemplate = resources.getIndexTemplateDescriptor(ListViewTemplate.class);

          final ProcessInstanceForListViewEntity processInstance = newProcessInstance();
          processInstance.setTreePath(String.format("PI_%d", processInstance.getKey()));
          store(listViewTemplate, client, processInstance);
          storeDuplicates(listViewTemplate, client, processInstance, "2026-07-12", "2026-07-13");

          client.refresh(listViewTemplate.getFullQualifiedName() + "*");

          final FlowNodeInstanceForListViewEntity listViewFlowNodeInstance =
              newFlowNodeInstanceForListViewEntity()
                  .setProcessInstanceKey(processInstance.getKey())
                  .setRootProcessInstanceKey(processInstance.getKey());
          listViewFlowNodeInstance.getJoinRelation().setParent(processInstance.getKey());
          store(listViewTemplate, client, processInstance, listViewFlowNodeInstance);
          storeChildDuplicates(
              listViewTemplate,
              client,
              processInstance,
              listViewFlowNodeInstance,
              "2026-07-12",
              "2026-07-13");

          final var flowNodeInstanceTemplate =
              resources.getIndexTemplateDescriptor(FlowNodeInstanceTemplate.class);

          final FlowNodeInstanceEntity flowNodeInstance =
              newFlowNodeInstanceEntity(listViewFlowNodeInstance.getKey())
                  .setProcessInstanceKey(processInstance.getKey())
                  .setRootProcessInstanceKey(processInstance.getKey());
          store(flowNodeInstanceTemplate, client, flowNodeInstance);
          storeDuplicates(
              flowNodeInstanceTemplate, client, flowNodeInstance, "2026-07-12", "2026-07-13");

          client.refresh(listViewTemplate.getFullQualifiedName() + "*");
          client.refresh(flowNodeInstanceTemplate.getFullQualifiedName() + "*");

          final var incidentTemplate = resources.getIndexTemplateDescriptor(IncidentTemplate.class);

          final IncidentEntity incidentEntity =
              newIncident()
                  .setProcessInstanceKey(processInstance.getKey())
                  .setFlowNodeInstanceKey(flowNodeInstance.getKey());

          store(incidentTemplate, client, incidentEntity);
          client.refresh(incidentTemplate.getFullQualifiedName());

          final var postImporterTemplate =
              resources.getIndexTemplateDescriptor(PostImporterQueueTemplate.class);

          store(
              postImporterTemplate,
              client,
              newPostImporterQueue()
                  .setIntent("CREATED")
                  .setKey(incidentEntity.getKey())
                  .setPosition(1L));

          client.refresh(postImporterTemplate.getFullQualifiedName());

          // when
          final var updated = job.execute();

          // then
          assertThat(updated).succeedsWithin(EXECUTE_TIMEOUT).isEqualTo(10);

          client.refresh(testPrefix);

          final var suffixes = List.of("", "2026-07-12", "2026-07-13");
          for (final var suffix : suffixes) {
            final var updatedProcessInstance =
                getFromIndex(listViewTemplate, client, processInstance, suffix);
            assertThat(updatedProcessInstance.isIncident()).isTrue();

            final var updatedListViewFlowNodeInstance =
                getChildFromIndex(
                    listViewTemplate, client, processInstance, listViewFlowNodeInstance, suffix);
            assertThat(updatedListViewFlowNodeInstance.isIncident()).isTrue();

            final var updatedFlowNodeInstance =
                getFromIndex(flowNodeInstanceTemplate, client, flowNodeInstance, suffix);
            assertThat(updatedFlowNodeInstance.isIncident()).isTrue();
          }
          final var updatedIncident = getFromIndex(incidentTemplate, client, incidentEntity);
          assertThat(updatedIncident.getState()).isEqualTo(IncidentState.ACTIVE);
          assertThat(updatedIncident.getTreePath())
              .isEqualTo(
                  String.format(
                      "%s/FNI_%d", processInstance.getTreePath(), flowNodeInstance.getKey()));

          assertThat(exporterMetadata.getIncidentQueueState()).isEqualTo(IncidentQueueState.of(1L));
          verifyIncidentNotificationsSent(incidentEntity);

          verify(exporterMetrics).recordIncidentUpdatesProcessed(1);
          verify(exporterMetrics).recordIncidentUpdatesDocumentsUpdated(10);
          verify(exporterMetrics).recordIncidentUpdatesDuplicateProcessInstances(2);
          verify(exporterMetrics).recordIncidentUpdatesDuplicateFlowNodeInstances(4);
          verify(exporterMetrics, never()).recordIncidentUpdatesDuplicateIncidents(anyInt());
        });
  }

  @TestTemplate
  void shouldSendNotificationsWhenRetryingAfterPartialNonIncidentBulkUpdateFailure(
      final ExporterConfiguration config, final SearchClientAdapter client) throws Exception {
    withTask(
        config,
        (job, resources) -> {
          final var listViewTemplate = resources.getIndexTemplateDescriptor(ListViewTemplate.class);

          final ProcessInstanceForListViewEntity processInstance = newProcessInstance();
          processInstance.setTreePath(
              String.format("PI_%d/FN_callActivity1", processInstance.getKey()));
          store(listViewTemplate, client, processInstance);

          final FlowNodeInstanceForListViewEntity listViewFlowNodeInstance =
              newFlowNodeInstanceForListViewEntity()
                  .setProcessInstanceKey(processInstance.getKey())
                  .setRootProcessInstanceKey(processInstance.getKey());
          listViewFlowNodeInstance.getJoinRelation().setParent(processInstance.getKey());
          store(listViewTemplate, client, processInstance, listViewFlowNodeInstance);

          final var flowNodeInstanceTemplate =
              resources.getIndexTemplateDescriptor(FlowNodeInstanceTemplate.class);

          final FlowNodeInstanceEntity flowNodeInstance =
              newFlowNodeInstanceEntity(listViewFlowNodeInstance.getKey())
                  .setProcessInstanceKey(processInstance.getKey())
                  .setRootProcessInstanceKey(processInstance.getKey());
          store(flowNodeInstanceTemplate, client, flowNodeInstance);

          client.refresh(listViewTemplate.getFullQualifiedName());
          client.refresh(flowNodeInstanceTemplate.getFullQualifiedName());

          final var incidentTemplate = resources.getIndexTemplateDescriptor(IncidentTemplate.class);

          final IncidentEntity incidentEntity =
              newIncident()
                  .setProcessInstanceKey(processInstance.getKey())
                  .setFlowNodeInstanceKey(flowNodeInstance.getKey());

          store(incidentTemplate, client, incidentEntity);
          client.refresh(incidentTemplate.getFullQualifiedName());

          final var postImporterTemplate =
              resources.getIndexTemplateDescriptor(PostImporterQueueTemplate.class);

          final PostImporterQueueEntity queueEntity =
              newPostImporterQueue()
                  .setIntent("CREATED")
                  .setKey(incidentEntity.getKey())
                  .setPosition(1L);

          store(postImporterTemplate, client, queueEntity);
          client.refresh(postImporterTemplate.getFullQualifiedName());

          errorInjectingRepository.setFailFlowNodeBulkUpdates(true);

          // when
          final var updatedFirst = job.execute();

          // then
          assertThat(updatedFirst)
              .failsWithin(EXECUTE_TIMEOUT)
              .withThrowableThat()
              .withRootCauseInstanceOf(ExporterException.class)
              .withMessageContaining("Simulated failure for flow node bulk updates");

          {
            client.refresh(testPrefix);

            verifyNoInteractions(incidentNotifier);

            // confirm some docs updated, but not all of them
            final var updatedProcessInstance =
                getFromIndex(listViewTemplate, client, processInstance);
            assertThat(updatedProcessInstance.isIncident()).isTrue();

            final var updatedListViewFlowNodeInstance =
                getChildFromIndex(
                    listViewTemplate, client, processInstance, listViewFlowNodeInstance);
            assertThat(updatedListViewFlowNodeInstance.isIncident()).isTrue();

            final var updatedFlowNodeInstance =
                getFromIndex(flowNodeInstanceTemplate, client, flowNodeInstance);
            assertThat(updatedFlowNodeInstance.isIncident()).isFalse();

            final var updatedIncident = getFromIndex(incidentTemplate, client, incidentEntity);
            assertThat(updatedIncident.getState()).isNull();
          }

          // given
          errorInjectingRepository.setFailFlowNodeBulkUpdates(false);

          // when
          final var updatedSecond = job.execute();

          // then
          assertThat(updatedSecond).succeedsWithin(EXECUTE_TIMEOUT).isEqualTo(2);

          client.refresh(testPrefix);

          final var updatedProcessInstance =
              getFromIndex(listViewTemplate, client, processInstance);
          assertThat(updatedProcessInstance.isIncident()).isTrue();

          final var updatedListViewFlowNodeInstance =
              getChildFromIndex(
                  listViewTemplate, client, processInstance, listViewFlowNodeInstance);
          assertThat(updatedListViewFlowNodeInstance.isIncident()).isTrue();

          final var updatedFlowNodeInstance =
              getFromIndex(flowNodeInstanceTemplate, client, flowNodeInstance);
          assertThat(updatedFlowNodeInstance.isIncident()).isTrue();

          final var updatedIncident = getFromIndex(incidentTemplate, client, incidentEntity);
          assertThat(updatedIncident.getTreePath())
              .isEqualTo(
                  String.format(
                      "%s/FNI_%d", processInstance.getTreePath(), flowNodeInstance.getKey()));
          assertThat(updatedIncident.getState()).isEqualTo(IncidentState.ACTIVE);

          assertThat(exporterMetadata.getIncidentQueueState()).isEqualTo(IncidentQueueState.of(1L));
          verifyIncidentNotificationsSent(incidentEntity);
        });
  }

  @TestTemplate
  void shouldSendNotificationsWhenRetryingAfterPartialIncidentBulkUpdateFailure(
      final ExporterConfiguration config, final SearchClientAdapter client) throws Exception {
    withTask(
        config,
        (job, resources) -> {
          // given
          final var listViewTemplate = resources.getIndexTemplateDescriptor(ListViewTemplate.class);

          final ProcessInstanceForListViewEntity processInstance1 = newProcessInstance();
          processInstance1.setTreePath(
              String.format("PI_%d/FN_callActivity1", processInstance1.getKey()));
          store(listViewTemplate, client, processInstance1);

          final ProcessInstanceForListViewEntity processInstance2 = newProcessInstance();
          processInstance2.setTreePath(
              String.format("PI_%d/FN_callActivity1", processInstance2.getKey()));
          store(listViewTemplate, client, processInstance2);

          final FlowNodeInstanceForListViewEntity listViewFlowNodeInstance1 =
              newFlowNodeInstanceForListViewEntity()
                  .setProcessInstanceKey(processInstance1.getKey())
                  .setRootProcessInstanceKey(processInstance1.getKey());
          listViewFlowNodeInstance1.getJoinRelation().setParent(processInstance1.getKey());

          final FlowNodeInstanceForListViewEntity listViewFlowNodeInstance2 =
              newFlowNodeInstanceForListViewEntity()
                  .setProcessInstanceKey(processInstance2.getKey())
                  .setRootProcessInstanceKey(processInstance2.getKey());
          listViewFlowNodeInstance2.getJoinRelation().setParent(processInstance2.getKey());

          store(listViewTemplate, client, processInstance1, listViewFlowNodeInstance1);
          store(listViewTemplate, client, processInstance2, listViewFlowNodeInstance2);

          final var flowNodeInstanceTemplate =
              resources.getIndexTemplateDescriptor(FlowNodeInstanceTemplate.class);

          final FlowNodeInstanceEntity flowNodeInstance1 =
              newFlowNodeInstanceEntity(listViewFlowNodeInstance1.getKey())
                  .setProcessInstanceKey(processInstance1.getKey())
                  .setRootProcessInstanceKey(processInstance1.getKey());

          final FlowNodeInstanceEntity flowNodeInstance2 =
              newFlowNodeInstanceEntity(listViewFlowNodeInstance2.getKey())
                  .setProcessInstanceKey(processInstance2.getKey())
                  .setRootProcessInstanceKey(processInstance2.getKey());

          store(flowNodeInstanceTemplate, client, flowNodeInstance1);
          store(flowNodeInstanceTemplate, client, flowNodeInstance2);

          client.refresh(listViewTemplate.getFullQualifiedName());
          client.refresh(flowNodeInstanceTemplate.getFullQualifiedName());

          final var incidentTemplate = resources.getIndexTemplateDescriptor(IncidentTemplate.class);

          final IncidentEntity incidentEntity1 =
              newIncident()
                  .setProcessInstanceKey(processInstance1.getKey())
                  .setFlowNodeInstanceKey(flowNodeInstance1.getKey());

          final IncidentEntity incidentEntity2 =
              newIncident()
                  .setProcessInstanceKey(processInstance2.getKey())
                  .setFlowNodeInstanceKey(flowNodeInstance2.getKey());

          store(incidentTemplate, client, incidentEntity1);
          store(incidentTemplate, client, incidentEntity2);
          client.refresh(incidentTemplate.getFullQualifiedName());

          final var postImporterTemplate =
              resources.getIndexTemplateDescriptor(PostImporterQueueTemplate.class);

          final PostImporterQueueEntity queueEntity1 =
              newPostImporterQueue("queue-1")
                  .setIntent("CREATED")
                  .setKey(incidentEntity1.getKey())
                  .setPosition(1L);

          final PostImporterQueueEntity queueEntity2 =
              newPostImporterQueue("queue-2")
                  .setIntent("CREATED")
                  .setKey(incidentEntity2.getKey())
                  .setPosition(2L);

          store(postImporterTemplate, client, queueEntity1);
          store(postImporterTemplate, client, queueEntity2);
          client.refresh(postImporterTemplate.getFullQualifiedName());

          errorInjectingRepository.addIncidentIdToFail(String.valueOf(incidentEntity1.getKey()));

          // when
          final var updatedFirst = job.execute();

          // then
          assertThat(updatedFirst)
              .failsWithin(EXECUTE_TIMEOUT)
              .withThrowableThat()
              .withCauseInstanceOf(ExporterException.class)
              .withRootCauseInstanceOf(IncidentPartialBulkUpdateException.class)
              .withMessageContaining("Not all incidents were updated during bulk update");

          {
            client.refresh(testPrefix);

            verifyLatestIncidentNotificationsSent(1, incidentEntity2);

            // confirm one incident updated, but not both
            final var updatedIncident1 = getFromIndex(incidentTemplate, client, incidentEntity1);
            assertThat(updatedIncident1.getState()).isNull();

            final var updatedIncident2 = getFromIndex(incidentTemplate, client, incidentEntity2);
            assertThat(updatedIncident2.getState()).isEqualTo(IncidentState.ACTIVE);
          }

          // given
          errorInjectingRepository.removeIncidentIdToFail(String.valueOf(incidentEntity1.getKey()));

          // when
          final var updatedSecond = job.execute();

          // then
          assertThat(updatedSecond).succeedsWithin(EXECUTE_TIMEOUT).isEqualTo(1);

          client.refresh(testPrefix);

          final var updatedIncident1 = getFromIndex(incidentTemplate, client, incidentEntity1);
          assertThat(updatedIncident1.getState()).isEqualTo(IncidentState.ACTIVE);

          final var updatedIncident2 = getFromIndex(incidentTemplate, client, incidentEntity2);
          assertThat(updatedIncident2.getState()).isEqualTo(IncidentState.ACTIVE);

          verifyLatestIncidentNotificationsSent(2, incidentEntity1);
        });
  }

  protected void storeDuplicates(
      final IndexDescriptor indexDescriptor,
      final SearchClientAdapter client,
      final ExporterEntity<?> entity,
      final String... suffixes)
      throws IOException {
    for (final String suffix : suffixes) {
      client.index(entity.getId(), indexDescriptor.getFullQualifiedName() + suffix, entity);
    }
  }

  protected void storeChildDuplicates(
      final IndexDescriptor indexDescriptor,
      final SearchClientAdapter client,
      final ExporterEntity<?> parent,
      final ExporterEntity<?> entity,
      final String... suffixes)
      throws IOException {
    for (final String suffix : suffixes) {
      client.index(
          entity.getId(), parent.getId(), indexDescriptor.getFullQualifiedName() + suffix, entity);
    }
  }

  private <T extends ExporterEntity<T>> T getFromIndex(
      final IndexTemplateDescriptor templateDescriptor,
      final SearchClientAdapter client,
      final T entity)
      throws IOException {
    return getFromIndex(templateDescriptor, client, entity, "");
  }

  private <T extends ExporterEntity<T>> T getFromIndex(
      final IndexTemplateDescriptor templateDescriptor,
      final SearchClientAdapter client,
      final T entity,
      final String suffix)
      throws IOException {
    return client.get(
        entity.getId(),
        templateDescriptor.getFullQualifiedName() + suffix,
        (Class<T>) entity.getClass());
  }

  private <T extends ExporterEntity<T>> T getChildFromIndex(
      final IndexTemplateDescriptor templateDescriptor,
      final SearchClientAdapter client,
      final ExporterEntity<?> parent,
      final T entity)
      throws IOException {
    return getChildFromIndex(templateDescriptor, client, parent, entity, "");
  }

  private <T extends ExporterEntity<T>> T getChildFromIndex(
      final IndexTemplateDescriptor templateDescriptor,
      final SearchClientAdapter client,
      final ExporterEntity<?> parent,
      final T entity,
      final String suffix)
      throws IOException {
    return client.get(
        entity.getId(),
        parent.getId(),
        templateDescriptor.getFullQualifiedName() + suffix,
        (Class<T>) entity.getClass());
  }

  private void verifyIncidentNotificationsSent(final IncidentEntity... incidents) {
    verifyLatestIncidentNotificationsSent(1, incidents);
  }

  private void verifyLatestIncidentNotificationsSent(
      final int expectedCount, final IncidentEntity... incidents) {
    final ArgumentCaptor<List<IncidentEntity>> captor = ArgumentCaptor.forClass(List.class);
    verify(incidentNotifier, times(expectedCount)).notifyAsync(captor.capture());

    // just checking the IDs as the other fields may have been updated in the meantime
    final List<String> expectedIds =
        Arrays.stream(incidents).map(IncidentEntity::getId).sorted().toList();
    final List<String> actualIds =
        captor.getAllValues().get(expectedCount - 1).stream()
            .map(IncidentEntity::getId)
            .sorted()
            .toList();
    assertThat(actualIds).isEqualTo(expectedIds);
  }

  private static ProcessInstanceForListViewEntity newProcessInstance() {
    return newProcessInstance(ID_GENERATOR.getAndIncrement());
  }

  private static ProcessInstanceForListViewEntity newProcessInstance(
      final long processInstanceKey) {
    return new ProcessInstanceForListViewEntity()
        .setId(String.valueOf(processInstanceKey))
        .setPartitionId(PARTITION_ID)
        .setKey(processInstanceKey)
        .setProcessDefinitionKey(9999L)
        .setBpmnProcessId("process-1");
  }

  private static FlowNodeInstanceForListViewEntity newFlowNodeInstanceForListViewEntity() {
    final var flowNodeInstanceKey = ID_GENERATOR.getAndIncrement();
    return new FlowNodeInstanceForListViewEntity()
        .setId(String.valueOf(flowNodeInstanceKey))
        .setPartitionId(PARTITION_ID)
        .setKey(flowNodeInstanceKey);
  }

  private static FlowNodeInstanceEntity newFlowNodeInstanceEntity(final long flowNodeInstanceKey) {
    return new FlowNodeInstanceEntity()
        .setId(String.valueOf(flowNodeInstanceKey))
        .setPartitionId(PARTITION_ID)
        .setKey(flowNodeInstanceKey);
  }

  private static IncidentEntity newIncident() {
    return newIncident(ID_GENERATOR.getAndIncrement());
  }

  private static IncidentEntity newIncident(final long incidentKey) {
    return new IncidentEntity()
        .setId(String.valueOf(incidentKey))
        .setPartitionId(PARTITION_ID)
        .setKey(incidentKey)
        .setErrorMessage("An error happened");
  }

  /** Stores a process instance and a pending, process instance level incident for it. */
  private IncidentEntity storeProcessInstanceLevelIncident(
      final ExporterResourceProvider resources, final SearchClientAdapter client)
      throws IOException {
    final var listViewTemplate = resources.getIndexTemplateDescriptor(ListViewTemplate.class);
    final var incidentTemplate = resources.getIndexTemplateDescriptor(IncidentTemplate.class);

    final ProcessInstanceForListViewEntity processInstance = newProcessInstance();
    processInstance.setTreePath(String.format("PI_%d", processInstance.getKey()));
    store(listViewTemplate, client, processInstance);

    final IncidentEntity incident =
        newIncident()
            .setProcessInstanceKey(processInstance.getKey())
            .setFlowNodeInstanceKey(processInstance.getKey());
    store(incidentTemplate, client, incident);
    return incident;
  }

  private static PostImporterQueueEntity newPendingIncidentUpdate(
      final IncidentEntity incident, final long position) {
    return newPostImporterQueue("queue-" + incident.getKey())
        .setIntent("CREATED")
        .setKey(incident.getKey())
        .setPosition(position);
  }

  private static PostImporterQueueEntity newPostImporterQueue() {
    return newPostImporterQueue("queue-1");
  }

  private static PostImporterQueueEntity newPostImporterQueue(final String id) {
    return new PostImporterQueueEntity()
        .setId(id)
        .setPartitionId(PARTITION_ID)
        .setActionType(PostImporterActionType.INCIDENT);
  }

  private IncidentUpdateRepository createIncidentUpdateRepository(
      final ExporterConfiguration config, final ExporterResourceProvider resourceProvider) {

    final var listViewTemplate =
        resourceProvider.getIndexTemplateDescriptor(ListViewTemplate.class);
    final var flowNodeTemplate =
        resourceProvider.getIndexTemplateDescriptor(FlowNodeInstanceTemplate.class);
    final var incidentTemplate =
        resourceProvider.getIndexTemplateDescriptor(IncidentTemplate.class);
    final var postImporterTemplate =
        resourceProvider.getIndexTemplateDescriptor(PostImporterQueueTemplate.class);
    final var operationTemplate =
        resourceProvider.getIndexTemplateDescriptor(OperationTemplate.class);
    final var isElasticsearch = ConnectionTypes.isElasticSearch(config.getConnect().getType());
    if (isElasticsearch) {
      return closeLater(
          new ElasticsearchIncidentUpdateRepository(
              PARTITION_ID,
              postImporterTemplate.getAlias(),
              postImporterTemplate.getFullQualifiedName(),
              incidentTemplate.getAlias(),
              listViewTemplate.getAlias(),
              listViewTemplate.getFullQualifiedName(),
              flowNodeTemplate.getAlias(),
              operationTemplate.getAlias(),
              () -> exportedPosition,
              createAsyncESClient(config),
              executor,
              LOGGER));
    } else {
      return closeLater(
          new OpenSearchIncidentUpdateRepository(
              PARTITION_ID,
              postImporterTemplate.getAlias(),
              postImporterTemplate.getFullQualifiedName(),
              incidentTemplate.getAlias(),
              listViewTemplate.getAlias(),
              listViewTemplate.getFullQualifiedName(),
              flowNodeTemplate.getAlias(),
              operationTemplate.getAlias(),
              () -> exportedPosition,
              createOSAsyncClient(config),
              executor,
              LOGGER));
    }
  }
}

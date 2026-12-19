/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.exporter.tasks.archiver;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.AdditionalAnswers.delegatesTo;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;

import co.elastic.clients.elasticsearch.ElasticsearchAsyncClient;
import co.elastic.clients.elasticsearch.core.BulkRequest;
import co.elastic.clients.elasticsearch.core.BulkResponse;
import co.elastic.clients.elasticsearch.core.ReindexRequest;
import co.elastic.clients.elasticsearch.core.ReindexResponse;
import com.fasterxml.jackson.core.type.TypeReference;
import io.camunda.exporter.ExporterResourceProvider;
import io.camunda.exporter.config.ConnectionTypes;
import io.camunda.exporter.config.ExporterConfiguration;
import io.camunda.exporter.tasks.util.FilterByKeysQuery;
import io.camunda.search.test.utils.SearchClientAdapter;
import io.camunda.search.test.utils.TestObjectMapper;
import io.camunda.webapps.schema.descriptors.IndexTemplateDescriptor;
import io.camunda.webapps.schema.descriptors.ProcessInstanceDependant;
import io.camunda.webapps.schema.descriptors.template.CaseTemplate;
import io.camunda.webapps.schema.descriptors.template.ListViewTemplate;
import io.camunda.webapps.schema.entities.ExporterEntity;
import io.camunda.webapps.schema.entities.cases.CaseEntity;
import io.camunda.webapps.schema.entities.cases.CaseStageEntity;
import io.camunda.webapps.schema.entities.listview.ProcessInstanceForListViewEntity;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Predicate;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.TestInstance.Lifecycle;
import org.junit.jupiter.api.TestTemplate;
import org.opensearch.client.opensearch.OpenSearchAsyncClient;
import org.opensearch.client.opensearch.generic.OpenSearchGenericClient;

@TestInstance(Lifecycle.PER_CLASS)
public class ProcessInstanceArchiverJobIT extends ArchiverJobIT<ProcessInstanceArchiverJob> {
  private static final int SUB_BATCH_SIZE = 10;

  @TestTemplate
  void shouldArchiveLoneProcessInstance(
      final ExporterConfiguration config, final SearchClientAdapter client) throws Exception {
    withTask(
        config,
        (job, resourceProvider) -> {
          // given
          final var listViewTemplate =
              resourceProvider.getIndexTemplateDescriptor(ListViewTemplate.class);

          final ProcessInstanceForListViewEntity processInstance =
              processInstanceForListViewEntity("2020-01-01T00:00:00+00:00");

          store(listViewTemplate, client, processInstance);

          client.refresh(testPrefix);

          // when
          final var archived = job.execute();

          // then
          assertThat(archived).succeedsWithin(EXECUTE_TIMEOUT).isEqualTo(1);

          // check that the process is no longer in the main index
          verifyMoved(listViewTemplate, client, processInstance, "2020-01-01");
        });
  }

  @TestTemplate
  void shouldOnlyArchiveOneBatchAtATime(
      final ExporterConfiguration config, final SearchClientAdapter client) throws Exception {
    final int batchSize = 5;
    config.getHistory().setRolloverBatchSize(batchSize);
    withTask(
        config,
        (job, resourceProvider) -> {
          // given
          final var listViewTemplate =
              resourceProvider.getIndexTemplateDescriptor(ListViewTemplate.class);

          final List<ProcessInstanceForListViewEntity> processInstances = new ArrayList<>();
          for (var i = 0; i < batchSize; i++) {
            processInstances.add(processInstanceForListViewEntity("2020-01-01T00:00:00+00:00"));
          }
          // slightly later end date, so should not be in first batch
          processInstances.add(processInstanceForListViewEntity("2020-01-01T00:00:10+00:00"));

          for (final var processInstance : processInstances) {
            store(listViewTemplate, client, processInstance);
          }

          client.refresh(testPrefix);

          // when
          final var archived = job.execute();

          // then
          assertThat(archived).succeedsWithin(EXECUTE_TIMEOUT).isEqualTo(5);

          // check that the first batch of processes are no longer in the main index
          for (var i = 0; i < batchSize; i++) {
            verifyMoved(listViewTemplate, client, processInstances.get(i), "2020-01-01");
          }
          // but the last doc is still there
          verifyNotMoved(listViewTemplate, client, processInstances.getLast());
        });
  }

  @TestTemplate
  void shouldOnlyArchiveFinishedProcessInstances(
      final ExporterConfiguration config, final SearchClientAdapter client) throws Exception {
    withTask(
        config,
        (job, resourceProvider) -> {
          // given
          final var listViewTemplate =
              resourceProvider.getIndexTemplateDescriptor(ListViewTemplate.class);

          final ProcessInstanceForListViewEntity finishedInstance =
              processInstanceForListViewEntity("2020-01-01T00:00:00+00:00");
          final ProcessInstanceForListViewEntity unfinishedInstance =
              processInstanceForListViewEntity(null);

          store(listViewTemplate, client, finishedInstance);
          store(listViewTemplate, client, unfinishedInstance);

          client.refresh(testPrefix);

          // when
          final var archived = job.execute();

          // then
          assertThat(archived).succeedsWithin(EXECUTE_TIMEOUT).isEqualTo(1);

          // check that the finished process is no longer in the main index
          verifyMoved(listViewTemplate, client, finishedInstance, "2020-01-01");
          verifyNotMoved(listViewTemplate, client, unfinishedInstance);
        });
  }

  @TestTemplate
  void shouldOnlyArchiveProcessInstancesCompletedAfterAWhile(
      final ExporterConfiguration config, final SearchClientAdapter client) throws Exception {
    withTask(
        config,
        (job, resourceProvider) -> {
          // given
          final var listViewTemplate =
              resourceProvider.getIndexTemplateDescriptor(ListViewTemplate.class);

          final ProcessInstanceForListViewEntity finishedInstance =
              processInstanceForListViewEntity("2020-01-01T00:00:00+00:00");
          final ProcessInstanceForListViewEntity notOldEnoughInstance =
              processInstanceForListViewEntity("2099-01-01T00:00:00+00:00");

          store(listViewTemplate, client, finishedInstance);
          store(listViewTemplate, client, notOldEnoughInstance);

          client.refresh(testPrefix);

          // when
          final var archived = job.execute();

          // then
          assertThat(archived).succeedsWithin(EXECUTE_TIMEOUT).isEqualTo(1);

          // check that the finished process is no longer in the main index
          verifyMoved(listViewTemplate, client, finishedInstance, "2020-01-01");
          verifyNotMoved(listViewTemplate, client, notOldEnoughInstance);
        });
  }

  @TestTemplate
  void shouldArchiveProcessInstanceAndDependentChildListViewEntities(
      final ExporterConfiguration config, final SearchClientAdapter client) throws Exception {
    withTask(
        config,
        (job, resourceProvider) -> {
          // given
          final var listViewTemplate =
              resourceProvider.getIndexTemplateDescriptor(ListViewTemplate.class);

          final ProcessInstanceForListViewEntity processInstance =
              processInstanceForListViewEntity("2020-01-01T00:00:00+00:00");

          final List<ExporterEntity<?>> childEntities =
              List.of(
                  flowNodeInstanceForListViewEntity(processInstance),
                  flowNodeInstanceForListViewEntity(processInstance),
                  variableForListViewEntity(processInstance));

          store(listViewTemplate, client, processInstance);
          for (final var child : childEntities) {
            store(listViewTemplate, client, processInstance, child);
          }

          client.refresh(testPrefix);

          // when
          final var archived = job.execute();

          // then
          assertThat(archived).succeedsWithin(EXECUTE_TIMEOUT).isEqualTo(1);

          // check that the process is no longer in the main index
          verifyMoved(listViewTemplate, client, processInstance, "2020-01-01");
          for (final var child : childEntities) {
            verifyMoved(listViewTemplate, client, processInstance, child, "2020-01-01");
          }
        });
  }

  @TestTemplate
  void shouldArchiveListViewEntitiesOfProcessInstanceWithoutJoinRelation(
      final ExporterConfiguration config, final SearchClientAdapter client) throws Exception {
    withTask(
        config,
        (job, resourceProvider) -> {
          // given - list view documents of the process instance that the activity and variable
          // moves do not match, because they have no join relation
          final var listViewTemplate =
              resourceProvider.getIndexTemplateDescriptor(ListViewTemplate.class);

          final ProcessInstanceForListViewEntity processInstance =
              processInstanceForListViewEntity("2020-01-01T00:00:00+00:00");

          final var flowNodeInstance = flowNodeInstanceForListViewEntity(processInstance);
          final var variable = variableForListViewEntity(processInstance);

          store(listViewTemplate, client, processInstance);
          storeWithoutJoinRelation(listViewTemplate, client, processInstance, flowNodeInstance);
          storeWithoutJoinRelation(listViewTemplate, client, processInstance, variable);

          // read back without the field, the entities keep their default relation, which has no
          // parent
          flowNodeInstance.getJoinRelation().setParent(null);
          variable.getJoinRelation().setParent(null);

          client.refresh(testPrefix);

          // when
          final var archived = job.execute();

          // then
          assertThat(archived).succeedsWithin(EXECUTE_TIMEOUT).isEqualTo(1);

          verifyMoved(listViewTemplate, client, processInstance, "2020-01-01");
          verifyMoved(listViewTemplate, client, processInstance, flowNodeInstance, "2020-01-01");
          verifyMoved(listViewTemplate, client, processInstance, variable, "2020-01-01");
        });
  }

  @TestTemplate
  void shouldArchiveCaseAndItsStageChildren(
      final ExporterConfiguration config, final SearchClientAdapter client) throws Exception {
    withTask(
        config,
        (job, resourceProvider) -> {
          // given
          final var listViewTemplate =
              resourceProvider.getIndexTemplateDescriptor(ListViewTemplate.class);
          final var caseTemplate = resourceProvider.getIndexTemplateDescriptor(CaseTemplate.class);

          final ProcessInstanceForListViewEntity processInstance =
              processInstanceForListViewEntity("2020-01-01T00:00:00+00:00");
          final CaseEntity caseEntity = caseEntity(processInstance);
          final List<CaseStageEntity> stages =
              List.of(caseStageEntity(caseEntity), caseStageEntity(caseEntity));

          store(listViewTemplate, client, processInstance);
          store(caseTemplate, client, caseEntity);
          for (final var stage : stages) {
            store(caseTemplate, client, caseEntity, stage);
          }

          client.refresh(testPrefix);

          // when
          final var archived = job.execute();

          // then
          assertThat(archived).succeedsWithin(EXECUTE_TIMEOUT).isEqualTo(1);

          // the stages are archived with their case, from the shard of their case
          verifyMoved(listViewTemplate, client, processInstance, "2020-01-01");
          verifyMoved(caseTemplate, client, caseEntity, "2020-01-01");
          for (final var stage : stages) {
            verifyMoved(caseTemplate, client, caseEntity, stage, "2020-01-01");
          }
        });
  }

  @TestTemplate
  void shouldArchiveProcessInstanceAndLargeNumberOfDependentChildListViewEntities(
      final ExporterConfiguration config, final SearchClientAdapter client) throws Exception {
    // set smaller reindex batch size to verify things work when multiple batches are needed
    config.getHistory().setReindexBatchSize(10);
    withTask(
        config,
        (job, resourceProvider) -> {
          // given
          final var listViewTemplate =
              resourceProvider.getIndexTemplateDescriptor(ListViewTemplate.class);

          final ProcessInstanceForListViewEntity processInstance =
              processInstanceForListViewEntity("2020-01-01T00:00:00+00:00");

          final List<ExporterEntity<?>> childEntities = new ArrayList<>();
          for (var i = 0; i < 90; i++) {
            childEntities.add(flowNodeInstanceForListViewEntity(processInstance));
            childEntities.add(variableForListViewEntity(processInstance));
          }

          store(listViewTemplate, client, processInstance);
          for (final var child : childEntities) {
            store(listViewTemplate, client, processInstance, child);
          }

          client.refresh(testPrefix);

          // when
          final var archived = job.execute();

          // then
          assertThat(archived).succeedsWithin(EXECUTE_TIMEOUT).isEqualTo(1);

          // check that the process is no longer in the main index
          verifyMoved(listViewTemplate, client, processInstance, "2020-01-01");
          for (final var child : childEntities) {
            verifyMoved(listViewTemplate, client, processInstance, child, "2020-01-01");
          }
        });
  }

  @TestTemplate
  void shouldOnlyArchiveFinishedProcessInstanceAndDependentChildListViewEntities(
      final ExporterConfiguration config, final SearchClientAdapter client) throws Exception {
    withTask(
        config,
        (job, resourceProvider) -> {
          // given
          final var listViewTemplate =
              resourceProvider.getIndexTemplateDescriptor(ListViewTemplate.class);

          final ProcessInstanceForListViewEntity finishedInstance =
              processInstanceForListViewEntity("2020-01-01T00:00:00+00:00");

          final List<ExporterEntity<?>> finishedChildEntities =
              List.of(
                  flowNodeInstanceForListViewEntity(finishedInstance),
                  flowNodeInstanceForListViewEntity(finishedInstance),
                  variableForListViewEntity(finishedInstance));

          store(listViewTemplate, client, finishedInstance);
          for (final var child : finishedChildEntities) {
            store(listViewTemplate, client, finishedInstance, child);
          }

          final ProcessInstanceForListViewEntity unfinishedInstance =
              processInstanceForListViewEntity(null);

          final List<ExporterEntity<?>> unfinishedChildEntities =
              List.of(
                  flowNodeInstanceForListViewEntity(unfinishedInstance),
                  flowNodeInstanceForListViewEntity(unfinishedInstance),
                  variableForListViewEntity(unfinishedInstance));

          store(listViewTemplate, client, unfinishedInstance);
          for (final var child : unfinishedChildEntities) {
            store(listViewTemplate, client, unfinishedInstance, child);
          }

          client.refresh(testPrefix);

          // when
          final var archived = job.execute();

          // then
          assertThat(archived).succeedsWithin(EXECUTE_TIMEOUT).isEqualTo(1);

          // check that the process is no longer in the main index
          verifyMoved(listViewTemplate, client, finishedInstance, "2020-01-01");
          for (final var child : finishedChildEntities) {
            verifyMoved(listViewTemplate, client, finishedInstance, child, "2020-01-01");
          }

          verifyNotMoved(listViewTemplate, client, unfinishedInstance);
          for (final var child : unfinishedChildEntities) {
            verifyNotMoved(listViewTemplate, client, unfinishedInstance, child);
          }
        });
  }

  @TestTemplate
  void shouldOnlyArchiveFinishedProcessInstanceAndProcessInstanceDependentEntities(
      final ExporterConfiguration config, final SearchClientAdapter client) throws Exception {
    withTask(
        config,
        (job, resourceProvider) -> {
          // given
          final var listViewTemplate =
              resourceProvider.getIndexTemplateDescriptor(ListViewTemplate.class);

          final ProcessInstanceForListViewEntity finishedInstance =
              processInstanceForListViewEntity("2020-01-01T00:00:00+00:00");

          final var finishedInstanceDependent =
              getProcessInstanceDependentEntities(resourceProvider, finishedInstance);

          store(listViewTemplate, client, finishedInstance);
          for (final var dependent : finishedInstanceDependent) {
            for (final var entity : dependent.entities()) {
              store(dependent.template(), client, entity);
            }
          }

          final ProcessInstanceForListViewEntity unfinishedInstance =
              processInstanceForListViewEntity(null);
          final var unfinishedInstanceDependent =
              getProcessInstanceDependentEntities(resourceProvider, unfinishedInstance);

          store(listViewTemplate, client, unfinishedInstance);
          for (final var dependent : unfinishedInstanceDependent) {
            for (final var entity : dependent.entities()) {
              store(dependent.template(), client, entity);
            }
          }

          client.refresh(testPrefix);

          // when
          final var archived = job.execute();

          // then
          assertThat(archived).succeedsWithin(EXECUTE_TIMEOUT).isEqualTo(1);

          // check that the process is no longer in the main index
          verifyMoved(listViewTemplate, client, finishedInstance, "2020-01-01");
          for (final var dependent : finishedInstanceDependent) {
            for (final var entity : dependent.entities()) {
              verifyMoved(dependent.template(), client, entity, "2020-01-01");
            }
          }

          verifyNotMoved(listViewTemplate, client, unfinishedInstance);
          for (final var dependent : unfinishedInstanceDependent) {
            for (final var entity : dependent.entities()) {
              verifyNotMoved(dependent.template(), client, entity);
            }
          }
        });
  }

  @TestTemplate
  void shouldArchiveProcessInstanceAndProcessInstanceDependentEntities(
      final ExporterConfiguration config, final SearchClientAdapter client) throws Exception {
    withTask(
        config,
        (job, resourceProvider) -> {
          // given
          final var listViewTemplate =
              resourceProvider.getIndexTemplateDescriptor(ListViewTemplate.class);

          final ProcessInstanceForListViewEntity processInstance =
              processInstanceForListViewEntity("2020-01-01T00:00:00+00:00");

          final var processInstanceDependent =
              getProcessInstanceDependentEntities(resourceProvider, processInstance);

          store(listViewTemplate, client, processInstance);
          for (final var dependent : processInstanceDependent) {
            for (final var entity : dependent.entities()) {
              store(dependent.template(), client, entity);
            }
          }

          client.refresh(testPrefix);

          // when
          final var archived = job.execute();

          // then
          assertThat(archived).succeedsWithin(EXECUTE_TIMEOUT).isEqualTo(1);

          // check that the process is no longer in the main index
          verifyMoved(listViewTemplate, client, processInstance, "2020-01-01");
          for (final var dependent : processInstanceDependent) {
            for (final var entity : dependent.entities()) {
              verifyMoved(dependent.template(), client, entity, "2020-01-01");
            }
          }
        });
  }

  @TestTemplate
  void shouldArchiveDependentEntitiesOfChildProcessInstanceWithItsRoot(
      final ExporterConfiguration config, final SearchClientAdapter client) throws Exception {
    withTask(
        config,
        (job, resourceProvider) -> {
          // given - a root and a child, both with an entity in every dependent index
          final var listViewTemplate =
              resourceProvider.getIndexTemplateDescriptor(ListViewTemplate.class);

          final var root = processInstanceForListViewEntity("2020-01-01T00:00:00+00:00");
          root.setRootProcessInstanceKey(root.getKey());
          final var child = processInstanceForListViewEntity("2020-01-01T00:00:00+00:00");
          child.setRootProcessInstanceKey(root.getKey());
          child.setParentProcessInstanceKey(root.getKey());

          final var dependents = new ArrayList<DependentEntities>();
          dependents.addAll(getProcessInstanceDependentEntities(resourceProvider, root));
          dependents.addAll(getProcessInstanceDependentEntities(resourceProvider, child));
          final List<ExporterEntity<?>> childListViewEntities =
              List.of(flowNodeInstanceForListViewEntity(child), variableForListViewEntity(child));

          store(listViewTemplate, client, root);
          store(listViewTemplate, client, child);
          for (final var entity : childListViewEntities) {
            store(listViewTemplate, client, child, entity);
          }
          for (final var dependent : dependents) {
            for (final var entity : dependent.entities()) {
              store(dependent.template(), client, entity);
            }
          }

          client.refresh(testPrefix);

          // when
          final var archived = job.execute();

          // then - the root is the only batch entry, and the entities of both instances moved
          assertThat(archived).succeedsWithin(EXECUTE_TIMEOUT).isEqualTo(1);

          verifyMoved(listViewTemplate, client, root, "2020-01-01");
          verifyMoved(listViewTemplate, client, child, "2020-01-01");
          for (final var entity : childListViewEntities) {
            verifyMoved(listViewTemplate, client, child, entity, "2020-01-01");
          }
          for (final var dependent : dependents) {
            for (final var entity : dependent.entities()) {
              verifyMoved(dependent.template(), client, entity, "2020-01-01");
            }
          }
        });
  }

  @TestTemplate
  void shouldNotDeleteDocumentsWhenReindexDoesNotFullySucceed(
      final ExporterConfiguration config, final SearchClientAdapter client) throws Exception {
    withTask(
        config,
        (job, resourceProvider) -> {
          // given - a finished process instance together with its dependent records
          final var listViewTemplate =
              resourceProvider.getIndexTemplateDescriptor(ListViewTemplate.class);
          final ProcessInstanceForListViewEntity processInstance =
              processInstanceForListViewEntity("2026-01-01T00:00:00+00:00");
          final var dependents =
              getProcessInstanceDependentEntities(resourceProvider, processInstance);

          store(listViewTemplate, client, processInstance);
          for (final var dependent : dependents) {
            for (final var entity : dependent.entities()) {
              store(dependent.template(), client, entity);
            }
          }
          client.refresh(testPrefix);

          // and - every dated destination index is pre-created with a write block, so the reindex
          // step cannot copy any document. Elasticsearch will report the rejected writes in
          // failures[] array in an HTTP 200 reindex response (no exception), which the archiver
          // must detect before deleting the source documents.
          final var datedSuffix = "2026-01-01";
          client.createIndexWithWriteBlock(listViewTemplate.getFullQualifiedName() + datedSuffix);
          for (final var dependent : dependents) {
            client.createIndexWithWriteBlock(
                dependent.template().getFullQualifiedName() + datedSuffix);
          }

          // when
          final var result = job.execute().toCompletableFuture();
          Awaitility.await("until the archive job has finished")
              .atMost(EXECUTE_TIMEOUT)
              .until(result::isDone);
          client.refresh(testPrefix);

          // then - nothing was copied to the write-blocked dated indices, so no source document may
          // have been deleted: the reindex failure must never lead to silent data loss
          verifyNotMoved(listViewTemplate, client, processInstance);
          for (final var dependent : dependents) {
            for (final var entity : dependent.entities()) {
              verifyNotMoved(dependent.template(), client, entity);
            }
          }

          // and - the failure must be surfaced to the caller instead of being silently swallowed
          assertThat(result).isCompletedExceptionally();
        });
  }

  @TestTemplate
  void shouldKeepRootUntilAllDescendantProcessInstancesAreArchived(
      final ExporterConfiguration config, final SearchClientAdapter client) throws Exception {
    // smaller than the hierarchy, so the descendants move in several sub-batches
    config.getHistory().setReindexBatchSize(10);
    withTask(
        config,
        (job, resourceProvider) -> {
          // given
          final var listViewTemplate =
              resourceProvider.getIndexTemplateDescriptor(ListViewTemplate.class);

          final var root = processInstanceForListViewEntity("2020-01-01T00:00:00+00:00");
          root.setRootProcessInstanceKey(root.getKey());
          final List<ProcessInstanceForListViewEntity> descendants = new ArrayList<>();
          for (var i = 0; i < 25; i++) {
            final var child = processInstanceForListViewEntity("2020-01-01T00:00:00+00:00");
            child.setRootProcessInstanceKey(root.getKey());
            child.setParentProcessInstanceKey(root.getKey());
            descendants.add(child);
          }

          store(listViewTemplate, client, root);
          for (final var descendant : descendants) {
            store(listViewTemplate, client, descendant);
          }
          client.refresh(testPrefix);

          // and - the move of the roots fails, as if the exporter stopped after the descendants
          final var repository = createArchiverRepository(config, resourceProvider);
          final var failingRepository = mock(ArchiverRepository.class, delegatesTo(repository));
          doReturn(CompletableFuture.failedFuture(new IllegalStateException("simulated failure")))
              .when(failingRepository)
              .moveDocumentsById(
                  eq(listViewTemplate.getFullQualifiedName()),
                  anyString(),
                  argThat(ProcessInstanceArchiverJobIT::isRootsMove),
                  any());
          final var failingJob = createArchiveJob(config, resourceProvider, failingRepository);

          // when
          final var failed = failingJob.execute();

          // then - every descendant has moved, but the root that selects the batch has not
          assertThat(failed).failsWithin(EXECUTE_TIMEOUT);
          client.refresh(testPrefix);
          for (final var descendant : descendants) {
            verifyMoved(listViewTemplate, client, descendant, "2020-01-01");
          }
          verifyNotMoved(listViewTemplate, client, root);

          // when - the next run selects the root again
          final var archived = job.execute();

          // then
          assertThat(archived).succeedsWithin(EXECUTE_TIMEOUT).isEqualTo(1);
          verifyMoved(listViewTemplate, client, root, "2020-01-01");
        });
  }

  @TestTemplate
  void shouldArchiveRemainingDescendantsAfterDescendantReindexFailed(
      final ExporterConfiguration config, final SearchClientAdapter client) throws Exception {
    shouldArchiveRemainingDescendantsAfterSubBatchFailed(config, client, FailingStep.REINDEX);
  }

  @TestTemplate
  void shouldArchiveRemainingDescendantsAfterDescendantDeleteFailed(
      final ExporterConfiguration config, final SearchClientAdapter client) throws Exception {
    shouldArchiveRemainingDescendantsAfterSubBatchFailed(config, client, FailingStep.DELETE);
  }

  private void shouldArchiveRemainingDescendantsAfterSubBatchFailed(
      final ExporterConfiguration config,
      final SearchClientAdapter client,
      final FailingStep failingStep)
      throws Exception {
    config.getHistory().setReindexBatchSize(SUB_BATCH_SIZE);
    // documents are moved in order of their id as a string; keeping the ids the same length makes
    // that the creation order, so the root lands in the first sub-batch, which is where moving it
    // together with its descendants would put it
    ID_GENERATOR.updateAndGet(id -> Math.max(id, 1_000_000L));
    withTask(
        config,
        (job, resourceProvider) -> {
          // given
          final var listViewTemplate =
              resourceProvider.getIndexTemplateDescriptor(ListViewTemplate.class);

          final var root = processInstanceForListViewEntity("2020-01-01T00:00:00+00:00");
          root.setRootProcessInstanceKey(root.getKey());
          final List<ProcessInstanceForListViewEntity> descendants = new ArrayList<>();
          for (var i = 0; i < 25; i++) {
            final var child = processInstanceForListViewEntity("2020-01-01T00:00:00+00:00");
            child.setRootProcessInstanceKey(root.getKey());
            child.setParentProcessInstanceKey(root.getKey());
            descendants.add(child);
          }

          store(listViewTemplate, client, root);
          for (final var descendant : descendants) {
            store(listViewTemplate, client, descendant);
          }
          client.refresh(testPrefix);

          // and - the second sub-batch moved out of the list view index fails
          final var failingRepository =
              createArchiverRepositoryFailingSecondSubBatch(
                  config, resourceProvider, listViewTemplate.getFullQualifiedName(), failingStep);
          final var failingJob = createArchiveJob(config, resourceProvider, failingRepository);

          // when
          final var failed = failingJob.execute();

          // then - only the first sub-batch has moved, and the root that selects the batch remains
          assertThat(failed).failsWithin(EXECUTE_TIMEOUT);
          client.refresh(testPrefix);
          verifyNotMoved(listViewTemplate, client, root);
          final var movedDescendants = descendants.subList(0, SUB_BATCH_SIZE);
          final var remainingDescendants = descendants.subList(SUB_BATCH_SIZE, descendants.size());
          // the lifecycle policy is only applied once a move completes, so verifyMoved cannot be
          // used until the next run has finished
          for (final var descendant : movedDescendants) {
            assertThat(
                    client.get(
                        descendant.getId(),
                        null,
                        listViewTemplate.getFullQualifiedName(),
                        ProcessInstanceForListViewEntity.class))
                .describedAs("Expected %s to have left the main index", descendant)
                .isNull();
          }
          for (final var descendant : remainingDescendants) {
            verifyNotMoved(listViewTemplate, client, descendant);
          }

          // when - the next run selects the root again
          final var archived = job.execute();

          // then
          assertThat(archived).succeedsWithin(EXECUTE_TIMEOUT).isEqualTo(1);
          for (final var descendant : descendants) {
            verifyMoved(listViewTemplate, client, descendant, "2020-01-01");
          }
          verifyMoved(listViewTemplate, client, root, "2020-01-01");
        });
  }

  /**
   * Creates a repository whose search client fails the given step for the second sub-batch moved
   * out of the source index. Each sub-batch is one reindex request followed by one bulk delete.
   */
  private ArchiverRepository createArchiverRepositoryFailingSecondSubBatch(
      final ExporterConfiguration config,
      final ExporterResourceProvider resourceProvider,
      final String sourceIndex,
      final FailingStep failingStep) {
    final var subBatches = new AtomicInteger();
    final Predicate<String> isSecondSubBatch =
        index -> sourceIndex.equals(index) && subBatches.incrementAndGet() == 2;

    if (ConnectionTypes.isElasticSearch(config.getConnect().getType())) {
      final var client = createAsyncESClient(config);
      final var failingClient =
          new ElasticsearchAsyncClient(client._transport(), client._transportOptions()) {
            @Override
            public CompletableFuture<ReindexResponse> reindex(final ReindexRequest request) {
              return failingStep == FailingStep.REINDEX
                      && isSecondSubBatch.test(request.source().index().getFirst())
                  ? simulatedFailure()
                  : super.reindex(request);
            }

            @Override
            public CompletableFuture<BulkResponse> bulk(final BulkRequest request) {
              return failingStep == FailingStep.DELETE && isSecondSubBatch.test(request.index())
                  ? simulatedFailure()
                  : super.bulk(request);
            }
          };
      return closeLater(
          new ElasticsearchArchiverRepository(
              PARTITION_ID,
              config.getHistory(),
              resourceProvider,
              failingClient,
              executor,
              exporterMetrics,
              LOGGER));
    }

    final var client = createOSAsyncClient(config);
    final var failingClient =
        new OpenSearchAsyncClient(client._transport(), client._transportOptions()) {
          @Override
          public CompletableFuture<org.opensearch.client.opensearch.core.ReindexResponse> reindex(
              final org.opensearch.client.opensearch.core.ReindexRequest request)
              throws IOException {
            return failingStep == FailingStep.REINDEX
                    && isSecondSubBatch.test(request.source().index().getFirst())
                ? simulatedFailure()
                : super.reindex(request);
          }

          @Override
          public CompletableFuture<org.opensearch.client.opensearch.core.BulkResponse> bulk(
              final org.opensearch.client.opensearch.core.BulkRequest request) throws IOException {
            return failingStep == FailingStep.DELETE && isSecondSubBatch.test(request.index())
                ? simulatedFailure()
                : super.bulk(request);
          }
        };
    final var genericClient =
        new OpenSearchGenericClient(failingClient._transport(), failingClient._transportOptions());
    return closeLater(
        new OpenSearchArchiverRepository(
            PARTITION_ID,
            config.getHistory(),
            resourceProvider,
            failingClient,
            genericClient,
            executor,
            exporterMetrics,
            LOGGER));
  }

  /**
   * Stores the child routed to its parent like {@link #store}, but without the join relation field.
   * Setting it to null is not enough: the join field mapping rejects an explicit null.
   */
  private void storeWithoutJoinRelation(
      final IndexTemplateDescriptor templateDescriptor,
      final SearchClientAdapter client,
      final ExporterEntity<?> parent,
      final ExporterEntity<?> child)
      throws IOException {
    final Map<String, Object> document =
        TestObjectMapper.objectMapper().convertValue(child, new TypeReference<>() {});
    document.remove(ListViewTemplate.JOIN_RELATION);
    client.index(
        child.getId(), parent.getId(), templateDescriptor.getFullQualifiedName(), document);
  }

  private static <T> CompletableFuture<T> simulatedFailure() {
    return CompletableFuture.failedFuture(new IllegalStateException("simulated failure"));
  }

  private static boolean isRootsMove(final FilterByKeysQuery<String> filter) {
    return filter != null
        && List.of(ListViewTemplate.PROCESS_INSTANCE_JOIN_RELATION)
            .equals(filter.inclusionFilters().get(ListViewTemplate.JOIN_RELATION))
        && filter.excludedKeysByField().isEmpty();
  }

  @TestTemplate
  void shouldHaveProcessInstanceDependentEntitiesSpecifiedInTests(
      final ExporterConfiguration config, final SearchClientAdapter client) throws Exception {
    verifyDependentEntitiesSpecifiedInTests(config);
  }

  @Override
  ProcessInstanceArchiverJob createArchiveJob(
      final ExporterConfiguration config,
      final ExporterResourceProvider resourceProvider,
      final ArchiverRepository repository) {

    final var dependantTemplates =
        resourceProvider.getIndexTemplateDescriptors().stream()
            .filter(ProcessInstanceDependant.class::isInstance)
            .map(ProcessInstanceDependant.class::cast)
            .toList();

    return new ProcessInstanceArchiverJob(
        config.getHistory(),
        repository,
        resourceProvider.getIndexTemplateDescriptor(ListViewTemplate.class),
        dependantTemplates,
        exporterMetrics,
        LOGGER,
        executor);
  }

  private enum FailingStep {
    REINDEX,
    DELETE
  }
}

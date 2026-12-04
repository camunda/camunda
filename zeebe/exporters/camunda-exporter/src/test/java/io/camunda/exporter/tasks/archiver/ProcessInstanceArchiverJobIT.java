/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.exporter.tasks.archiver;

import static org.assertj.core.api.Assertions.assertThat;

import io.camunda.exporter.ExporterResourceProvider;
import io.camunda.exporter.config.ExporterConfiguration;
import io.camunda.search.test.utils.SearchClientAdapter;
import io.camunda.webapps.schema.descriptors.IndexTemplateDescriptor;
import io.camunda.webapps.schema.descriptors.ProcessInstanceDependant;
import io.camunda.webapps.schema.descriptors.template.AgentHistoryTemplate;
import io.camunda.webapps.schema.descriptors.template.AgentInstanceTemplate;
import io.camunda.webapps.schema.descriptors.template.AuditLogTemplate;
import io.camunda.webapps.schema.descriptors.template.CaseTemplate;
import io.camunda.webapps.schema.descriptors.template.CorrelatedMessageSubscriptionTemplate;
import io.camunda.webapps.schema.descriptors.template.DecisionInstanceTemplate;
import io.camunda.webapps.schema.descriptors.template.FlowNodeInstanceTemplate;
import io.camunda.webapps.schema.descriptors.template.IncidentTemplate;
import io.camunda.webapps.schema.descriptors.template.JobTemplate;
import io.camunda.webapps.schema.descriptors.template.ListViewTemplate;
import io.camunda.webapps.schema.descriptors.template.MessageSubscriptionTemplate;
import io.camunda.webapps.schema.descriptors.template.OperationTemplate;
import io.camunda.webapps.schema.descriptors.template.PostImporterQueueTemplate;
import io.camunda.webapps.schema.descriptors.template.SequenceFlowTemplate;
import io.camunda.webapps.schema.descriptors.template.SnapshotTaskVariableTemplate;
import io.camunda.webapps.schema.descriptors.template.TaskTemplate;
import io.camunda.webapps.schema.descriptors.template.VariableHistoryTemplate;
import io.camunda.webapps.schema.descriptors.template.VariableTemplate;
import io.camunda.webapps.schema.descriptors.template.WaitStateTemplate;
import io.camunda.webapps.schema.entities.CorrelatedMessageSubscriptionEntity;
import io.camunda.webapps.schema.entities.ExporterEntity;
import io.camunda.webapps.schema.entities.JobEntity;
import io.camunda.webapps.schema.entities.SequenceFlowEntity;
import io.camunda.webapps.schema.entities.VariableEntity;
import io.camunda.webapps.schema.entities.agenthistory.AgentHistoryEntity;
import io.camunda.webapps.schema.entities.agentinstance.AgentInstanceEntity;
import io.camunda.webapps.schema.entities.auditlog.AuditLogEntity;
import io.camunda.webapps.schema.entities.cases.CaseEntity;
import io.camunda.webapps.schema.entities.cases.CaseJoinRelation;
import io.camunda.webapps.schema.entities.cases.CaseStageEntity;
import io.camunda.webapps.schema.entities.dmn.DecisionInstanceEntity;
import io.camunda.webapps.schema.entities.flownode.FlowNodeInstanceEntity;
import io.camunda.webapps.schema.entities.incident.IncidentEntity;
import io.camunda.webapps.schema.entities.listview.FlowNodeInstanceForListViewEntity;
import io.camunda.webapps.schema.entities.listview.ProcessInstanceForListViewEntity;
import io.camunda.webapps.schema.entities.listview.VariableForListViewEntity;
import io.camunda.webapps.schema.entities.messagesubscription.MessageSubscriptionEntity;
import io.camunda.webapps.schema.entities.operation.OperationEntity;
import io.camunda.webapps.schema.entities.post.PostImporterQueueEntity;
import io.camunda.webapps.schema.entities.usertask.SnapshotTaskVariableEntity;
import io.camunda.webapps.schema.entities.usertask.TaskEntity;
import io.camunda.webapps.schema.entities.variablehistory.VariableHistoryEntity;
import io.camunda.webapps.schema.entities.waitstate.WaitStateEntity;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Collectors;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.TestInstance.Lifecycle;
import org.junit.jupiter.api.TestTemplate;

@TestInstance(Lifecycle.PER_CLASS)
public class ProcessInstanceArchiverJobIT extends ArchiverJobIT<ProcessInstanceArchiverJob> {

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
  void shouldHaveProcessInstanceDependentEntitiesSpecifiedInTests(
      final ExporterConfiguration config, final SearchClientAdapter client) throws Exception {
    withTask(
        config,
        (job, resourceProvider) -> {
          // given
          final var expectedProcessInstanceDependent =
              resourceProvider.getIndexTemplateDescriptors().stream()
                  .filter(ProcessInstanceDependant.class::isInstance)
                  .collect(Collectors.toSet());

          final ProcessInstanceForListViewEntity processInstance =
              processInstanceForListViewEntity("2020-01-01T00:00:00+00:00");

          // when
          final var processInstanceDependent =
              getProcessInstanceDependentEntities(resourceProvider, processInstance).stream()
                  .map(DependentEntities::template)
                  .collect(Collectors.toSet());

          // then
          assertThat(processInstanceDependent).isEqualTo(expectedProcessInstanceDependent);
        });
  }

  private List<DependentEntities> getProcessInstanceDependentEntities(
      final ExporterResourceProvider resourceProvider,
      final ProcessInstanceForListViewEntity processInstance) {
    return List.of(
        new DependentEntities(
            resourceProvider.getIndexTemplateDescriptor(FlowNodeInstanceTemplate.class),
            List.of(
                flowNodeInstanceEntity(processInstance), flowNodeInstanceEntity(processInstance))),
        new DependentEntities(
            resourceProvider.getIndexTemplateDescriptor(VariableTemplate.class),
            List.of(variableEntity(processInstance))),
        new DependentEntities(
            resourceProvider.getIndexTemplateDescriptor(IncidentTemplate.class),
            List.of(incidentEntity(processInstance))),
        new DependentEntities(
            resourceProvider.getIndexTemplateDescriptor(JobTemplate.class),
            List.of(jobEntity(processInstance))),
        new DependentEntities(
            resourceProvider.getIndexTemplateDescriptor(OperationTemplate.class),
            List.of(operationEntity(processInstance))),
        new DependentEntities(
            resourceProvider.getIndexTemplateDescriptor(MessageSubscriptionTemplate.class),
            List.of(messageSubscriptionEntity(processInstance))),
        new DependentEntities(
            resourceProvider.getIndexTemplateDescriptor(
                CorrelatedMessageSubscriptionTemplate.class),
            List.of(correlatedMessageSubscriptionEntity(processInstance))),
        new DependentEntities(
            resourceProvider.getIndexTemplateDescriptor(SequenceFlowTemplate.class),
            List.of(sequenceFlowEntity(processInstance))),
        new DependentEntities(
            resourceProvider.getIndexTemplateDescriptor(PostImporterQueueTemplate.class),
            List.of(postImporterQueueEntity(processInstance))),
        new DependentEntities(
            resourceProvider.getIndexTemplateDescriptor(SnapshotTaskVariableTemplate.class),
            List.of(snapshotTaskVariableEntity(processInstance))),
        new DependentEntities(
            resourceProvider.getIndexTemplateDescriptor(DecisionInstanceTemplate.class),
            List.of(decisionInstanceEntity(processInstance))),
        new DependentEntities(
            resourceProvider.getIndexTemplateDescriptor(AuditLogTemplate.class),
            List.of(auditLogEntity(processInstance))),
        new DependentEntities(
            resourceProvider.getIndexTemplateDescriptor(WaitStateTemplate.class),
            List.of(waitStateEntity(processInstance))),
        new DependentEntities(
            resourceProvider.getIndexTemplateDescriptor(TaskTemplate.class),
            List.of(taskEntity(processInstance))),
        new DependentEntities(
            resourceProvider.getIndexTemplateDescriptor(AgentInstanceTemplate.class),
            List.of(agentInstanceEntity(processInstance))),
        new DependentEntities(
            resourceProvider.getIndexTemplateDescriptor(AgentHistoryTemplate.class),
            List.of(agentHistoryEntity(processInstance))),
        new DependentEntities(
            resourceProvider.getIndexTemplateDescriptor(VariableHistoryTemplate.class),
            List.of(variableHistoryEntity(processInstance))),
        new DependentEntities(
            resourceProvider.getIndexTemplateDescriptor(CaseTemplate.class),
            List.of(caseEntity(processInstance))));
  }

  private ProcessInstanceForListViewEntity processInstanceForListViewEntity(final String endDate) {
    final ProcessInstanceForListViewEntity processInstance = new ProcessInstanceForListViewEntity();
    final long id = ID_GENERATOR.incrementAndGet();
    processInstance.setId(String.valueOf(id));
    processInstance.setKey(id);
    processInstance.setPartitionId(PARTITION_ID);
    if (endDate != null) {
      processInstance.setEndDate(OffsetDateTime.parse(endDate));
    }

    return processInstance;
  }

  private FlowNodeInstanceForListViewEntity flowNodeInstanceForListViewEntity(
      final ProcessInstanceForListViewEntity processInstance) {
    final FlowNodeInstanceForListViewEntity entity = create(FlowNodeInstanceForListViewEntity::new);
    entity.setProcessInstanceKey(processInstance.getKey());
    entity.setRootProcessInstanceKey(processInstance.getKey());
    entity.getJoinRelation().setParent(processInstance.getKey());

    return entity;
  }

  private VariableForListViewEntity variableForListViewEntity(
      final ProcessInstanceForListViewEntity processInstance) {
    final VariableForListViewEntity entity = create(VariableForListViewEntity::new);
    entity.setProcessInstanceKey(processInstance.getKey());
    entity.setRootProcessInstanceKey(processInstance.getKey());
    entity.getJoinRelation().setParent(processInstance.getKey());

    return entity;
  }

  private FlowNodeInstanceEntity flowNodeInstanceEntity(
      final ProcessInstanceForListViewEntity processInstance) {
    final FlowNodeInstanceEntity entity = create(FlowNodeInstanceEntity::new);
    entity.setProcessInstanceKey(processInstance.getKey());
    entity.setRootProcessInstanceKey(processInstance.getKey());

    return entity;
  }

  private VariableEntity variableEntity(final ProcessInstanceForListViewEntity processInstance) {
    final VariableEntity entity = create(VariableEntity::new);
    entity.setProcessInstanceKey(processInstance.getKey());
    entity.setRootProcessInstanceKey(processInstance.getKey());

    return entity;
  }

  private IncidentEntity incidentEntity(final ProcessInstanceForListViewEntity processInstance) {
    final IncidentEntity entity = create(IncidentEntity::new);
    entity.setProcessInstanceKey(processInstance.getKey());
    entity.setRootProcessInstanceKey(processInstance.getKey());
    entity.setErrorMessage("Error message");

    return entity;
  }

  private JobEntity jobEntity(final ProcessInstanceForListViewEntity processInstance) {
    final JobEntity entity = create(JobEntity::new);
    entity.setProcessInstanceKey(processInstance.getKey());
    entity.setRootProcessInstanceKey(processInstance.getKey());

    return entity;
  }

  private OperationEntity operationEntity(final ProcessInstanceForListViewEntity processInstance) {
    final OperationEntity entity = create(OperationEntity::new);
    entity.setProcessInstanceKey(processInstance.getKey());
    entity.setRootProcessInstanceKey(processInstance.getKey());

    return entity;
  }

  private MessageSubscriptionEntity messageSubscriptionEntity(
      final ProcessInstanceForListViewEntity processInstance) {
    final MessageSubscriptionEntity entity = create(MessageSubscriptionEntity::new);
    entity.setProcessInstanceKey(processInstance.getKey());
    entity.setRootProcessInstanceKey(processInstance.getKey());

    return entity;
  }

  private CorrelatedMessageSubscriptionEntity correlatedMessageSubscriptionEntity(
      final ProcessInstanceForListViewEntity processInstance) {
    final CorrelatedMessageSubscriptionEntity entity =
        create(CorrelatedMessageSubscriptionEntity::new);
    entity.setProcessInstanceKey(processInstance.getKey());
    entity.setRootProcessInstanceKey(processInstance.getKey());

    return entity;
  }

  private SequenceFlowEntity sequenceFlowEntity(
      final ProcessInstanceForListViewEntity processInstance) {
    final SequenceFlowEntity entity = create(SequenceFlowEntity::new);
    entity.setProcessInstanceKey(processInstance.getKey());
    entity.setRootProcessInstanceKey(processInstance.getKey());
    return entity;
  }

  private PostImporterQueueEntity postImporterQueueEntity(
      final ProcessInstanceForListViewEntity processInstance) {
    final PostImporterQueueEntity entity = create(PostImporterQueueEntity::new);
    entity.setProcessInstanceKey(processInstance.getKey());
    entity.setRootProcessInstanceKey(processInstance.getKey());
    return entity;
  }

  private SnapshotTaskVariableEntity snapshotTaskVariableEntity(
      final ProcessInstanceForListViewEntity processInstance) {
    final SnapshotTaskVariableEntity entity = create(SnapshotTaskVariableEntity::new);
    entity.setProcessInstanceKey(processInstance.getKey());
    entity.setRootProcessInstanceKey(processInstance.getKey());
    return entity;
  }

  private DecisionInstanceEntity decisionInstanceEntity(
      final ProcessInstanceForListViewEntity processInstance) {
    final DecisionInstanceEntity entity = create(DecisionInstanceEntity::new);
    entity.setProcessInstanceKey(processInstance.getKey());
    entity.setRootProcessInstanceKey(processInstance.getKey());
    return entity;
  }

  private AuditLogEntity auditLogEntity(final ProcessInstanceForListViewEntity processInstance) {
    final AuditLogEntity entity = create(AuditLogEntity::new);
    entity.setProcessInstanceKey(processInstance.getKey());
    entity.setRootProcessInstanceKey(processInstance.getKey());
    return entity;
  }

  private WaitStateEntity waitStateEntity(final ProcessInstanceForListViewEntity processInstance) {
    final WaitStateEntity entity = create(WaitStateEntity::new);
    entity.setProcessInstanceKey(processInstance.getKey());
    entity.setRootProcessInstanceKey(processInstance.getKey());
    return entity;
  }

  private TaskEntity taskEntity(final ProcessInstanceForListViewEntity processInstance) {
    final TaskEntity entity = create(TaskEntity::new);
    entity.setProcessInstanceId(String.valueOf(processInstance.getKey()));
    entity.setRootProcessInstanceKey(processInstance.getKey());
    return entity;
  }

  private AgentInstanceEntity agentInstanceEntity(
      final ProcessInstanceForListViewEntity processInstance) {
    final AgentInstanceEntity entity = create(AgentInstanceEntity::new);
    entity.setProcessInstanceKey(processInstance.getKey());
    entity.setRootProcessInstanceKey(processInstance.getKey());
    return entity;
  }

  private AgentHistoryEntity agentHistoryEntity(
      final ProcessInstanceForListViewEntity processInstance) {
    final AgentHistoryEntity entity = create(AgentHistoryEntity::new);
    entity.setProcessInstanceKey(processInstance.getKey());
    entity.setRootProcessInstanceKey(processInstance.getKey());
    return entity;
  }

  private VariableHistoryEntity variableHistoryEntity(
      final ProcessInstanceForListViewEntity processInstance) {
    final VariableHistoryEntity entity = create(VariableHistoryEntity::new);
    entity.setProcessInstanceKey(processInstance.getKey());
    entity.setRootProcessInstanceKey(processInstance.getKey());
    return entity;
  }

  private CaseEntity caseEntity(final ProcessInstanceForListViewEntity processInstance) {
    final CaseEntity entity = create(CaseEntity::new);
    entity.setProcessInstanceKey(processInstance.getKey());
    entity.setRootProcessInstanceKey(processInstance.getKey());
    entity.setCaseKey(Long.parseLong(entity.getId()));
    entity.setJoin(new CaseJoinRelation(CaseTemplate.CASE_JOIN_RELATION));
    return entity;
  }

  private CaseStageEntity caseStageEntity(final CaseEntity caseEntity) {
    final CaseStageEntity entity = create(CaseStageEntity::new);
    entity.setProcessInstanceKey(caseEntity.getProcessInstanceKey());
    entity.setRootProcessInstanceKey(caseEntity.getRootProcessInstanceKey());
    entity.setCaseKey(caseEntity.getCaseKey());
    entity.setJoin(new CaseJoinRelation(CaseTemplate.STAGE_JOIN_RELATION, caseEntity.getCaseKey()));
    return entity;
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

  record DependentEntities(IndexTemplateDescriptor template, List<ExporterEntity<?>> entities) {}
}

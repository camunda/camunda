/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.exporter.tasks;

import static io.camunda.zeebe.exporter.common.tasks.BackgroundTaskManager.buildThreadFactory;
import static io.camunda.zeebe.exporter.common.tasks.BackgroundTaskManager.configureExecutor;
import static io.camunda.zeebe.protocol.Protocol.START_PARTITION_ID;

import co.elastic.clients.elasticsearch.ElasticsearchAsyncClient;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.camunda.exporter.ExporterMetadata;
import io.camunda.exporter.ExporterResourceProvider;
import io.camunda.exporter.config.ExporterConfiguration;
import io.camunda.exporter.config.ExporterConfiguration.HistoryConfiguration;
import io.camunda.exporter.index.TargetIndexLocator;
import io.camunda.exporter.metrics.CamundaExporterMetrics;
import io.camunda.exporter.notifier.IncidentNotifier;
import io.camunda.exporter.tasks.archiver.ApplyRolloverPeriodJob;
import io.camunda.exporter.tasks.archiver.ArchiverRepository;
import io.camunda.exporter.tasks.archiver.AuditLogArchiverJob;
import io.camunda.exporter.tasks.archiver.AuditLogArchiverRepository;
import io.camunda.exporter.tasks.archiver.BatchOperationArchiverJob;
import io.camunda.exporter.tasks.archiver.ElasticsearchArchiverRepository;
import io.camunda.exporter.tasks.archiver.ElasticsearchAuditLogArchiverRepository;
import io.camunda.exporter.tasks.archiver.JobBatchMetricsArchiverJob;
import io.camunda.exporter.tasks.archiver.OpenSearchArchiverRepository;
import io.camunda.exporter.tasks.archiver.OpensearchAuditLogArchiverRepository;
import io.camunda.exporter.tasks.archiver.ProcessInstanceArchiverJob;
import io.camunda.exporter.tasks.archiver.ProcessInstanceToBeArchivedCountJob;
import io.camunda.exporter.tasks.archiver.StandaloneDecisionArchiverJob;
import io.camunda.exporter.tasks.archiver.UsageMetricArchiverJob;
import io.camunda.exporter.tasks.archiver.UsageMetricTUArchiverJob;
import io.camunda.exporter.tasks.batchoperations.BatchOperationUpdateRepository;
import io.camunda.exporter.tasks.batchoperations.BatchOperationUpdateTask;
import io.camunda.exporter.tasks.batchoperations.ElasticsearchBatchOperationUpdateRepository;
import io.camunda.exporter.tasks.batchoperations.OpensearchBatchOperationUpdateRepository;
import io.camunda.exporter.tasks.deletion.DeletionRepository;
import io.camunda.exporter.tasks.deletion.ElasticsearchDeletionRepository;
import io.camunda.exporter.tasks.deletion.OpensearchDeletionRepository;
import io.camunda.exporter.tasks.deletion.ProcessInstanceDeleterJob;
import io.camunda.exporter.tasks.historydeletion.ElasticsearchHistoryDeletionRepository;
import io.camunda.exporter.tasks.historydeletion.HistoryDeletionJob;
import io.camunda.exporter.tasks.historydeletion.HistoryDeletionRepository;
import io.camunda.exporter.tasks.historydeletion.OpenSearchHistoryDeletionRepository;
import io.camunda.exporter.tasks.incident.ElasticsearchIncidentUpdateRepository;
import io.camunda.exporter.tasks.incident.IncidentUpdateRepository;
import io.camunda.exporter.tasks.incident.IncidentUpdateTask;
import io.camunda.exporter.tasks.incident.OpenSearchIncidentUpdateRepository;
import io.camunda.exporter.tasks.incident.PendingIncidentUpdateCountTask;
import io.camunda.search.connect.es.ElasticsearchConnector;
import io.camunda.search.connect.os.OpensearchConnector;
import io.camunda.webapps.schema.descriptors.BatchOperationDependant;
import io.camunda.webapps.schema.descriptors.DecisionInstanceDependant;
import io.camunda.webapps.schema.descriptors.ProcessInstanceDependant;
import io.camunda.webapps.schema.descriptors.index.AuditLogCleanupIndex;
import io.camunda.webapps.schema.descriptors.template.AuditLogTemplate;
import io.camunda.webapps.schema.descriptors.template.BatchOperationTemplate;
import io.camunda.webapps.schema.descriptors.template.DecisionInstanceTemplate;
import io.camunda.webapps.schema.descriptors.template.FlowNodeInstanceTemplate;
import io.camunda.webapps.schema.descriptors.template.IncidentTemplate;
import io.camunda.webapps.schema.descriptors.template.JobMetricsBatchTemplate;
import io.camunda.webapps.schema.descriptors.template.ListViewTemplate;
import io.camunda.webapps.schema.descriptors.template.OperationTemplate;
import io.camunda.webapps.schema.descriptors.template.PostImporterQueueTemplate;
import io.camunda.webapps.schema.descriptors.template.UsageMetricTUTemplate;
import io.camunda.webapps.schema.descriptors.template.UsageMetricTemplate;
import io.camunda.zeebe.exporter.api.context.Context;
import io.camunda.zeebe.exporter.common.cache.ExporterEntityCacheImpl;
import io.camunda.zeebe.exporter.common.cache.process.CachedProcessEntity;
import io.camunda.zeebe.exporter.common.tasks.BackgroundTask;
import io.camunda.zeebe.exporter.common.tasks.ReschedulingTask;
import io.camunda.zeebe.exporter.common.tasks.RunnableTask;
import java.time.Duration;
import java.time.InstantSource;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import org.jspecify.annotations.NonNull;
import org.opensearch.client.opensearch.OpenSearchAsyncClient;
import org.opensearch.client.opensearch.generic.OpenSearchGenericClient;
import org.slf4j.Logger;

public final class CamundaBackgroundTaskManagerFactory {
  /* This should be kept in sync with DocumentBasedHistory.DEFAULT_HISTORY_ROLLOVER_BATCH_SIZE */
  private static final int DEFAULT_HISTORY_ROLLOVER_BATCH_SIZE = 500;

  private final int partitionId;
  private final String exporterId;
  private final ExporterConfiguration config;
  private final ExporterResourceProvider resourceProvider;
  private final TargetIndexLocator targetIndexLocator;
  private final CamundaExporterMetrics metrics;
  private final Logger logger;
  private final ExporterMetadata metadata;
  private final ObjectMapper objectMapper;

  private ScheduledThreadPoolExecutor executor;
  private ArchiverRepository archiverRepository;
  private DeletionRepository deletionRepository;
  private IncidentUpdateRepository incidentRepository;
  private BatchOperationUpdateRepository batchOperationUpdateRepository;
  private HistoryDeletionRepository historyDeletionRepository;
  private AuditLogArchiverRepository auditLogArchiverRepository;
  private final ExporterEntityCacheImpl<Long, CachedProcessEntity> processCache;
  private final InstantSource clock;
  private final TargetIndexLocator indexLocator;
  private final Context context;

  public CamundaBackgroundTaskManagerFactory(
      final int partitionId,
      final String exporterId,
      final ExporterConfiguration config,
      final ExporterResourceProvider resourceProvider,
      final TargetIndexLocator targetIndexLocator,
      final CamundaExporterMetrics metrics,
      final Logger logger,
      final ExporterMetadata metadata,
      final ObjectMapper objectMapper,
      final ExporterEntityCacheImpl<Long, CachedProcessEntity> processCache,
      final InstantSource clock,
      final TargetIndexLocator indexLocator,
      final Context context) {
    this.partitionId = partitionId;
    this.exporterId = exporterId;
    this.config = config;
    this.resourceProvider = resourceProvider;
    this.targetIndexLocator = targetIndexLocator;
    this.metrics = metrics;
    this.logger = logger;
    this.metadata = metadata;
    this.objectMapper = objectMapper;
    this.processCache = processCache;
    this.clock = clock;
    this.indexLocator = indexLocator;
    this.context = context;
  }

  public CamundaBackgroundTaskManager build() {
    executor =
        configureExecutor(
            context.createScheduledExecutor(
                0, buildThreadFactory("CamundaExporter", partitionId, logger), null));

    // initialize all repositories based on connection type to reuse clients
    if (config.getConnect().getTypeEnum().isOpenSearch()) {
      final var connector = new OpensearchConnector(config.getConnect());
      final var asyncClient = connector.createAsyncClient();
      final var genericClient =
          new OpenSearchGenericClient(asyncClient._transport(), asyncClient._transportOptions());

      archiverRepository = createArchiverRepository(asyncClient, genericClient);
      deletionRepository = createDeletionRepository(asyncClient);
      incidentRepository = createIncidentUpdateRepository(asyncClient);
      batchOperationUpdateRepository = createBatchOperationRepository(asyncClient);
      historyDeletionRepository = createHistoryDeletionRepository(asyncClient);
      auditLogArchiverRepository = createAuditLogArchiverRepository(asyncClient);
    } else {
      final var connector = new ElasticsearchConnector(config.getConnect());
      final ElasticsearchAsyncClient asyncClient = connector.createAsyncClient();

      archiverRepository = createArchiverRepository(asyncClient);
      deletionRepository = createDeletionRepository(asyncClient);
      incidentRepository = createIncidentUpdateRepository(asyncClient);
      batchOperationUpdateRepository = createBatchOperationRepository(asyncClient);
      historyDeletionRepository = createHistoryDeletionRepository(asyncClient);
      auditLogArchiverRepository = createAuditLogArchiverRepository(asyncClient);
    }

    final var tasks = buildTasks();
    executor.setCorePoolSize(tasks.size());

    return new CamundaBackgroundTaskManager(
        partitionId,
        archiverRepository,
        deletionRepository,
        auditLogArchiverRepository,
        incidentRepository,
        batchOperationUpdateRepository,
        historyDeletionRepository,
        logger,
        executor,
        tasks,
        Duration.ofSeconds(5));
  }

  private OpensearchBatchOperationUpdateRepository createBatchOperationRepository(
      final OpenSearchAsyncClient asyncClient) {
    final var operationTemplate =
        resourceProvider.getIndexTemplateDescriptor(OperationTemplate.class);
    final var batchOperationTemplate =
        resourceProvider.getIndexTemplateDescriptor(BatchOperationTemplate.class);
    return new OpensearchBatchOperationUpdateRepository(
        asyncClient,
        executor,
        batchOperationTemplate.getActiveNames(),
        operationTemplate.getActiveNames(),
        logger);
  }

  private OpenSearchIncidentUpdateRepository createIncidentUpdateRepository(
      final OpenSearchAsyncClient asyncClient) {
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
    return new OpenSearchIncidentUpdateRepository(
        partitionId,
        postImporterTemplate.getAlias(),
        postImporterTemplate.getFullQualifiedName(),
        incidentTemplate.getAlias(),
        listViewTemplate.getAlias(),
        listViewTemplate.getFullQualifiedName(),
        flowNodeTemplate.getAlias(),
        operationTemplate.getAlias(),
        metadata::getLastFlushedPosition,
        asyncClient,
        executor,
        logger);
  }

  private OpenSearchArchiverRepository createArchiverRepository(
      final OpenSearchAsyncClient asyncClient, final OpenSearchGenericClient genericClient) {
    return new OpenSearchArchiverRepository(
        partitionId,
        config.getHistory(),
        resourceProvider,
        asyncClient,
        genericClient,
        executor,
        metrics,
        logger);
  }

  private OpensearchDeletionRepository createDeletionRepository(
      final OpenSearchAsyncClient asyncClient) {
    return new OpensearchDeletionRepository(
        partitionId, config.getHistory(), resourceProvider, asyncClient, executor, metrics, logger);
  }

  private ElasticsearchBatchOperationUpdateRepository createBatchOperationRepository(
      final ElasticsearchAsyncClient asyncClient) {
    final var operationTemplate =
        resourceProvider.getIndexTemplateDescriptor(OperationTemplate.class);
    final var batchOperationTemplate =
        resourceProvider.getIndexTemplateDescriptor(BatchOperationTemplate.class);
    return new ElasticsearchBatchOperationUpdateRepository(
        asyncClient,
        executor,
        batchOperationTemplate.getActiveNames(),
        operationTemplate.getActiveNames(),
        logger);
  }

  private ElasticsearchIncidentUpdateRepository createIncidentUpdateRepository(
      final ElasticsearchAsyncClient asyncClient) {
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
    return new ElasticsearchIncidentUpdateRepository(
        partitionId,
        postImporterTemplate.getAlias(),
        postImporterTemplate.getFullQualifiedName(),
        incidentTemplate.getAlias(),
        listViewTemplate.getAlias(),
        listViewTemplate.getFullQualifiedName(),
        flowNodeTemplate.getAlias(),
        operationTemplate.getAlias(),
        metadata::getLastFlushedPosition,
        asyncClient,
        executor,
        logger);
  }

  private ElasticsearchArchiverRepository createArchiverRepository(
      final ElasticsearchAsyncClient asyncClient) {
    return new ElasticsearchArchiverRepository(
        partitionId, config.getHistory(), resourceProvider, asyncClient, executor, metrics, logger);
  }

  private ElasticsearchDeletionRepository createDeletionRepository(
      final ElasticsearchAsyncClient asyncClient) {
    return new ElasticsearchDeletionRepository(
        partitionId, config.getHistory(), resourceProvider, asyncClient, executor, metrics, logger);
  }

  private List<RunnableTask> buildTasks() {
    final List<RunnableTask> tasks = new ArrayList<>();

    tasks.add(buildIncidentMarkerTask());
    tasks.add(buildPendingIncidentCountTask());
    final var history = config.getHistory();
    if (history.isProcessInstanceEnabled()) {
      tasks.add(buildProcessInstanceArchiverJob());
      if (history.isTrackArchivalMetricsForProcessInstance()) {
        tasks.add(buildProcessInstanceToBeArchivedCountJob());
      }
    }
    // for backwards compatibility we will only enable the PI deleter it PI history is also enabled
    // this may change in the future (once the archiver is removed), but clients may be relying on
    // this behavior (which would effectively exempt PIs from any retention policy when using the
    // archiver)
    // see https://github.com/camunda/camunda/issues/73850
    if (history.getRetention().isEnabled() && history.isProcessInstanceEnabled()) {
      tasks.add(buildProcessInstanceDeleterJob());
    }
    tasks.add(buildUsageMetricsArchiverJob());
    tasks.add(buildUsageMetricsTUArchiverJob());
    tasks.add(buildJobBatchMetricsArchiverJob());
    tasks.add(buildStandaloneDecisionArchiverJob());
    if (partitionId == START_PARTITION_ID) {
      tasks.add(buildBatchOperationArchiverJob());
      tasks.add(buildBatchOperationUpdateTask());
      if (history.getRetention().isEnabled()) {
        tasks.add(buildRolloverPeriodJob());
      }
    }

    tasks.add(buildHistoryDeletionJob());
    tasks.add(buildAuditLogArchiverJob());

    return tasks;
  }

  private OpenSearchHistoryDeletionRepository createHistoryDeletionRepository(
      final OpenSearchAsyncClient asyncClient) {
    return new OpenSearchHistoryDeletionRepository(
        resourceProvider,
        asyncClient,
        executor,
        logger,
        partitionId,
        config.getHistoryDeletion(),
        clock,
        indexLocator);
  }

  private ElasticsearchHistoryDeletionRepository createHistoryDeletionRepository(
      final ElasticsearchAsyncClient asyncClient) {
    return new ElasticsearchHistoryDeletionRepository(
        resourceProvider,
        asyncClient,
        executor,
        logger,
        partitionId,
        config.getHistoryDeletion(),
        clock,
        indexLocator);
  }

  private OpensearchAuditLogArchiverRepository createAuditLogArchiverRepository(
      final OpenSearchAsyncClient asyncClient) {
    final var auditLogCleanupIndex =
        resourceProvider.getIndexDescriptor(AuditLogCleanupIndex.class);
    final var auditLogTemplateDescriptor =
        resourceProvider.getIndexTemplateDescriptor(AuditLogTemplate.class);
    return new OpensearchAuditLogArchiverRepository(
        partitionId,
        asyncClient,
        executor,
        logger,
        auditLogCleanupIndex,
        auditLogTemplateDescriptor,
        config.getHistory(),
        clock);
  }

  private ElasticsearchAuditLogArchiverRepository createAuditLogArchiverRepository(
      final ElasticsearchAsyncClient asyncClient) {
    final var auditLogCleanupIndex =
        resourceProvider.getIndexDescriptor(AuditLogCleanupIndex.class);
    final var auditLogTemplateDescriptor =
        resourceProvider.getIndexTemplateDescriptor(AuditLogTemplate.class);
    return new ElasticsearchAuditLogArchiverRepository(
        partitionId,
        asyncClient,
        executor,
        logger,
        auditLogCleanupIndex,
        auditLogTemplateDescriptor,
        config.getHistory(),
        clock);
  }

  private ReschedulingTask buildRolloverPeriodJob() {
    final var applyRolloverPeriodJob = new ApplyRolloverPeriodJob(archiverRepository, logger);
    final long delayBetweenRuns =
        config.getHistory().getRetention().getApplyPolicyJobInterval().toMillis();
    return new ReschedulingTask(
        applyRolloverPeriodJob, 0, delayBetweenRuns, delayBetweenRuns, executor, logger);
  }

  private ReschedulingTask buildProcessInstanceToBeArchivedCountJob() {
    final var processInstanceToBeArchivedCountJob =
        new ProcessInstanceToBeArchivedCountJob(metrics, archiverRepository, logger);

    return new ReschedulingTask(
        processInstanceToBeArchivedCountJob,
        0,
        ProcessInstanceToBeArchivedCountJob.DELAY_BETWEEN_RUNS,
        ProcessInstanceToBeArchivedCountJob.MAX_DELAY_BETWEEN_RUNS,
        executor,
        logger);
  }

  private ReschedulingTask buildIncidentMarkerTask() {

    final IncidentNotifier incidentNotifier =
        new IncidentNotifier(processCache, config.getNotifier(), executor, objectMapper);

    final var postExport = config.getPostExport();
    return new ReschedulingTask(
        new IncidentUpdateTask(
            metadata,
            incidentRepository,
            postExport.isIgnoreMissingData(),
            postExport.getBatchSize(),
            executor,
            incidentNotifier,
            metrics,
            logger),
        1,
        postExport.getDelayBetweenRuns(),
        postExport.getMaxDelayBetweenRuns(),
        executor,
        logger);
  }

  private ReschedulingTask buildPendingIncidentCountTask() {
    return new ReschedulingTask(
        new PendingIncidentUpdateCountTask(metrics, metadata, incidentRepository, logger),
        0,
        PendingIncidentUpdateCountTask.DELAY_BETWEEN_RUNS,
        PendingIncidentUpdateCountTask.MAX_DELAY_BETWEEN_RUNS,
        executor,
        logger);
  }

  private ReschedulingTask buildBatchOperationUpdateTask() {
    final var postExport = config.getPostExport();
    return new ReschedulingTask(
        new BatchOperationUpdateTask(
            batchOperationUpdateRepository,
            BatchOperationUpdateTask.MAX_BATCH_OPERATIONS_PER_PAGE,
            logger,
            executor),
        1,
        postExport.getDelayBetweenRuns(),
        postExport.getMaxDelayBetweenRuns(),
        executor,
        logger);
  }

  private ReschedulingTask buildProcessInstanceDeleterJob() {
    final var deleter = config.getHistory().getRetention().getDeleter();
    final var dependantTemplates = findProcessInstanceDependantTemplates();

    final var task =
        new ProcessInstanceDeleterJob(
            targetIndexLocator,
            deletionRepository,
            resourceProvider.getIndexTemplateDescriptor(ListViewTemplate.class),
            dependantTemplates,
            metrics,
            logger,
            executor);

    return new ReschedulingTask(
        task,
        deleter.getEntityBatchSize(),
        deleter.getDelayBetweenRuns(),
        deleter.getMaxDelayBetweenRuns(),
        executor,
        logger);
  }

  private @NonNull ArrayList<ProcessInstanceDependant> findProcessInstanceDependantTemplates() {
    final var dependantTemplates = new ArrayList<ProcessInstanceDependant>();
    resourceProvider.getIndexTemplateDescriptors().stream()
        .filter(ProcessInstanceDependant.class::isInstance)
        .map(ProcessInstanceDependant.class::cast)
        .forEach(dependantTemplates::add);
    return dependantTemplates;
  }

  private ReschedulingTask buildProcessInstanceArchiverJob() {
    final var dependantTemplates = findProcessInstanceDependantTemplates();

    final HistoryConfiguration history = config.getHistory();
    if (history.getRolloverBatchSize() < DEFAULT_HISTORY_ROLLOVER_BATCH_SIZE) {
      logger.warn(
          "Creating process instance archiver job with a roll-over batch size lower than "
              + "recommended (recommended minimum: {}, configured batch size:{}) ",
          DEFAULT_HISTORY_ROLLOVER_BATCH_SIZE,
          history.getRolloverBatchSize());
    }

    final var piArchiverJob =
        new ProcessInstanceArchiverJob(
            history,
            archiverRepository,
            resourceProvider.getIndexTemplateDescriptor(ListViewTemplate.class),
            dependantTemplates,
            metrics,
            logger,
            executor);
    return buildReschedulingArchiverTask(piArchiverJob);
  }

  private ReschedulingTask buildBatchOperationArchiverJob() {
    final var dependantTemplates = new ArrayList<BatchOperationDependant>();
    resourceProvider.getIndexTemplateDescriptors().stream()
        .filter(BatchOperationDependant.class::isInstance)
        .map(BatchOperationDependant.class::cast)
        .forEach(dependantTemplates::add);

    return buildReschedulingArchiverTask(
        new BatchOperationArchiverJob(
            archiverRepository,
            resourceProvider.getIndexTemplateDescriptor(BatchOperationTemplate.class),
            dependantTemplates,
            metrics,
            logger,
            executor));
  }

  private ReschedulingTask buildUsageMetricsArchiverJob() {
    return buildReschedulingArchiverTask(
        new UsageMetricArchiverJob(
            archiverRepository,
            resourceProvider.getIndexTemplateDescriptor(UsageMetricTemplate.class),
            metrics,
            logger,
            executor));
  }

  private ReschedulingTask buildUsageMetricsTUArchiverJob() {
    return buildReschedulingArchiverTask(
        new UsageMetricTUArchiverJob(
            archiverRepository,
            resourceProvider.getIndexTemplateDescriptor(UsageMetricTUTemplate.class),
            metrics,
            logger,
            executor));
  }

  private ReschedulingTask buildJobBatchMetricsArchiverJob() {
    return buildReschedulingArchiverTask(
        new JobBatchMetricsArchiverJob(
            archiverRepository,
            resourceProvider.getIndexTemplateDescriptor(JobMetricsBatchTemplate.class),
            metrics,
            logger,
            executor));
  }

  private ReschedulingTask buildStandaloneDecisionArchiverJob() {
    final var dependantTemplates = new ArrayList<DecisionInstanceDependant>();
    resourceProvider.getIndexTemplateDescriptors().stream()
        .filter(DecisionInstanceDependant.class::isInstance)
        .map(DecisionInstanceDependant.class::cast)
        .forEach(dependantTemplates::add);

    return buildReschedulingArchiverTask(
        new StandaloneDecisionArchiverJob(
            archiverRepository,
            resourceProvider.getIndexTemplateDescriptor(DecisionInstanceTemplate.class),
            metrics,
            logger,
            executor,
            dependantTemplates));
  }

  private ReschedulingTask buildReschedulingArchiverTask(final BackgroundTask task) {
    return new ReschedulingTask(
        task,
        config.getHistory().getRolloverBatchSize(),
        config.getHistory().getDelayBetweenRuns(),
        config.getHistory().getMaxDelayBetweenRuns(),
        executor,
        logger);
  }

  private ReschedulingTask buildHistoryDeletionJob() {
    final var dependantTemplates = findProcessInstanceDependantTemplates();

    return buildHistoryDeletionTask(
        new HistoryDeletionJob(
            dependantTemplates, executor, historyDeletionRepository, logger, resourceProvider));
  }

  private ReschedulingTask buildHistoryDeletionTask(final BackgroundTask task) {
    final var historyDeletion = config.getHistoryDeletion();
    return new ReschedulingTask(
        task,
        1,
        historyDeletion.getDelayBetweenRuns().toMillis(),
        historyDeletion.getMaxDelayBetweenRuns().toMillis(),
        executor,
        logger);
  }

  private ReschedulingTask buildAuditLogArchiverJob() {
    return buildReschedulingArchiverTask(
        new AuditLogArchiverJob(
            auditLogArchiverRepository,
            archiverRepository,
            resourceProvider.getIndexTemplateDescriptor(AuditLogTemplate.class),
            metrics,
            config.getHistory(),
            logger,
            executor));
  }
}

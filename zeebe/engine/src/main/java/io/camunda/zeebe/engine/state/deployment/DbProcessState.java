/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.state.deployment;

import static io.camunda.zeebe.util.buffer.BufferUtil.bufferAsString;

import com.google.common.cache.Cache;
import com.google.common.cache.CacheBuilder;
import com.google.common.cache.RemovalCause;
import io.camunda.zeebe.db.ColumnFamily;
import io.camunda.zeebe.db.TransactionContext;
import io.camunda.zeebe.db.ZeebeDb;
import io.camunda.zeebe.db.impl.DbCompositeKey;
import io.camunda.zeebe.db.impl.DbForeignKey;
import io.camunda.zeebe.db.impl.DbForeignKey.MatchType;
import io.camunda.zeebe.db.impl.DbInt;
import io.camunda.zeebe.db.impl.DbLong;
import io.camunda.zeebe.db.impl.DbNil;
import io.camunda.zeebe.db.impl.DbString;
import io.camunda.zeebe.db.impl.DbTenantAwareKey;
import io.camunda.zeebe.db.impl.DbTenantAwareKey.PlacementType;
import io.camunda.zeebe.engine.EngineConfiguration;
import io.camunda.zeebe.engine.metrics.EngineMetricsDoc;
import io.camunda.zeebe.engine.processing.deployment.model.element.ExecutableFlowElement;
import io.camunda.zeebe.engine.processing.deployment.model.element.ExecutableProcess;
import io.camunda.zeebe.engine.processing.deployment.model.transformation.BpmnTransformer;
import io.camunda.zeebe.engine.state.deployment.PersistedProcess.PersistedProcessState;
import io.camunda.zeebe.engine.state.mutable.MutableProcessState;
import io.camunda.zeebe.model.bpmn.Bpmn;
import io.camunda.zeebe.model.bpmn.BpmnModelInstance;
import io.camunda.zeebe.protocol.ZbColumnFamilies;
import io.camunda.zeebe.protocol.impl.record.value.deployment.DeploymentRecord;
import io.camunda.zeebe.protocol.impl.record.value.deployment.ProcessMetadata;
import io.camunda.zeebe.protocol.impl.record.value.deployment.ProcessRecord;
import io.camunda.zeebe.protocol.record.value.deployment.DeploymentResource;
import io.camunda.zeebe.util.buffer.BufferUtil;
import io.micrometer.core.instrument.Counter;
import java.util.HashSet;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.Optional;
import java.util.Set;
import org.agrona.DirectBuffer;
import org.agrona.MutableDirectBuffer;
import org.agrona.collections.MutableBoolean;
import org.agrona.concurrent.UnsafeBuffer;
import org.agrona.io.DirectBufferInputStream;
import org.jspecify.annotations.Nullable;

public final class DbProcessState implements MutableProcessState {

  public static final String PROCESS_DEFINITION_RESTORE_KEY_VALUE = "process-definition-restore";
  private static final int DEFAULT_VERSION_VALUE = 0;

  private final BpmnTransformer transformer;
  private final ProcessRecord processRecordForDeployments = new ProcessRecord();
  private final Cache<TenantIdAndProcessIdAndVersion, DeployedProcess>
      processesByTenantAndProcessIdAndVersionCache;
  private final Cache<TenantIdAndProcessDefinitionKey, DeployedProcess> processByTenantAndKeyCache;
  private final Cache<TenantIdAndProcessIdAndDeploymentKey, Long>
      processDefinitionKeyByTenantAndProcessIdAndDeploymentKeyCache;

  /** [tenant id | process definition key] => process */
  private final ColumnFamily<DbTenantAwareKey<DbLong>, PersistedProcess> processColumnFamily;

  private final DbLong processDefinitionKey;
  private final PersistedProcess persistedProcess;
  private final DbString tenantIdKey;
  private final DbTenantAwareKey<DbLong> tenantAwareProcessDefinitionKey;
  private final DbForeignKey<DbTenantAwareKey<DbLong>> fkProcessDefinitionKey;

  private final ColumnFamily<DbTenantAwareKey<DbCompositeKey<DbString, DbLong>>, PersistedProcess>
      processByIdAndVersionColumnFamily;
  private final DbLong processVersion;
  private final DbCompositeKey<DbString, DbLong> idAndVersionKey;
  private final DbTenantAwareKey<DbCompositeKey<DbString, DbLong>>
      tenantAwareProcessIdAndVersionKey;

  private final DbString processId;
  private final DbTenantAwareKey<DbString> tenantAwareProcessId;
  private final DbForeignKey<DbTenantAwareKey<DbString>> fkTenantAwareProcessId;

  private final ColumnFamily<DbForeignKey<DbTenantAwareKey<DbString>>, Digest>
      digestByIdColumnFamily;
  private final Digest digest = new Digest();

  private final DbLong deploymentKey;
  private final DbTenantAwareKey<DbCompositeKey<DbString, DbLong>>
      tenantAwareProcessIdAndDeploymentKey;

  /**
   * <b>Note</b>: Will only be filled with entries deployed from 8.6 onwards; previously deployed
   * processes will not have an entry in this column family.
   */
  private final ColumnFamily<
          DbTenantAwareKey<DbCompositeKey<DbString, DbLong>>,
          DbForeignKey<DbTenantAwareKey<DbLong>>>
      processDefinitionKeyByProcessIdAndDeploymentKeyColumnFamily;

  private final DbString versionTag;
  private final DbTenantAwareKey<DbCompositeKey<DbString, DbString>>
      tenantAwareProcessIdAndVersionTagKey;

  /**
   * <b>Note</b>: Will only be filled with processes deployed from 8.6 onwards that have a version
   * tag assigned (which is an optional property).
   */
  private final ColumnFamily<
          DbTenantAwareKey<DbCompositeKey<DbString, DbString>>,
          DbForeignKey<DbTenantAwareKey<DbLong>>>
      processDefinitionKeyByProcessIdAndVersionTagColumnFamily;

  private final VersionManager versionManager;

  /** [process definition key] => [DbNil], present while the definition is suspended */
  private final ColumnFamily<DbLong, DbNil> suspendedProcessesColumnFamily;

  private final DbInt pendingDeletionPartitionId;
  private final DbCompositeKey<DbLong, DbInt> pendingDeletionKey;

  /** [process definition key | partition id] => [DbNil] */
  private final ColumnFamily<DbCompositeKey<DbLong, DbInt>, DbNil>
      pendingProcessDeletionsPerPartitionColumnFamily;

  private final DbString processDefinitionRestoreKey;

  /** [process-definition-restore] => [DbNil], set once the startup restore has run */
  private final ColumnFamily<DbString, DbNil> processDefinitionRestoreColumnFamily;

  public DbProcessState(
      final ZeebeDb<ZbColumnFamilies> zeebeDb,
      final TransactionContext transactionContext,
      final EngineConfiguration config,
      final BpmnTransformer transformer) {
    this.transformer = transformer;
    processDefinitionKey = new DbLong();
    persistedProcess = new PersistedProcess();
    tenantIdKey = new DbString();
    tenantAwareProcessDefinitionKey =
        new DbTenantAwareKey<>(tenantIdKey, processDefinitionKey, PlacementType.PREFIX);
    fkProcessDefinitionKey =
        new DbForeignKey<>(tenantAwareProcessDefinitionKey, ZbColumnFamilies.PROCESS_CACHE);
    processColumnFamily =
        zeebeDb.createColumnFamily(
            ZbColumnFamilies.PROCESS_CACHE,
            transactionContext,
            tenantAwareProcessDefinitionKey,
            persistedProcess);

    suspendedProcessesColumnFamily =
        zeebeDb.createColumnFamily(
            ZbColumnFamilies.SUSPENDED_PROCESS_DEFINITIONS,
            transactionContext,
            processDefinitionKey,
            DbNil.INSTANCE);

    processId = new DbString();
    processVersion = new DbLong();
    idAndVersionKey = new DbCompositeKey<>(processId, processVersion);
    tenantAwareProcessIdAndVersionKey =
        new DbTenantAwareKey<>(tenantIdKey, idAndVersionKey, PlacementType.PREFIX);
    processByIdAndVersionColumnFamily =
        zeebeDb.createColumnFamily(
            ZbColumnFamilies.PROCESS_CACHE_BY_ID_AND_VERSION,
            transactionContext,
            tenantAwareProcessIdAndVersionKey,
            persistedProcess);

    tenantAwareProcessId = new DbTenantAwareKey<>(tenantIdKey, processId, PlacementType.PREFIX);
    fkTenantAwareProcessId =
        new DbForeignKey<>(
            tenantAwareProcessId,
            ZbColumnFamilies.PROCESS_CACHE_BY_ID_AND_VERSION,
            MatchType.Prefix);
    digestByIdColumnFamily =
        zeebeDb.createColumnFamily(
            ZbColumnFamilies.PROCESS_CACHE_DIGEST_BY_ID,
            transactionContext,
            fkTenantAwareProcessId,
            digest);

    deploymentKey = new DbLong();
    tenantAwareProcessIdAndDeploymentKey =
        new DbTenantAwareKey<>(
            tenantIdKey, new DbCompositeKey<>(processId, deploymentKey), PlacementType.PREFIX);
    processDefinitionKeyByProcessIdAndDeploymentKeyColumnFamily =
        zeebeDb.createColumnFamily(
            ZbColumnFamilies.PROCESS_DEFINITION_KEY_BY_PROCESS_ID_AND_DEPLOYMENT_KEY,
            transactionContext,
            tenantAwareProcessIdAndDeploymentKey,
            fkProcessDefinitionKey);

    versionTag = new DbString();
    tenantAwareProcessIdAndVersionTagKey =
        new DbTenantAwareKey<>(
            tenantIdKey, new DbCompositeKey<>(processId, versionTag), PlacementType.PREFIX);
    processDefinitionKeyByProcessIdAndVersionTagColumnFamily =
        zeebeDb.createColumnFamily(
            ZbColumnFamilies.PROCESS_DEFINITION_KEY_BY_PROCESS_ID_AND_VERSION_TAG,
            transactionContext,
            tenantAwareProcessIdAndVersionTagKey,
            fkProcessDefinitionKey);

    versionManager =
        new VersionManager(
            DEFAULT_VERSION_VALUE,
            zeebeDb,
            ZbColumnFamilies.PROCESS_VERSION,
            transactionContext,
            config.getProcessCacheCapacity());

    pendingDeletionPartitionId = new DbInt();
    pendingDeletionKey = new DbCompositeKey<>(processDefinitionKey, pendingDeletionPartitionId);
    pendingProcessDeletionsPerPartitionColumnFamily =
        zeebeDb.createColumnFamily(
            ZbColumnFamilies.PENDING_PROCESS_DELETIONS_PER_PARTITION,
            transactionContext,
            pendingDeletionKey,
            DbNil.INSTANCE);

    processDefinitionRestoreKey = new DbString();
    processDefinitionRestoreKey.wrapString(PROCESS_DEFINITION_RESTORE_KEY_VALUE);
    processDefinitionRestoreColumnFamily =
        zeebeDb.createColumnFamily(
            ZbColumnFamilies.DEFAULT,
            transactionContext,
            processDefinitionRestoreKey,
            DbNil.INSTANCE);

    final var collectedDoc = EngineMetricsDoc.PROCESS_CACHE_COLLECTED;
    final var collectedCounter =
        Counter.builder(collectedDoc.getName())
            .description(collectedDoc.getDescription())
            .register(zeebeDb.getMeterRegistry());

    processByTenantAndKeyCache =
        newProcessCacheBuilder(config)
            // both caches hold the same values, so counting one avoids double-counting
            .<TenantIdAndProcessDefinitionKey, DeployedProcess>removalListener(
                notification -> {
                  if (notification.getCause() == RemovalCause.COLLECTED) {
                    collectedCounter.increment();
                  }
                })
            .build();
    processesByTenantAndProcessIdAndVersionCache = newProcessCacheBuilder(config).build();
    processDefinitionKeyByTenantAndProcessIdAndDeploymentKeyCache =
        newBoundedCacheBuilder(config).build();
  }

  private static CacheBuilder<Object, Object> newBoundedCacheBuilder(
      final EngineConfiguration config) {
    return CacheBuilder.newBuilder()
        .maximumSize(config.getProcessCacheCapacity())
        .expireAfterAccess(config.getDeploymentCacheTtl());
  }

  private static CacheBuilder<Object, Object> newProcessCacheBuilder(
      final EngineConfiguration config) {
    final var builder = newBoundedCacheBuilder(config);
    // soft values: a cached process is a large object graph (parsed model, compiled FEEL
    // expressions) whose size we can't weigh, so let the GC reclaim entries under heap pressure
    return config.isProcessCacheSoftValues() ? builder.softValues() : builder;
  }

  @Override
  public void putDeployment(final DeploymentRecord deploymentRecord) {
    for (final ProcessMetadata metadata : deploymentRecord.processesMetadata()) {
      for (final DeploymentResource resource : deploymentRecord.getResources()) {
        if (resource.getResourceName().equals(metadata.getResourceName())) {
          processRecordForDeployments.reset();
          processRecordForDeployments.wrap(metadata, resource.getResource());
          putProcess(metadata.getKey(), processRecordForDeployments);
        }
      }
    }
  }

  @Override
  public void putLatestVersionDigest(final ProcessRecord processRecord) {
    tenantIdKey.wrapString(processRecord.getTenantId());
    processId.wrapBuffer(processRecord.getBpmnProcessIdBuffer());
    digest.set(processRecord.getChecksumBuffer());

    digestByIdColumnFamily.upsert(fkTenantAwareProcessId, digest);
  }

  @Override
  public void putProcess(final long key, final ProcessRecord processRecord) {
    persistProcess(key, processRecord);
    updateLatestVersion(processRecord);
    putLatestVersionDigest(processRecord);
  }

  @Override
  public void storeProcessDefinitionKeyByProcessIdAndDeploymentKey(
      final ProcessRecord processRecord) {
    tenantIdKey.wrapString(processRecord.getTenantId());
    processDefinitionKey.wrapLong(processRecord.getProcessDefinitionKey());
    processId.wrapBuffer(processRecord.getBpmnProcessIdBuffer());
    deploymentKey.wrapLong(processRecord.getDeploymentKey());
    processDefinitionKeyByProcessIdAndDeploymentKeyColumnFamily.upsert(
        tenantAwareProcessIdAndDeploymentKey, fkProcessDefinitionKey);
  }

  @Override
  public void storeProcessDefinitionKeyByProcessIdAndVersionTag(final ProcessRecord processRecord) {
    final var versionTag = processRecord.getVersionTag();
    if (!versionTag.isBlank()) {
      tenantIdKey.wrapString(processRecord.getTenantId());
      processDefinitionKey.wrapLong(processRecord.getProcessDefinitionKey());
      processId.wrapBuffer(processRecord.getBpmnProcessIdBuffer());
      this.versionTag.wrapString(versionTag);
      processDefinitionKeyByProcessIdAndVersionTagColumnFamily.upsert(
          tenantAwareProcessIdAndVersionTagKey, fkProcessDefinitionKey);
    }
  }

  @Override
  public void updateProcessState(
      final ProcessRecord processRecord, final PersistedProcessState state) {
    tenantIdKey.wrapString(processRecord.getTenantId());
    processDefinitionKey.wrapLong(processRecord.getProcessDefinitionKey());

    final var process = processColumnFamily.get(tenantAwareProcessDefinitionKey);
    process.setState(state);
    processColumnFamily.update(tenantAwareProcessDefinitionKey, process);
    updateInMemoryState(process);
  }

  @Override
  public void markDraining(final ProcessRecord processRecord) {
    tenantIdKey.wrapString(processRecord.getTenantId());
    processDefinitionKey.wrapLong(processRecord.getProcessDefinitionKey());

    final var process = processColumnFamily.get(tenantAwareProcessDefinitionKey);
    process.setState(PersistedProcessState.DRAINING);
    process.setDeleteHistory(processRecord.isDeleteHistory());
    processColumnFamily.update(tenantAwareProcessDefinitionKey, process);
    // a draining version is being deleted and can no longer be resumed, so its marker is moot
    removeSuspended(processRecord);
    updateInMemoryState(process);
  }

  @Override
  public void markSuspended(final ProcessRecord processRecord) {
    processDefinitionKey.wrapLong(processRecord.getProcessDefinitionKey());
    suspendedProcessesColumnFamily.upsert(this.processDefinitionKey, DbNil.INSTANCE);
  }

  @Override
  public void removeSuspended(final ProcessRecord processRecord) {
    processDefinitionKey.wrapLong(processRecord.getProcessDefinitionKey());
    suspendedProcessesColumnFamily.deleteIfExists(this.processDefinitionKey);
  }

  @Override
  public void setMissingDeploymentKey(
      final String tenantId, final long processDefinitionKey, final long deploymentKey) {
    tenantIdKey.wrapString(tenantId);
    this.processDefinitionKey.wrapLong(processDefinitionKey);
    this.deploymentKey.wrapLong(deploymentKey);

    final var process = processColumnFamily.get(tenantAwareProcessDefinitionKey);

    if (process.getDeploymentKey() == deploymentKey) {
      return;
    }

    if (process.hasDeploymentKey()) {
      throw new IllegalStateException(
          String.format(
              "Expected to set deployment key '%d' for process with key '%d' but process already has deployment key '%d'.",
              deploymentKey, processDefinitionKey, process.getDeploymentKey()));
    }

    processId.wrapBuffer(process.getBpmnProcessId());

    process.setDeploymentKey(deploymentKey);
    processColumnFamily.update(tenantAwareProcessDefinitionKey, process);
    processDefinitionKeyByProcessIdAndDeploymentKeyColumnFamily.upsert(
        tenantAwareProcessIdAndDeploymentKey, fkProcessDefinitionKey);
    invalidateCaches(
        tenantId,
        process.getBpmnProcessId(),
        processDefinitionKey,
        deploymentKey,
        process.getVersion());
  }

  @Override
  public void deleteProcess(final ProcessRecord processRecord) {
    deleteProcessExceptVersionTag(processRecord);

    // use deleteIfExists as no entry exists for processes that do not have a version tag assigned
    processDefinitionKeyByProcessIdAndVersionTagColumnFamily.deleteIfExists(
        tenantAwareProcessIdAndVersionTagKey);
  }

  @Override
  public void deleteProcessAndRepointVersionTag(final ProcessRecord processRecord) {
    deleteProcessExceptVersionTag(processRecord);
    updateVersionTagIndexOnDelete(processRecord);
  }

  private void deleteProcessExceptVersionTag(final ProcessRecord processRecord) {
    tenantIdKey.wrapString(processRecord.getTenantId());
    processDefinitionKey.wrapLong(processRecord.getProcessDefinitionKey());
    processId.wrapString(processRecord.getBpmnProcessId());
    processVersion.wrapLong(processRecord.getVersion());
    deploymentKey.wrapLong(processRecord.getDeploymentKey());
    versionTag.wrapString(processRecord.getVersionTag());

    processColumnFamily.deleteExisting(tenantAwareProcessDefinitionKey);
    processByIdAndVersionColumnFamily.deleteExisting(tenantAwareProcessIdAndVersionKey);
    removeSuspended(processRecord);

    // use deleteIfExists as no entry exists for older records that do not have a deployment key yet
    processDefinitionKeyByProcessIdAndDeploymentKeyColumnFamily.deleteIfExists(
        tenantAwareProcessIdAndDeploymentKey);

    invalidateCaches(
        processRecord.getTenantId(),
        processRecord.getBpmnProcessIdBuffer(),
        processRecord.getProcessDefinitionKey(),
        processRecord.getDeploymentKey(),
        processRecord.getVersion());

    final long latestVersion =
        versionManager.getLatestResourceVersion(
            processRecord.getBpmnProcessId(), processRecord.getTenantId());
    if (latestVersion == processRecord.getVersion()) {
      // As we don't set the digest to the digest of the previous there is a chance it does not
      // exist. This happens when deleting the latest version two times in a row. To be safe we must
      // use deleteIfExists.
      digestByIdColumnFamily.deleteIfExists(fkTenantAwareProcessId);
    }

    versionManager.deleteResourceVersion(
        processRecord.getBpmnProcessId(), processRecord.getVersion(), processRecord.getTenantId());
  }

  private void updateVersionTagIndexOnDelete(final ProcessRecord processRecord) {
    final var deletedVersionTag = processRecord.getVersionTag();
    if (deletedVersionTag.isBlank()) {
      return;
    }
    final var indexedKey =
        processDefinitionKeyByProcessIdAndVersionTagColumnFamily.get(
            tenantAwareProcessIdAndVersionTagKey);
    if (indexedKey == null
        || indexedKey.inner().wrappedKey().getValue() != processRecord.getProcessDefinitionKey()) {
      return;
    }

    // the index points to the highest version with the tag, so only lower versions can match
    final var knownVersions =
        getKnownProcessVersions(processRecord.getBpmnProcessId(), processRecord.getTenantId());
    for (final long version : knownVersions.reversed()) {
      if (version >= processRecord.getVersion()) {
        continue;
      }
      processVersion.wrapLong(version);
      final var candidate =
          processByIdAndVersionColumnFamily.get(tenantAwareProcessIdAndVersionKey);
      if (candidate != null && deletedVersionTag.equals(candidate.getVersionTag())) {
        processDefinitionKey.wrapLong(candidate.getKey());
        processDefinitionKeyByProcessIdAndVersionTagColumnFamily.upsert(
            tenantAwareProcessIdAndVersionTagKey, fkProcessDefinitionKey);
        return;
      }
    }
    processDefinitionKeyByProcessIdAndVersionTagColumnFamily.deleteExisting(
        tenantAwareProcessIdAndVersionTagKey);
  }

  @Override
  public void addPendingDeletion(final long processDefinitionKey, final int partitionId) {
    this.processDefinitionKey.wrapLong(processDefinitionKey);
    pendingDeletionPartitionId.wrapInt(partitionId);
    pendingProcessDeletionsPerPartitionColumnFamily.insert(pendingDeletionKey, DbNil.INSTANCE);
  }

  @Override
  public void removePendingDeletion(final long processDefinitionKey, final int partitionId) {
    this.processDefinitionKey.wrapLong(processDefinitionKey);
    pendingDeletionPartitionId.wrapInt(partitionId);
    pendingProcessDeletionsPerPartitionColumnFamily.deleteExisting(pendingDeletionKey);
  }

  @Override
  public void restoreFromPendingDeletion(final String tenantId, final long processDefinitionKey) {
    tenantIdKey.wrapString(tenantId);
    this.processDefinitionKey.wrapLong(processDefinitionKey);

    final var process = processColumnFamily.get(tenantAwareProcessDefinitionKey);
    if (process == null || process.getState() != PersistedProcessState.PENDING_DELETION) {
      // Already restored, deleted, or never stray to begin with - nothing to do. This keeps the
      // restore idempotent against state that may have moved on since it was scheduled.
      return;
    }

    process.setState(PersistedProcessState.ACTIVE);
    processColumnFamily.update(tenantAwareProcessDefinitionKey, process);

    // the stale state was also written to the by-version copy, so correct it as well
    processId.wrapBuffer(process.getBpmnProcessId());
    processVersion.wrapLong(process.getVersion());
    if (processByIdAndVersionColumnFamily.exists(tenantAwareProcessIdAndVersionKey)) {
      processByIdAndVersionColumnFamily.update(tenantAwareProcessIdAndVersionKey, process);
    }
    updateInMemoryState(process);
  }

  @Override
  public void markProcessDefinitionRestoreAsRun() {
    processDefinitionRestoreKey.wrapString(PROCESS_DEFINITION_RESTORE_KEY_VALUE);
    processDefinitionRestoreColumnFamily.upsert(processDefinitionRestoreKey, DbNil.INSTANCE);
  }

  @Override
  public boolean hasRunProcessDefinitionRestore() {
    processDefinitionRestoreKey.wrapString(PROCESS_DEFINITION_RESTORE_KEY_VALUE);
    return processDefinitionRestoreColumnFamily.exists(processDefinitionRestoreKey);
  }

  private void invalidateCaches(
      final String tenantId,
      final DirectBuffer bpmnProcessId,
      final long processDefinitionKey,
      final long deploymentKey,
      final int version) {
    final var tenantIdAndProcessIdAndVersion =
        new TenantIdAndProcessIdAndVersion(tenantId, bpmnProcessId, version);
    processesByTenantAndProcessIdAndVersionCache.invalidate(tenantIdAndProcessIdAndVersion);

    final var tenantIdAndProcessDefinitionKey =
        new TenantIdAndProcessDefinitionKey(tenantId, processDefinitionKey);
    final var cached = processByTenantAndKeyCache.getIfPresent(tenantIdAndProcessDefinitionKey);
    processByTenantAndKeyCache.invalidate(tenantIdAndProcessDefinitionKey);

    final var tenantIdAndProcessIdAndDeploymentKey =
        new TenantIdAndProcessIdAndDeploymentKey(tenantId, bpmnProcessId, deploymentKey);
    processDefinitionKeyByTenantAndProcessIdAndDeploymentKeyCache.invalidate(
        tenantIdAndProcessIdAndDeploymentKey);
  }

  private void persistProcess(final long processDefinitionKey, final ProcessRecord processRecord) {
    tenantIdKey.wrapString(processRecord.getTenantId());
    persistedProcess.wrap(processRecord, processDefinitionKey);
    this.processDefinitionKey.wrapLong(processDefinitionKey);

    processColumnFamily.upsert(tenantAwareProcessDefinitionKey, persistedProcess);

    processId.wrapBuffer(processRecord.getBpmnProcessIdBuffer());
    processVersion.wrapLong(processRecord.getVersion());

    processByIdAndVersionColumnFamily.upsert(tenantAwareProcessIdAndVersionKey, persistedProcess);
  }

  private void updateLatestVersion(final ProcessRecord processRecord) {
    processId.wrapBuffer(processRecord.getBpmnProcessIdBuffer());
    final var bpmnProcessId = processRecord.getBpmnProcessId();
    final var version = processRecord.getVersion();
    versionManager.addResourceVersion(bpmnProcessId, version, processRecord.getTenantId());
  }

  // is called on getters, if process is not in memory
  private DeployedProcess updateInMemoryState(final PersistedProcess persistedProcess) {
    final PersistedProcess copiedProcess = copy(persistedProcess);

    final BpmnModelInstance modelInstance =
        readModelInstanceFromBuffer(copiedProcess.getResource());
    // pin the pipeline to the versions frozen at deploy time (absent slots resolve to v1)
    final List<ExecutableProcess> definitions =
        transformer.transformDefinitions(modelInstance, copiedProcess.getTransformerVersions());

    final ExecutableProcess executableProcess =
        definitions.stream()
            .filter(
                process -> BufferUtil.equals(persistedProcess.getBpmnProcessId(), process.getId()))
            .findFirst()
            .orElseThrow(
                () ->
                    new NoSuchElementException(
                        String.format(
                            "Expected to find executable process in persisted process with key '%s',"
                                + " but after transformation no such executable process could be found.",
                            persistedProcess.getKey())));

    final var deployedProcess = new DeployedProcess(executableProcess, copiedProcess);

    addProcessToInMemoryState(deployedProcess);

    return deployedProcess;
  }

  private static PersistedProcess copy(final PersistedProcess persistedProcess) {
    // we have to copy to store this in cache
    final byte[] bytes = new byte[persistedProcess.getLength()];
    final MutableDirectBuffer buffer = new UnsafeBuffer(bytes);
    persistedProcess.write(buffer, 0);

    final var copiedProcess = new PersistedProcess();
    copiedProcess.wrap(buffer, 0, persistedProcess.getLength());
    return copiedProcess;
  }

  private BpmnModelInstance readModelInstanceFromBuffer(final DirectBuffer buffer) {
    try (final DirectBufferInputStream stream = new DirectBufferInputStream(buffer)) {
      return Bpmn.readModelFromStream(stream);
    }
  }

  private void addProcessToInMemoryState(final DeployedProcess deployedProcess) {
    final DirectBuffer bpmnProcessId = deployedProcess.getBpmnProcessId();

    final var key =
        new TenantIdAndProcessDefinitionKey(
            deployedProcess.getTenantId(), deployedProcess.getKey());
    processByTenantAndKeyCache.put(key, deployedProcess);

    final var tenantIdAndProcessIdAndVersion =
        new TenantIdAndProcessIdAndVersion(
            deployedProcess.getTenantId(), bpmnProcessId, deployedProcess.getVersion());

    processesByTenantAndProcessIdAndVersionCache.put(
        tenantIdAndProcessIdAndVersion, deployedProcess);
  }

  @Override
  public DeployedProcess getLatestProcessVersionByProcessId(
      final DirectBuffer processIdBuffer, final String tenantId) {
    final long latestVersion = versionManager.getLatestResourceVersion(processIdBuffer, tenantId);
    final var tenantIdAndProcessIdAndVersion =
        new TenantIdAndProcessIdAndVersion(tenantId, processIdBuffer, latestVersion);
    final var cachedProcess =
        processesByTenantAndProcessIdAndVersionCache.getIfPresent(tenantIdAndProcessIdAndVersion);

    if (cachedProcess == null) {
      processId.wrapBuffer(processIdBuffer);
      return lookupProcessByIdAndPersistedVersion(latestVersion, tenantId);
    }
    return cachedProcess;
  }

  /**
   * {@inheritDoc}
   *
   * <p>When the highest version is active (see {@link DeployedProcess#isActive()}) and not
   * suspended, it is returned immediately without loading known versions. The reverse scan only
   * runs when that version is not, and it skips {@code version >= latestVersion} because that
   * version was already checked.
   */
  @Override
  public DeployedProcess getLatestActiveProcessVersionByProcessId(
      final DirectBuffer processIdBuffer, final String tenantId) {
    final DeployedProcess process = getLatestProcessVersionByProcessId(processIdBuffer, tenantId);
    if (process == null) {
      return null;
    }
    if (canStartInstances(process)) {
      return process;
    }

    return findLatestActiveProcessVersionBefore(processIdBuffer, process.getVersion(), tenantId)
        .orElse(null);
  }

  /**
   * {@inheritDoc}
   *
   * <p>Loads known versions once and scans newest-first. Each version is checked by its metadata
   * (see {@link #getProcessMetadataByProcessIdAndVersion}), so only the model of the version
   * returned is parsed, not the models of the many suspended or draining versions skipped on the
   * way.
   */
  @Override
  public Optional<DeployedProcess> findLatestActiveProcessVersionBefore(
      final DirectBuffer processIdBuffer, final int version, final String tenantId) {
    final var knownVersions = getKnownProcessVersions(bufferAsString(processIdBuffer), tenantId);
    for (int i = knownVersions.size() - 1; i >= 0; i--) {
      final int candidateVersion = knownVersions.get(i).intValue();
      if (candidateVersion >= version) {
        continue;
      }
      final var metadata =
          getProcessMetadataByProcessIdAndVersion(processIdBuffer, candidateVersion, tenantId);
      if (metadata != null && canStartInstances(metadata)) {
        final var process = getProcessByKeyAndTenant(metadata.getKey(), tenantId);
        if (process != null) {
          return Optional.of(process);
        }
      }
    }
    return Optional.empty();
  }

  /**
   * {@inheritDoc}
   *
   * <p>A version missing from the cache is read from state without being added to it, so the walk
   * over many versions does not evict the processes that are in use.
   */
  @Override
  public @Nullable DeployedProcess getProcessMetadataByProcessIdAndVersion(
      final DirectBuffer processIdBuffer, final int version, final String tenantId) {
    final var cachedProcess =
        processesByTenantAndProcessIdAndVersionCache.getIfPresent(
            new TenantIdAndProcessIdAndVersion(tenantId, processIdBuffer, version));
    if (cachedProcess != null) {
      return cachedProcess;
    }
    tenantIdKey.wrapString(tenantId);
    processId.wrapBuffer(processIdBuffer);
    processVersion.wrapLong(version);
    final PersistedProcess processWithVersionAndId =
        processByIdAndVersionColumnFamily.get(tenantAwareProcessIdAndVersionKey);
    if (processWithVersionAndId == null) {
      return null;
    }
    // the by-version copy is written once at deployment and goes stale when the state changes
    return getProcessMetadataByKeyAndTenant(processWithVersionAndId.getKey(), tenantId);
  }

  @Override
  public DeployedProcess getProcessByProcessIdAndVersion(
      final DirectBuffer processId, final int version, final String tenantId) {
    final var tenantIdAndProcessIdAndVersion =
        new TenantIdAndProcessIdAndVersion(tenantId, processId, version);
    final var cachedProcess =
        processesByTenantAndProcessIdAndVersionCache.getIfPresent(tenantIdAndProcessIdAndVersion);

    if (cachedProcess == null) {
      return lookupPersistenceState(processId, version, tenantId);
    }
    return cachedProcess;
  }

  @Override
  public boolean isSuspended(final long processDefinitionKey) {
    this.processDefinitionKey.wrapLong(processDefinitionKey);
    return suspendedProcessesColumnFamily.exists(this.processDefinitionKey);
  }

  @Override
  public DeployedProcess getProcessByProcessIdAndVersionTag(
      final DirectBuffer processId, final String versionTag, final String tenantId) {
    tenantIdKey.wrapString(tenantId);
    this.processId.wrapBuffer(processId);
    this.versionTag.wrapString(versionTag);
    final var foreignKey =
        processDefinitionKeyByProcessIdAndVersionTagColumnFamily.get(
            tenantAwareProcessIdAndVersionTagKey);
    if (foreignKey != null) {
      final var processDefinitionKey = foreignKey.inner().wrappedKey().getValue();
      return getProcessByKeyAndTenant(processDefinitionKey, tenantId);
    }
    return null;
  }

  @Override
  public DeployedProcess getProcessByProcessIdAndDeploymentKey(
      final DirectBuffer processIdBuffer, final long deploymentKey, final String tenantId) {
    final var tenantIdAndProcessIdAndDeploymentKey =
        new TenantIdAndProcessIdAndDeploymentKey(tenantId, processIdBuffer, deploymentKey);
    var cachedProcessDefinitionKey =
        processDefinitionKeyByTenantAndProcessIdAndDeploymentKeyCache.getIfPresent(
            tenantIdAndProcessIdAndDeploymentKey);

    if (cachedProcessDefinitionKey == null) {
      cachedProcessDefinitionKey =
          lookupPersistenceStateForProcessDefinitionKey(processIdBuffer, deploymentKey, tenantId);
    }

    return (cachedProcessDefinitionKey != null)
        ? getProcessByKeyAndTenant(cachedProcessDefinitionKey, tenantId)
        : null;
  }

  /**
   * {@inheritDoc}
   *
   * <p>A process missing from the cache is read from state without being added to it, like {@link
   * #getProcessMetadataByProcessIdAndVersion}.
   */
  @Override
  public @Nullable DeployedProcess getProcessMetadataByKeyAndTenant(
      final long key, final String tenantId) {
    final DeployedProcess cachedProcess =
        processByTenantAndKeyCache.getIfPresent(new TenantIdAndProcessDefinitionKey(tenantId, key));
    if (cachedProcess != null) {
      return cachedProcess;
    }
    tenantIdKey.wrapString(tenantId);
    processDefinitionKey.wrapLong(key);
    final PersistedProcess processWithKey =
        processColumnFamily.get(tenantAwareProcessDefinitionKey);
    // copied, because the column family reuses the value instance on the next read
    return processWithKey == null
        ? null
        : new DeployedProcess(null, processWithKey.copyWithoutResource());
  }

  @Override
  public DeployedProcess getProcessByKeyAndTenant(final long key, final String tenantId) {
    final var tenantIdAndProcessDefinitionKey = new TenantIdAndProcessDefinitionKey(tenantId, key);
    final DeployedProcess cachedProcess =
        processByTenantAndKeyCache.getIfPresent(tenantIdAndProcessDefinitionKey);

    if (cachedProcess == null) {
      return lookupPersistenceStateForProcessByKey(key, tenantId);
    }
    return cachedProcess;
  }

  @Override
  public DirectBuffer getLatestVersionDigest(
      final DirectBuffer processIdBuffer, final String tenantId) {
    tenantIdKey.wrapString(tenantId);
    processId.wrapBuffer(processIdBuffer);
    final Digest latestDigest = digestByIdColumnFamily.get(fkTenantAwareProcessId);
    return latestDigest == null || digest.get().byteArray() == null ? null : latestDigest.get();
  }

  @Override
  public int getLatestProcessVersion(final String bpmnProcessId, final String tenantId) {
    return (int) versionManager.getLatestResourceVersion(bpmnProcessId, tenantId);
  }

  @Override
  public int getNextProcessVersion(final String bpmnProcessId, final String tenantId) {
    return (int) versionManager.getHighestResourceVersion(bpmnProcessId, tenantId) + 1;
  }

  @Override
  public Optional<Integer> findProcessVersionBefore(
      final String bpmnProcessId, final long version, final String tenantId) {
    return versionManager.findResourceVersionBefore(bpmnProcessId, version, tenantId);
  }

  @Override
  public List<Long> getKnownProcessVersions(final String bpmnProcessId, final String tenantId) {
    return versionManager.getKnownResourceVersions(bpmnProcessId, tenantId);
  }

  @Override
  public <T extends ExecutableFlowElement> T getFlowElement(
      final long processDefinitionKey,
      final String tenantId,
      final DirectBuffer elementId,
      final Class<T> elementType) {

    final var deployedProcess = getProcessByKeyAndTenant(processDefinitionKey, tenantId);
    if (deployedProcess == null) {
      throw new IllegalStateException(
          String.format(
              "Expected to find a process deployed with key '%d' but not found.",
              processDefinitionKey));
    }

    final var process = deployedProcess.getProcess();
    final var element = process.getElementById(elementId, elementType);
    if (element == null) {
      throw new IllegalStateException(
          String.format(
              "Expected to find a flow element with id '%s' in process with key '%d' but not found.",
              bufferAsString(elementId), processDefinitionKey));
    }

    return element;
  }

  @Override
  public void clearCache() {
    processByTenantAndKeyCache.invalidateAll();
    processesByTenantAndProcessIdAndVersionCache.invalidateAll();
    processDefinitionKeyByTenantAndProcessIdAndDeploymentKeyCache.invalidateAll();
    versionManager.clear();
  }

  @Override
  public void cacheProcess(
      final long processDefinitionKey,
      final String tenantId,
      final ExecutableProcess executableProcess) {
    tenantIdKey.wrapString(tenantId);
    this.processDefinitionKey.wrapLong(processDefinitionKey);

    final PersistedProcess persistedProcess =
        processColumnFamily.get(tenantAwareProcessDefinitionKey);
    if (persistedProcess == null) {
      throw new IllegalStateException(
          "Expected to cache process with key '%d' for tenant '%s', but it is not persisted"
              .formatted(processDefinitionKey, tenantId));
    }
    if (!BufferUtil.equals(executableProcess.getId(), persistedProcess.getBpmnProcessId())) {
      throw new IllegalStateException(
          "Expected to cache process with key '%d' for tenant '%s' and bpmnProcessId '%s', but the given executable process has bpmnProcessId '%s'"
              .formatted(
                  processDefinitionKey,
                  tenantId,
                  bufferAsString(persistedProcess.getBpmnProcessId()),
                  bufferAsString(executableProcess.getId())));
    }

    addProcessToInMemoryState(new DeployedProcess(executableProcess, copy(persistedProcess)));
  }

  @Override
  public void forEachProcess(
      final ProcessIdentifier previousProcess, final PersistedProcessVisitor visitor) {

    if (previousProcess == null) {
      processColumnFamily.whileTrue((key, value) -> visitor.visit(value));
      return;
    }

    tenantIdKey.wrapString(previousProcess.tenantId());
    processDefinitionKey.wrapLong(previousProcess.processDefinitionKey());
    processColumnFamily.whileTrue(
        tenantAwareProcessDefinitionKey,
        (key, value) -> {
          if (key.tenantKey().toString().equals(previousProcess.tenantId())
              && key.wrappedKey().getValue() == previousProcess.processDefinitionKey()) {
            return true;
          }
          return visitor.visit(value);
        });
  }

  @Override
  public void forEachProcessWithLatestVersion(final PersistedProcessVisitor visitor) {
    versionManager.forEachResource(
        (processId, tenantId, versionInfo) -> {
          if (versionInfo.getLatestVersion() > 0) {
            final var process =
                getProcessByProcessIdAndVersion(
                    processId, versionInfo.getLatestVersion().intValue(), tenantId);
            return visitor.visit(process.getPersistedProcess());
          } else {
            return true;
          }
        });
  }

  @Override
  public boolean hasPendingDeletion(final long processDefinitionKey, final int partitionId) {
    this.processDefinitionKey.wrapLong(processDefinitionKey);
    pendingDeletionPartitionId.wrapInt(partitionId);
    return pendingProcessDeletionsPerPartitionColumnFamily.exists(pendingDeletionKey);
  }

  @Override
  public boolean hasPendingDeletion(final long processDefinitionKey) {
    this.processDefinitionKey.wrapLong(processDefinitionKey);
    final var hasPending = new MutableBoolean();
    pendingProcessDeletionsPerPartitionColumnFamily.whileEqualPrefix(
        this.processDefinitionKey,
        ignored -> {
          hasPending.set(true);
          return false;
        });
    return hasPending.get();
  }

  @Override
  public Set<Integer> getPendingDeletionPartitions(final long processDefinitionKey) {
    this.processDefinitionKey.wrapLong(processDefinitionKey);
    final var partitions = new HashSet<Integer>();
    pendingProcessDeletionsPerPartitionColumnFamily.whileEqualPrefix(
        this.processDefinitionKey,
        key -> {
          partitions.add(key.second().getValue());
          return true;
        });
    return partitions;
  }

  @Override
  public Set<Long> getPendingDeletionProcessDefinitionKeys() {
    final var keys = new HashSet<Long>();
    pendingProcessDeletionsPerPartitionColumnFamily.forEachKey(
        key -> keys.add(key.first().getValue()));
    return keys;
  }

  private boolean canStartInstances(final DeployedProcess process) {
    return process.isActive() && !isSuspended(process.getKey());
  }

  private DeployedProcess lookupProcessByIdAndPersistedVersion(
      final long latestVersion, final String tenantId) {
    tenantIdKey.wrapString(tenantId);
    processVersion.wrapLong(latestVersion);

    final PersistedProcess processWithVersionAndId =
        processByIdAndVersionColumnFamily.get(tenantAwareProcessIdAndVersionKey);

    if (processWithVersionAndId != null) {
      // the by-version copy is written once at deployment and goes stale when the state changes
      return lookupPersistenceStateForProcessByKey(processWithVersionAndId.getKey(), tenantId);
    }
    return null;
  }

  private DeployedProcess lookupPersistenceState(
      final DirectBuffer processIdBuffer, final int version, final String tenantId) {
    tenantIdKey.wrapString(tenantId);
    processId.wrapBuffer(processIdBuffer);
    processVersion.wrapLong(version);

    final PersistedProcess processWithVersionAndId =
        processByIdAndVersionColumnFamily.get(tenantAwareProcessIdAndVersionKey);

    if (processWithVersionAndId != null) {
      // the by-version copy is written once at deployment and goes stale when the state changes
      return lookupPersistenceStateForProcessByKey(processWithVersionAndId.getKey(), tenantId);
    }
    // does not exist in persistence and in memory state
    return null;
  }

  private DeployedProcess lookupPersistenceStateForProcessByKey(
      final long processDefinitionKey, final String tenantId) {
    tenantIdKey.wrapString(tenantId);
    this.processDefinitionKey.wrapLong(processDefinitionKey);

    final PersistedProcess processWithKey =
        processColumnFamily.get(tenantAwareProcessDefinitionKey);
    if (processWithKey != null) {
      return updateInMemoryState(processWithKey);
    }
    // does not exist in persistence and in memory state
    return null;
  }

  private Long lookupPersistenceStateForProcessDefinitionKey(
      final DirectBuffer processIdBuffer, final long deploymentKey, final String tenantId) {
    tenantIdKey.wrapString(tenantId);
    processId.wrapBuffer(processIdBuffer);
    this.deploymentKey.wrapLong(deploymentKey);

    final var foreignKey =
        processDefinitionKeyByProcessIdAndDeploymentKeyColumnFamily.get(
            tenantAwareProcessIdAndDeploymentKey);
    if (foreignKey != null) {
      final var processDefinitionKey = foreignKey.inner().wrappedKey().getValue();
      processDefinitionKeyByTenantAndProcessIdAndDeploymentKeyCache.put(
          new TenantIdAndProcessIdAndDeploymentKey(tenantId, processIdBuffer, deploymentKey),
          processDefinitionKey);
      return processDefinitionKey;
    }
    // does not exist in persistence and in memory state
    return null;
  }

  record TenantIdAndProcessIdAndVersion(String tenantId, DirectBuffer processId, long Version) {}

  record TenantIdAndProcessDefinitionKey(String tenantId, long processDefinitionKey) {}

  record TenantIdAndProcessIdAndDeploymentKey(
      String tenantId, DirectBuffer processId, long deploymentKey) {}
}

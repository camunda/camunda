/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.state.immutable;

import io.camunda.zeebe.engine.processing.deployment.model.element.ExecutableFlowElement;
import io.camunda.zeebe.engine.processing.deployment.model.element.ExecutableProcess;
import io.camunda.zeebe.engine.state.deployment.DeployedProcess;
import io.camunda.zeebe.engine.state.deployment.PersistedProcess;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import org.agrona.DirectBuffer;
import org.jspecify.annotations.Nullable;

public interface ProcessState {

  DeployedProcess getLatestProcessVersionByProcessId(DirectBuffer processId, final String tenantId);

  /**
   * Latest active version of this process id: the highest version that is active (see {@link
   * DeployedProcess#isActive()}: {@code ACTIVE} or a stuck {@code PENDING_DELETION}) and not
   * suspended. Skips draining and suspended versions.
   *
   * <p>If the highest version in state is already active and not suspended, that process is
   * returned and older versions are not inspected. {@link #getLatestProcessVersionByProcessId}
   * still returns the highest version in state regardless of lifecycle.
   */
  DeployedProcess getLatestActiveProcessVersionByProcessId(
      DirectBuffer processId, final String tenantId);

  /**
   * Latest active version (see {@link DeployedProcess#isActive()}) strictly below {@code version}
   * that can start instances. Skips draining and suspended versions, the same as {@link
   * #getLatestActiveProcessVersionByProcessId}.
   */
  Optional<DeployedProcess> findLatestActiveProcessVersionBefore(
      DirectBuffer processId, int version, String tenantId);

  /**
   * The metadata of the given version, such as its key, state and version tag, read without parsing
   * its BPMN model. Meant for readers that need no model, since parsing it takes about a
   * millisecond, which can add up when walking many versions.
   *
   * <p>A version that is cached is returned with its model. Any other version has none: {@link
   * DeployedProcess#getProcess()} is {@code null} and {@link DeployedProcess#getResource()} is
   * empty. Use {@link #getProcessByProcessIdAndVersion} if the executable process is needed.
   *
   * @return the version's metadata, or {@code null} if the version does not exist
   */
  @Nullable DeployedProcess getProcessMetadataByProcessIdAndVersion(
      DirectBuffer processId, int version, final String tenantId);

  DeployedProcess getProcessByProcessIdAndVersion(
      DirectBuffer processId, int version, final String tenantId);

  /**
   * Whether the given process definition is suspended. Suspension is kept apart from the {@link
   * DeployedProcess#getState() lifecycle state}, so {@link DeployedProcess#isActive()} does not
   * reflect it.
   */
  boolean isSuspended(long processDefinitionKey);

  DeployedProcess getProcessByProcessIdAndVersionTag(
      DirectBuffer processId, String versionTag, final String tenantId);

  DeployedProcess getProcessByProcessIdAndDeploymentKey(
      DirectBuffer processId, long deploymentKey, final String tenantId);

  /**
   * The metadata of the process with the given key, read without parsing its BPMN model, like
   * {@link #getProcessMetadataByProcessIdAndVersion}: it has a model only if it is cached. Use
   * {@link #getProcessByKeyAndTenant} if the executable process is needed.
   *
   * @return the process's metadata, or {@code null} if there is no process with this key
   */
  @Nullable DeployedProcess getProcessMetadataByKeyAndTenant(long key, String tenantId);

  DeployedProcess getProcessByKeyAndTenant(long key, String tenantId);

  DirectBuffer getLatestVersionDigest(DirectBuffer processId, final String tenantId);

  /**
   * Gets the latest process version. This is the latest version for which we have a process in the
   * state. It is not necessarily the latest version we've ever known for this process id, as
   * process could be deleted.
   *
   * @param bpmnProcessId the id of the process
   */
  int getLatestProcessVersion(String bpmnProcessId, final String tenantId);

  /**
   * Gets the next version a process of a given id will receive. This is used, for example, when a
   * new deployment is done. Using this method we decide the version the newly deployed process
   * receives.
   *
   * @param bpmnProcessId the id of the process
   */
  int getNextProcessVersion(String bpmnProcessId, final String tenantId);

  /**
   * Finds the previous known version a process. This is used, for example, when a process is
   * deleted and the timers of the previous process need to be activated.
   *
   * <p>If not previous version is found, an empty optional is returned.
   *
   * @param bpmnProcessId the id of the process
   * @param version the version for which we want to find the previous version
   */
  Optional<Integer> findProcessVersionBefore(
      String bpmnProcessId, long version, final String tenantId);

  List<Long> getKnownProcessVersions(String bpmnProcessId, String tenantId);

  <T extends ExecutableFlowElement> T getFlowElement(
      long processDefinitionKey, String tenantId, DirectBuffer elementId, Class<T> elementType);

  /** TODO: Remove the cache entirely from the immutable state */
  void clearCache();

  /**
   * Caches the given executable process for a process that was just persisted, so the next lookup
   * does not need to parse and transform the resource again.
   *
   * <p>The executable process must be the result of transforming the persisted resource with the
   * persisted transformer versions, i.e. exactly what a cache miss would produce.
   *
   * @param processDefinitionKey the key of the persisted process
   * @param tenantId the tenant of the persisted process
   * @param executableProcess the transformed process for the persisted resource
   */
  void cacheProcess(
      long processDefinitionKey, String tenantId, ExecutableProcess executableProcess);

  /**
   * Iterates over all persisted processes until the visitor returns false or all processes have
   * been visited. if {@code previousProcess} is not null, the iteration skips all processes that
   * appear before it. The visitor is <em>not</em> called with a copy of the process to avoid
   * needless copies of the relatively large {@link PersistedProcess} instances.
   */
  void forEachProcess(ProcessIdentifier previousProcess, PersistedProcessVisitor visitor);

  void forEachProcessWithLatestVersion(PersistedProcessVisitor visitor);

  /** Whether the given partition still owes a drain report for the given process definition. */
  boolean hasPendingDeletion(long processDefinitionKey, int partitionId);

  /** Whether any partition still owes a drain report for the given process definition. */
  boolean hasPendingDeletion(long processDefinitionKey);

  /** The partitions that still owe a drain report for the given process definition. */
  Set<Integer> getPendingDeletionPartitions(long processDefinitionKey);

  /** The process definitions for which any partition still owes a drain report. */
  Set<Long> getPendingDeletionProcessDefinitionKeys();

  /**
   * Whether the startup cleanup that restores stray resting {@code PENDING_DELETION} process
   * definitions back to {@code ACTIVE} has already run on this partition.
   */
  boolean hasRunProcessDefinitionRestore();

  record ProcessIdentifier(String tenantId, long processDefinitionKey)
      implements ResourceIdentifier {}

  interface PersistedProcessVisitor {
    boolean visit(PersistedProcess process);
  }
}

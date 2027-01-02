/*
 * Copyright © 2017 camunda services GmbH (info@camunda.com)
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package io.camunda.zeebe.protocol;

import static io.camunda.zeebe.protocol.ColumnFamilyScope.GLOBAL;
import static io.camunda.zeebe.protocol.ColumnFamilyScope.PARTITION_LOCAL;

public enum ZbColumnFamilies implements EnumValue, ScopedColumnFamily {
  DEFAULT(0, PARTITION_LOCAL),

  // util
  KEY(1, PARTITION_LOCAL),

  // process
  @Deprecated
  DEPRECATED_PROCESS_VERSION(2, GLOBAL),

  // process cache
  @Deprecated
  DEPRECATED_PROCESS_CACHE(3, GLOBAL),
  @Deprecated
  DEPRECATED_PROCESS_CACHE_BY_ID_AND_VERSION(4, GLOBAL),
  @Deprecated
  DEPRECATED_PROCESS_CACHE_DIGEST_BY_ID(5, GLOBAL),

  // element instance
  ELEMENT_INSTANCE_PARENT_CHILD(6, PARTITION_LOCAL),
  ELEMENT_INSTANCE_KEY(7, PARTITION_LOCAL),

  NUMBER_OF_TAKEN_SEQUENCE_FLOWS(8, PARTITION_LOCAL),

  // variable state
  ELEMENT_INSTANCE_CHILD_PARENT(9, PARTITION_LOCAL),
  VARIABLES(10, PARTITION_LOCAL),
  @Deprecated
  TEMPORARY_VARIABLE_STORE(11, PARTITION_LOCAL),

  // timer state
  TIMERS(12, PARTITION_LOCAL),
  TIMER_DUE_DATES(13, PARTITION_LOCAL),

  // pending deployments
  PENDING_DEPLOYMENT(14, PARTITION_LOCAL),
  DEPLOYMENT_RAW(15, PARTITION_LOCAL),

  // jobs
  JOBS(16, PARTITION_LOCAL),
  JOB_STATES(17, PARTITION_LOCAL),
  JOB_DEADLINES(18, PARTITION_LOCAL),
  @Deprecated
  DEPRECATED_JOB_ACTIVATABLE(19, PARTITION_LOCAL),

  // message
  MESSAGE_KEY(20, PARTITION_LOCAL),
  @Deprecated
  DEPRECATED_MESSAGES(21, PARTITION_LOCAL),
  MESSAGE_DEADLINES(22, PARTITION_LOCAL),
  MESSAGE_IDS(23, PARTITION_LOCAL),
  MESSAGE_CORRELATED(24, PARTITION_LOCAL),
  MESSAGE_PROCESSES_ACTIVE_BY_CORRELATION_KEY(25, PARTITION_LOCAL),
  MESSAGE_PROCESS_INSTANCE_CORRELATION_KEYS(26, PARTITION_LOCAL),

  // message subscription
  MESSAGE_SUBSCRIPTION_BY_KEY(27, PARTITION_LOCAL),
  @Deprecated // only used for migration logic
  MESSAGE_SUBSCRIPTION_BY_SENT_TIME(28, PARTITION_LOCAL),
  // migration end
  @Deprecated
  DEPRECATED_MESSAGE_SUBSCRIPTION_BY_NAME_AND_CORRELATION_KEY(29, PARTITION_LOCAL),

  // message start event subscription
  @Deprecated
  DEPRECATED_MESSAGE_START_EVENT_SUBSCRIPTION_BY_NAME_AND_KEY(30, PARTITION_LOCAL),
  @Deprecated
  DEPRECATED_MESSAGE_START_EVENT_SUBSCRIPTION_BY_KEY_AND_NAME(31, PARTITION_LOCAL),

  // process message subscription
  @Deprecated
  DEPRECATED_PROCESS_SUBSCRIPTION_BY_KEY(32, PARTITION_LOCAL),
  // migration start
  @Deprecated // only used for migration logic
  PROCESS_SUBSCRIPTION_BY_SENT_TIME(33, PARTITION_LOCAL),
  // migration end

  // incident
  INCIDENTS(34, PARTITION_LOCAL),
  INCIDENT_PROCESS_INSTANCES(35, PARTITION_LOCAL),
  INCIDENT_JOBS(36, PARTITION_LOCAL),

  // event
  EVENT_SCOPE(37, PARTITION_LOCAL),
  EVENT_TRIGGER(38, PARTITION_LOCAL),

  BANNED_INSTANCE(39, PARTITION_LOCAL),

  EXPORTER(40, PARTITION_LOCAL),

  AWAIT_WORKLOW_RESULT(41, PARTITION_LOCAL),

  JOB_BACKOFF(42, PARTITION_LOCAL),

  @Deprecated
  DEPRECATED_DMN_DECISIONS(43, GLOBAL),
  @Deprecated
  DEPRECATED_DMN_DECISION_REQUIREMENTS(44, GLOBAL),
  @Deprecated
  DEPRECATED_DMN_LATEST_DECISION_BY_ID(45, GLOBAL),
  @Deprecated
  DEPRECATED_DMN_LATEST_DECISION_REQUIREMENTS_BY_ID(46, GLOBAL),
  @Deprecated
  DEPRECATED_DMN_DECISION_KEY_BY_DECISION_REQUIREMENTS_KEY(47, GLOBAL),
  @Deprecated
  DEPRECATED_DMN_DECISION_KEY_BY_DECISION_ID_AND_VERSION(48, GLOBAL),
  @Deprecated
  DEPRECATED_DMN_DECISION_REQUIREMENTS_KEY_BY_DECISION_REQUIREMENT_ID_AND_VERSION(49, GLOBAL),

  // signal subscription
  @Deprecated
  DEPRECATED_SIGNAL_SUBSCRIPTION_BY_NAME_AND_KEY(50, GLOBAL),
  @Deprecated
  DEPRECATED_SIGNAL_SUBSCRIPTION_BY_KEY_AND_NAME(51, GLOBAL),

  // distribution
  PENDING_DISTRIBUTION(52, PARTITION_LOCAL),
  COMMAND_DISTRIBUTION_RECORD(53, PARTITION_LOCAL),
  MESSAGE_STATS(54, PARTITION_LOCAL),

  PROCESS_INSTANCE_KEY_BY_DEFINITION_KEY(55, PARTITION_LOCAL),

  MIGRATIONS_STATE(56, GLOBAL),

  PROCESS_VERSION(57, GLOBAL),
  PROCESS_CACHE(58, GLOBAL),
  PROCESS_CACHE_BY_ID_AND_VERSION(59, GLOBAL),
  PROCESS_CACHE_DIGEST_BY_ID(60, GLOBAL),

  DMN_DECISIONS(61, GLOBAL),
  DMN_DECISION_REQUIREMENTS(62, GLOBAL),
  DMN_LATEST_DECISION_BY_ID(63, GLOBAL),
  DMN_LATEST_DECISION_REQUIREMENTS_BY_ID(64, GLOBAL),
  DMN_DECISION_KEY_BY_DECISION_REQUIREMENTS_KEY(65, GLOBAL),
  DMN_DECISION_KEY_BY_DECISION_ID_AND_VERSION(66, GLOBAL),
  DMN_DECISION_REQUIREMENTS_KEY_BY_DECISION_REQUIREMENT_ID_AND_VERSION(67, GLOBAL),

  FORMS(68, GLOBAL),
  FORM_VERSION(69, GLOBAL),
  FORM_BY_ID_AND_VERSION(70, GLOBAL),

  MESSAGES(71, PARTITION_LOCAL),
  MESSAGE_START_EVENT_SUBSCRIPTION_BY_NAME_AND_KEY(72, PARTITION_LOCAL),
  MESSAGE_START_EVENT_SUBSCRIPTION_BY_KEY_AND_NAME(73, PARTITION_LOCAL),
  MESSAGE_SUBSCRIPTION_BY_NAME_AND_CORRELATION_KEY(74, PARTITION_LOCAL),
  PROCESS_SUBSCRIPTION_BY_KEY(75, PARTITION_LOCAL),

  /**
   * @deprecated use {@link #JOB_ACTIVATABLE_BY_PRIORITY}; retained drain-only for pre-8.10 jobs
   */
  @Deprecated
  JOB_ACTIVATABLE(76, PARTITION_LOCAL),

  SIGNAL_SUBSCRIPTION_BY_NAME_AND_KEY(77, PARTITION_LOCAL),
  SIGNAL_SUBSCRIPTION_BY_KEY_AND_NAME(78, PARTITION_LOCAL),

  USER_TASKS(79, PARTITION_LOCAL),
  USER_TASK_STATES(80, PARTITION_LOCAL),
  COMPENSATION_SUBSCRIPTION(81, PARTITION_LOCAL),

  PROCESS_DEFINITION_KEY_BY_PROCESS_ID_AND_DEPLOYMENT_KEY(82, GLOBAL),
  DMN_DECISION_KEY_BY_DECISION_ID_AND_DEPLOYMENT_KEY(83, GLOBAL),
  FORM_KEY_BY_FORM_ID_AND_DEPLOYMENT_KEY(84, GLOBAL),

  MESSAGE_CORRELATION(85, PARTITION_LOCAL),

  USERS(86, GLOBAL),
  @Deprecated
  USER_KEY_BY_USERNAME(87, GLOBAL),

  CLOCK(88, GLOBAL),

  AUTHORIZATIONS(89, GLOBAL),
  PERMISSIONS(90, GLOBAL),

  PROCESS_DEFINITION_KEY_BY_PROCESS_ID_AND_VERSION_TAG(91, GLOBAL),
  DMN_DECISION_KEY_BY_DECISION_ID_AND_VERSION_TAG(92, GLOBAL),
  FORM_KEY_BY_FORM_ID_AND_VERSION_TAG(93, GLOBAL),

  @Deprecated
  AUTHORIZATION_KEY_BY_RESOURCE_ID(94, GLOBAL),
  @Deprecated
  OWNER_TYPE_BY_OWNER_KEY(95, GLOBAL),

  ROUTING(96, GLOBAL),

  QUEUED_DISTRIBUTION(97, PARTITION_LOCAL),
  RETRIABLE_DISTRIBUTION(98, PARTITION_LOCAL),
  DISTRIBUTION_CONTINUATION(99, PARTITION_LOCAL),

  RESOURCES(100, GLOBAL),
  RESOURCE_VERSION(101, GLOBAL),
  RESOURCE_BY_ID_AND_VERSION(102, GLOBAL),
  RESOURCE_KEY_BY_RESOURCE_ID_AND_VERSION_TAG(103, GLOBAL),
  RESOURCE_KEY_BY_RESOURCE_ID_AND_DEPLOYMENT_KEY(104, GLOBAL),

  ROLES(105, GLOBAL),

  TENANTS(106, GLOBAL),

  USER_TASK_INTERMEDIATE_STATES(107, PARTITION_LOCAL),

  MAPPING_RULES(108, GLOBAL),

  ASYNC_REQUEST_METADATA(109, PARTITION_LOCAL),

  GROUPS(110, GLOBAL),

  @Deprecated
  REDISTRIBUTION(111, PARTITION_LOCAL),

  USERNAME_BY_USER_KEY(112, GLOBAL),
  CLAIM_BY_ID(113, GLOBAL),
  AUTHORIZATION_KEYS_BY_OWNER(114, GLOBAL),

  BATCH_OPERATION(115, PARTITION_LOCAL),
  PENDING_BATCH_OPERATION(116, PARTITION_LOCAL),
  BATCH_OPERATION_CHUNKS(117, PARTITION_LOCAL),

  VARIABLE_DOCUMENT_STATE_BY_SCOPE_KEY(118, PARTITION_LOCAL),

  RELATIONS_BY_ENTITY(119, GLOBAL),
  ENTITIES_BY_RELATION(120, GLOBAL),

  USER_TASK_INITIAL_ASSIGNEE(121, PARTITION_LOCAL),

  USAGE_METRICS(122, PARTITION_LOCAL),
  SCALING_STARTED_AT(123, GLOBAL),

  RUNTIME_INSTRUCTIONS(124, PARTITION_LOCAL),

  MULTI_INSTANCE_INPUT_COLLECTION(125, PARTITION_LOCAL),

  CLUSTER_VARIABLES(126, GLOBAL),

  CONDITIONAL_SUBSCRIPTION_BY_SUBSCRIPTION_KEY(127, PARTITION_LOCAL),

  CONDITIONAL_SUBSCRIPTION_BY_SCOPE_KEY(128, PARTITION_LOCAL),

  CONDITIONAL_SUBSCRIPTION_BY_PROCESS_DEFINITION_KEY(129, PARTITION_LOCAL),

  GLOBAL_LISTENERS(130, GLOBAL),
  GLOBAL_LISTENER_CURRENT_CONFIG(131, GLOBAL),
  GLOBAL_LISTENER_VERSIONED_CONFIG(132, PARTITION_LOCAL),
  GLOBAL_LISTENER_PINNED_CONFIG(133, PARTITION_LOCAL),

  CONDITIONAL_SUBSCRIPTION_PROCESS_INSTANCE_COUNT(134, PARTITION_LOCAL),

  // job metrics
  JOB_METRICS(135, PARTITION_LOCAL),
  JOB_METRICS_STRING_ENCODING(136, PARTITION_LOCAL),
  JOB_METRICS_META(137, PARTITION_LOCAL),

  CONDITIONAL_SUBSCRIPTION_BY_TENANT_ID(138, PARTITION_LOCAL),

  PROCESS_INSTANCE_KEY_BY_BUSINESS_ID(139, PARTITION_LOCAL),

  // backup range tracking
  CHECKPOINTS(140, PARTITION_LOCAL),
  BACKUP_RANGES(141, PARTITION_LOCAL),

  // root process instance counter
  ACTIVE_PROCESS_INSTANCE_COUNT(142, PARTITION_LOCAL),

  // agent instances (scoped to a process instance, which lives on a single partition)
  AGENT_INSTANCES(143, PARTITION_LOCAL),

  // metadata in a command distribuation record
  COMMAND_DISTRIBUTION_METADATA(144, PARTITION_LOCAL),

  // dedup state for the cross-partition message-start handshake on P_B; keyed by
  // (processDefinitionKey, messageKey) and stores the resulting processInstanceKey and a deletion
  // deadline (epoch millis) taken directly from the request's messageDeadline (= publishTime + ttl
  // on P_K), so the dedup row on P_B and the buffered message on P_K share the same lifetime
  // without any engine-internal time coupling. Lookups treat `deletionDeadline <= now` as a miss;
  // a scheduled sweeper removes such rows. PI lifecycle is intentionally not a signal — the
  // deadline bounds P_K's retry window, not the PI's lifetime.
  CROSS_PARTITION_MESSAGE_START_DEDUP(145, PARTITION_LOCAL),

  // Pending cross-partition message-start asks on P_K. Keyed by (messageKey, processDefinitionKey).
  // Stores the full ask payload so retries can resend without re-reading the original message.
  // Used in conjunction with a transient last-sent-timestamp tracker that is rebuilt from this CF
  // on recovery — entries exist iff an ask is outstanding; cleared when any reply is applied.
  CROSS_PARTITION_MESSAGE_START_ASK(146, PARTITION_LOCAL),

  // Marks a process-correlation-key lock entry on P_K as cross-partition: the holding instance was
  // created via the cross-partition message-start handshake. Keyed by (bpmnProcessId,
  // correlationKey) — the same pair as the existing local correlation-key lock — and stores the
  // holder instance's (processInstanceKey, tenantId) so the pull-based release loop can ask P_B
  // whether that specific instance is still active (the target partition is derived from the
  // instance key) and pick up the next buffered message for the correlation key once released. An
  // entry is "cross-partition" iff this CF has a value for the lock; local-PI lock entries are
  // absent from this CF and continue to be released by today's local completion path.
  CROSS_PARTITION_MESSAGE_START_LOCK(147, PARTITION_LOCAL),

  JOB_ACTIVATABLE_BY_PRIORITY(148, PARTITION_LOCAL),

  // Secondary index over buffered messages by Business ID, keyed by (tenantId, businessId,
  // messageKey). Maintained on the buffered message's own lifecycle: an entry is written when a
  // message that carries a businessId is buffered and removed when that message expires. It lets a
  // same-partition message-start that was skipped on Business-ID uniqueness be found again by the
  // freed businessId: when a holder instance completes/terminates, the post-transition re-drive
  // looks up blocked starts by businessId here and re-attempts the ordinary local start. Mirrors
  // the
  // correlation-key buffer's completion-driven re-drive (see ADR 0002 D5).
  MESSAGE_BY_BUSINESS_ID(149, PARTITION_LOCAL),
  // agent history items keyed by history item key
  AGENT_HISTORY(150, PARTITION_LOCAL),
  // secondary index: (jobKey, jobLeaseToken, historyItemKey) → ∅; supports prefix iteration by job
  // key or job key + lease
  AGENT_HISTORY_BY_JOB_KEY(151, PARTITION_LOCAL),
  // secondary index: (processInstanceKey, agentInstanceKey) → ∅; supports prefix iteration by
  // process instance key to find every agent instance still associated with it
  AGENT_INSTANCES_BY_PROCESS_INSTANCE_KEY(152, PARTITION_LOCAL),
  // pending secret references: (storeId, secretReference) → ∅
  PENDING_SECRET_REFERENCES(153, PARTITION_LOCAL),
  // secondary index: (jobKey, storeId, secretReference) → ∅; supports prefix iteration by job key
  SECRET_REFERENCES_BY_JOB(154, PARTITION_LOCAL),
  // secondary index: (storeId, secretReference, jobKey) → ∅; supports prefix iteration by (storeId,
  // secretReference)
  JOBS_BY_SECRET_REFERENCE(155, PARTITION_LOCAL),
  // suspension marker: processInstanceKey -> State (SUSPENDED/RESUMING); presence of an entry
  // means the process instance has a suspension marker (either SUSPENDED or still draining as
  // RESUMING) — the marker is only removed once resuming has fully completed
  SUSPENDED_PROCESS_INSTANCES(156, PARTITION_LOCAL),
  // (processInstanceKey, bufferedCommandKey) -> BufferedCommandRecord; the composite key supports
  // FIFO prefix iteration of buffered commands for a process instance (bufferedCommandKey is
  // KeyGenerator-issued and therefore monotonically increasing, so key order == FIFO insertion
  // order), and also stores the record directly so a visit/drain never needs a second point lookup
  BUFFERED_COMMANDS_BY_PROCESS_INSTANCE_KEY(158, PARTITION_LOCAL),

  // (processDefinitionKey, partitionId) → ∅: partitions that still owe a drain report for a
  // definition being deleted while it has running instances. Lives on the aggregating partition.
  PENDING_PROCESS_DELETIONS_PER_PARTITION(159, PARTITION_LOCAL),

  // holder processInstanceKey -> (bpmnProcessId, correlationKey, tenantId, messageKey).
  // Origin entry for a cross-partition message-start holder, written on P_B so it can push a
  // RELEASE to P_K (addressed by messageKey's partition bits) when the holder completes/terminates.
  // Present only on P_B — the symmetric STARTED on P_K writes nothing here. See
  // CrossPartitionMessageStartHolderOrigin and the STARTED / PUSHED appliers for the full
  // write/delete lifecycle and the migration rationale.
  CROSS_PARTITION_MESSAGE_START_HOLDER_ORIGIN(160, PARTITION_LOCAL),

  // (processDefinitionKey, elementId) -> agentDefinitionKey. Minted once per AI agent element at
  // deploy time and replicated identically to every partition (like process/decision/form
  // definitions), so this is GLOBAL rather than PARTITION_LOCAL.
  AGENT_DEFINITION_KEY_BY_PROCESS_DEFINITION_KEY_AND_ELEMENT_ID(161, GLOBAL),

  // agentDefinitionKey -> DbAgentDefinition (the full AgentDefinitionRecord). Populated alongside
  // AGENT_DEFINITION_KEY_BY_PROCESS_DEFINITION_KEY_AND_ELEMENT_ID at deploy time, so the record can
  // be fully retrieved, without re-deriving it from the parsed BPMN model. GLOBAL for the same
  // reason as the sibling CF above.
  AGENT_DEFINITION_BY_KEY(162, GLOBAL),

  /**
   * Indexes every job of a process instance, keyed [processInstanceKey | jobKey], so resume can
   * find a suspended instance's jobs by an ordered prefix scan from its resume cursor. Only resume
   * reads it; suspend still walks the element instance tree.
   *
   * <p>Filled at job creation (8.10+); backfilled on suspension for older jobs, so it is complete
   * for every currently {@code SUSPENDED} job but not an authoritative "all jobs of this instance"
   * list.
   */
  JOBS_BY_PROCESS_INSTANCE(163, PARTITION_LOCAL),

  // (agentInstanceKey, historyItemId) -> agentHistoryKey. Records every history item ever
  // committed for an agent instance, so a later job resending an id that an earlier, already-
  // completed job committed can still be recognized as a duplicate — pending state alone can't do
  // this, since a committed item is deleted from it. Retained for the agent instance's whole
  // lifetime and deleted in one pass when the instance completes (see
  // AgentInstanceCompletedApplier).
  AGENT_HISTORY_COMMITTED_IDS(164, PARTITION_LOCAL),

  // (agentInstanceKey, historyItemId) -> ∅. Records every history item whose metrics were ever
  // accumulated for an agent instance, independent of AGENT_HISTORY_COMMITTED_IDS: a discarded
  // item leaves no trace in that store, so a later job resending the same id would otherwise
  // re-accumulate its metrics. Written when an item is first created (see
  // AgentHistoryCreatedApplier), survives commit/discard, and is deleted in one pass when the
  // instance completes (see AgentInstanceCompletedApplier).
  AGENT_HISTORY_METRICS_ACCUMULATED_IDS(165, PARTITION_LOCAL),

  /**
   * Tracks the user tasks a suspension walk has suspended, keyed [processInstanceKey |
   * userTaskKey], so overlapping walks suspend each task once and resume can find them by an
   * ordered prefix scan from its resume cursor. Cleared when the task is resumed or deleted.
   */
  USER_TASKS_SUSPENDED_BY_PROCESS_INSTANCE(166, PARTITION_LOCAL),

  /**
   * probeKey -> the probe, its lifecycle state ({@code ACTIVATABLE}, {@code
   * WAITING_FOR_SECRET_RESOLUTION} or {@code ACTIVATED}) and the worker of the poll that collected
   * it. A probe lives only on the partition that created it, until it ends.
   */
  PROBES(167, PARTITION_LOCAL),

  /**
   * [[probeId | probeKey] | tenantId] -> ∅: the probes that wait for a poll, found by a prefix scan
   * on the probe ID, as jobs by their type in {@link #JOB_ACTIVATABLE_BY_PRIORITY}, without the
   * priority.
   */
  PROBES_ACTIVATABLE(168, PARTITION_LOCAL),

  /** [deadline | probeKey] -> ∅: the probes in deadline order, for the time-out scheduler. */
  PROBE_DEADLINES(169, PARTITION_LOCAL),

  /**
   * The open policy update of the partition, keyed [updateId]: its identifiers and how many of its
   * chunks are buffered. Only partition 1 holds one. Removed when the policy version is committed.
   * One more row, under a constant key, holds the identifiers of the update discarded last.
   */
  POLICY_UPDATE(170, PARTITION_LOCAL),

  /**
   * The buffered chunks of the open policy update, keyed [updateId | chunkIndex]. Removed with the
   * update when the policy version is committed.
   */
  POLICY_UPDATE_CHUNK(171, PARTITION_LOCAL),

  /**
   * The committed policy of a partition that Hub manages, as a single row under a constant key.
   * Global, so a partition added by scaling starts with the current policy version. An update that
   * is still being applied is not part of it: that only exists on partition 1.
   */
  POLICY(172, GLOBAL),

  /**
   * Reserved for the committed cluster behavior: a single entry, the set of enabled capabilities
   * and the behavior version. Global, so a partition added by scaling starts with the current set;
   * each partition still commits independently. Not used yet.
   */
  COMMITTED_CLUSTER_BEHAVIOR(173, GLOBAL),

  /**
   * [probeKey | [storeId | secretReference]] -> ∅: the secret references a parked probe waits for,
   * as {@link #SECRET_REFERENCES_BY_JOB} for jobs. Cleared when the probe becomes activatable again
   * or ends.
   */
  SECRET_REFERENCES_BY_PROBE(174, PARTITION_LOCAL),

  /**
   * [[storeId | secretReference] | probeKey] -> ∅: the probes parked on a secret reference, as
   * {@link #JOBS_BY_SECRET_REFERENCE} for jobs. Cleared with {@link #SECRET_REFERENCES_BY_PROBE}.
   */
  PROBES_BY_SECRET_REFERENCE(175, PARTITION_LOCAL),

  /**
   * Marker for suspended process definitions: processDefinitionKey -> nil. An entry means the
   * definition is suspended; it is only set and removed by event appliers. Global, so a partition
   * added by scaling starts with the same suspended definitions.
   */
  SUSPENDED_PROCESS_DEFINITIONS(176, GLOBAL),

  /** caseKey -> case: the cases, the primary storage of the case. */
  CASE(177, PARTITION_LOCAL),

  /**
   * rootProcessInstanceKey -> caseKey: finds the case of a root process instance. Cleared with
   * {@link #CASE}.
   */
  CASE_KEY_BY_ROOT_PROCESS_INSTANCE_KEY(178, PARTITION_LOCAL),

  /** The Hub events partition 1 has received, keyed [seqNo]. Only partition 1 uses it. */
  HUB_EVENT(179, PARTITION_LOCAL),

  /** caseKey, elementId -> stage: the stages of the cases. */
  CASE_STAGE(180, PARTITION_LOCAL),

  /**
   * distributionKey -> hooks: the commands that the distributing partition writes once a command
   * distribution reaches a trigger. Removed when the distribution completed.
   */
  COMMAND_DISTRIBUTION_HOOKS(181, PARTITION_LOCAL),

  /**
   * [distributionKey | partitionId] -> nil: the partitions that deferred completing the work a
   * command distribution started there, on acknowledging it or, for the distributing partition, on
   * distributing it. Removed when the partition completed.
   */
  COMMAND_DISTRIBUTION_PENDING_COMPLETION(182, PARTITION_LOCAL),

  /**
   * [referenceId | distributionKey] -> nil: the distributions this partition knows by their
   * reference id, the distributed command's value type and intent numbers and the feature's
   * reference key of the work. The distributing partition keeps a distribution it deferred until it
   * completed, its own work is deferred while {@link #COMMAND_DISTRIBUTION_PENDING_COMPLETION} has
   * it; a receiving partition keeps one only while it deferred completing the work.
   */
  COMMAND_DISTRIBUTION_BY_REFERENCE_ID(183, PARTITION_LOCAL),

  /**
   * distributionKey -> referenceId: the distributions as in {@link
   * #COMMAND_DISTRIBUTION_BY_REFERENCE_ID}, by distribution. Removed with it.
   */
  COMMAND_DISTRIBUTION_REFERENCE_BY_DISTRIBUTION_KEY(184, PARTITION_LOCAL),

  /**
   * [storageOrdinal] -> persisted storage ordinal: the storage ordinal with its lifecycle data.
   * Only partition 1 writes it.
   */
  STORAGE_ORDINAL_MANAGEMENT_ORDINALS(185, PARTITION_LOCAL),

  /**
   * [key built from the scope id of the issuing strategy] -> storageOrdinal: the storage ordinal
   * that is active for that scope now. Only partition 1 writes it.
   */
  STORAGE_ORDINAL_MANAGEMENT_ACTIVE_ORDINALS(186, PARTITION_LOCAL),

  /**
   * [storageOrdinal] -> persisted partition storage ordinal: the storage ordinal with its lifecycle
   * data, as this partition has it.
   */
  STORAGE_ORDINAL_PARTITION_ORDINALS(187, PARTITION_LOCAL),

  /**
   * [key built from the scope id of the issuing strategy] -> storageOrdinal: the storage ordinal
   * that is active for that scope on this partition now.
   */
  STORAGE_ORDINAL_PARTITION_ACTIVE_ORDINALS(188, PARTITION_LOCAL);

  private final int value;
  private final ColumnFamilyScope columnFamilyScope;

  /**
   * @param value the value of the column family, which is used to identify it in the database
   * @param columnFamilyScope the scope of the column family, which determines whether it is global
   *     or partition-local:
   *     <ul>
   *       <li>{@link ColumnFamilyScope#GLOBAL} - the column family is global and shared across all
   *           partitions: when new partitions are created, they will be sent to the newly created
   *           partitions.
   *           <p>Examples: Process definitions, DMN decisions, forms, users, roles, tenants, etc.
   *       <li>{@link ColumnFamilyScope#PARTITION_LOCAL} - the column family is partition-local and
   *           only exists in the partition it was created in: when new partitions are created, they
   *           will not be sent to the newly created partitions.
   *           <p>Examples: Element instances, variables, jobs, messages, timers, incidents, etc.
   *     </ul>
   *     NOTE: The correct {@link ColumnFamilyScope} is crucial for the correctness of dynamic
   *     scaling partitions.
   */
  ZbColumnFamilies(final int value, final ColumnFamilyScope columnFamilyScope) {
    this.value = value;
    this.columnFamilyScope = columnFamilyScope;
  }

  @Override
  public int getValue() {
    return value;
  }

  @Override
  public ColumnFamilyScope partitionScope() {
    return columnFamilyScope;
  }
}

/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.processing.policy;

import io.camunda.zeebe.engine.processing.Rejection;
import io.camunda.zeebe.engine.processing.streamprocessor.writers.StateWriter;
import io.camunda.zeebe.engine.state.immutable.PolicyUpdateState;
import io.camunda.zeebe.engine.state.policy.PersistedPolicyUpdate;
import io.camunda.zeebe.protocol.impl.encoding.InternalOperationReference;
import io.camunda.zeebe.protocol.impl.record.value.policyupdate.PolicyUpdateRecord;
import io.camunda.zeebe.protocol.record.InternalOperationType;
import io.camunda.zeebe.protocol.record.RejectionType;
import io.camunda.zeebe.protocol.record.intent.PolicyUpdateIntent;
import io.camunda.zeebe.stream.api.FollowUpCommandMetadata;
import io.camunda.zeebe.stream.api.records.TypedRecord;
import java.util.Optional;
import org.jspecify.annotations.NullMarked;

/**
 * Links the identity commands of a policy update to the update. {@link
 * PolicyUpdateApplyChunkProcessor} writes them with the update's key as internal operation
 * reference of type {@link InternalOperationType#POLICY_UPDATE}.
 *
 * <p>The identity processors use it to end the update when one of its commands cannot be applied,
 * and to reject the commands that follow once the update has ended; see {@code
 * AbstractIdentityCommandProcessor}. A command that is rejected for its content rejects the update,
 * as the same change set would be rejected again; an unexpected error fails it, so it may be tried
 * again. On a hub-managed physical tenant, they also use it to reject every identity command that
 * is not part of a policy update, as Hub is the only source of its identity data.
 *
 * <p>Distributed commands don't carry the reference, so this only works on the partition that
 * applies the update.
 */
@NullMarked
public final class PolicyUpdateBehavior {

  private final PolicyUpdateState policyUpdateState;
  private final StateWriter stateWriter;
  private final boolean hubManaged;

  public PolicyUpdateBehavior(
      final PolicyUpdateState policyUpdateState,
      final StateWriter stateWriter,
      final boolean hubManaged) {
    this.policyUpdateState = policyUpdateState;
    this.stateWriter = stateWriter;
    this.hubManaged = hubManaged;
  }

  /** The metadata for an identity command of the update. */
  static FollowUpCommandMetadata metadataFor(final PersistedPolicyUpdate update) {
    return FollowUpCommandMetadata.of(
        builder ->
            builder.internalOperationReference(
                InternalOperationReference.policyUpdate(update.getUpdateKey())));
  }

  /** Whether the identity command was written for a policy update. */
  private static boolean isPartOfPolicyUpdate(final TypedRecord<?> command) {
    return InternalOperationReference.of(command).type() == InternalOperationType.POLICY_UPDATE;
  }

  /**
   * Whether Hub forbids the identity command: Hub manages the physical tenant, and the command is
   * not part of a policy update, for example as it was sent through the identity APIs. Only Hub may
   * change the identity data of such a tenant. Reject a forbidden command as {@link
   * RejectionType#FORBIDDEN}, with {@link #forbiddenByHubReason} as reason.
   */
  public boolean isForbiddenByHub(final TypedRecord<?> command) {
    return hubManaged && !isPartOfPolicyUpdate(command);
  }

  /** The reason to reject an identity command that {@link #isForbiddenByHub} forbids. */
  public static String forbiddenByHubReason(final TypedRecord<?> command) {
    return ("Expected command %s.%s to be part of a policy update from Hub, as Hub manages the"
            + " identity data of this physical tenant, but it is not")
        .formatted(command.getValueType(), command.getIntent());
  }

  /**
   * Rejects a user command while Hub manages the physical tenant. Its users come from its identity
   * provider, and Hub never sends users, so no user command may change its identity data.
   */
  public Optional<Rejection> checkUserCommandAllowed(final TypedRecord<?> command) {
    if (!hubManaged) {
      return Optional.empty();
    }
    return Optional.of(
        new Rejection(
            RejectionType.FORBIDDEN,
            ("Expected to process command %s.%s, but the users of a hub-managed physical tenant"
                    + " come from its identity provider")
                .formatted(command.getValueType(), command.getIntent())));
  }

  /**
   * Rejects an identity command of a policy update that is no longer open. The update ended when an
   * earlier identity command of it could not be applied, and its remaining identity commands must
   * not change the identity state.
   */
  public Optional<Rejection> checkUpdateIsOpen(final TypedRecord<?> command) {
    if (!isPartOfPolicyUpdate(command) || findOpenUpdate(command).isPresent()) {
      return Optional.empty();
    }
    return Optional.of(
        new Rejection(
            RejectionType.INVALID_STATE,
            ("Expected policy update with key '%d' to be open when its command %s.%s is processed,"
                    + " but it ended or no longer exists")
                .formatted(
                    command.getInternalOperationReference(),
                    command.getValueType(),
                    command.getIntent())));
  }

  /**
   * Rejects the open update if the identity command belongs to it, because the command was rejected
   * for its content, for example as it refers to an entity that does not exist. The same change set
   * would be rejected again, so its Hub event is finished as {@code REJECTED}, and the Hub sequence
   * moves past it. The identity commands of the update that were applied before stay applied.
   * Rejecting the update removes it, so {@link #checkUpdateIsOpen} rejects its remaining identity
   * commands.
   *
   * @param cause why the command could not be applied, e.g. its rejection
   */
  public void rejectOpenUpdate(final TypedRecord<?> command, final String cause) {
    findOpenUpdate(command)
        .ifPresent(
            update ->
                stateWriter.appendFollowUpEvent(
                    update.getUpdateKey(),
                    PolicyUpdateIntent.REJECTED,
                    endingEvent(command, update, cause)));
  }

  /**
   * Fails the open update if the identity command belongs to it, because the command could not be
   * applied for a reason other than its content, like an unexpected error. The update may be tried
   * again under the same Hub sequence. Failing the update removes it, so {@link #checkUpdateIsOpen}
   * rejects its remaining identity commands.
   *
   * @param cause why the command could not be applied
   */
  public void failOpenUpdate(final TypedRecord<?> command, final String cause) {
    findOpenUpdate(command)
        .ifPresent(
            update ->
                stateWriter.appendFollowUpEvent(
                    update.getUpdateKey(),
                    PolicyUpdateIntent.FAILED,
                    endingEvent(command, update, cause)));
  }

  private static PolicyUpdateRecord endingEvent(
      final TypedRecord<?> command, final PersistedPolicyUpdate update, final String cause) {
    return PolicyUpdateRecords.withoutPolicyData(update.getUpdate(), -1)
        .setErrorMessage(
            "Expected command %s.%s of policy update '%s' to be applied, but it %s"
                .formatted(
                    command.getValueType(),
                    command.getIntent(),
                    update.getUpdate().getUpdateId(),
                    cause));
  }

  /**
   * The open update with the given id. It is absent if the update failed, was rejected, was
   * committed or was never appended, or if another update is open.
   */
  public Optional<PersistedPolicyUpdate> findOpenUpdate(final String updateId) {
    return policyUpdateState
        .getOpenUpdate()
        .filter(update -> update.getUpdate().getUpdateId().equals(updateId));
  }

  private Optional<PersistedPolicyUpdate> findOpenUpdate(final TypedRecord<?> command) {
    if (!isPartOfPolicyUpdate(command)) {
      return Optional.empty();
    }
    return policyUpdateState
        .getOpenUpdate()
        .filter(update -> update.getUpdateKey() == command.getInternalOperationReference());
  }
}

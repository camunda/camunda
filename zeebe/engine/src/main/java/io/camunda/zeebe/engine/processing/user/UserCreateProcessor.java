/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.processing.user;

import io.camunda.zeebe.engine.processing.distribution.CommandDistributionBehavior;
import io.camunda.zeebe.engine.processing.identity.PermissionsBehavior;
import io.camunda.zeebe.engine.processing.policy.PolicyUpdateBehavior;
import io.camunda.zeebe.engine.processing.streamprocessor.DistributedTypedRecordProcessor;
import io.camunda.zeebe.engine.processing.streamprocessor.writers.StateWriter;
import io.camunda.zeebe.engine.processing.streamprocessor.writers.TypedCommandWriter;
import io.camunda.zeebe.engine.processing.streamprocessor.writers.TypedRejectionWriter;
import io.camunda.zeebe.engine.processing.streamprocessor.writers.TypedResponseWriter;
import io.camunda.zeebe.engine.processing.streamprocessor.writers.Writers;
import io.camunda.zeebe.engine.state.distribution.DistributionQueue;
import io.camunda.zeebe.engine.state.immutable.ProcessingState;
import io.camunda.zeebe.engine.state.immutable.UserState;
import io.camunda.zeebe.protocol.impl.record.value.authorization.AuthorizationRecord;
import io.camunda.zeebe.protocol.impl.record.value.user.UserRecord;
import io.camunda.zeebe.protocol.record.RejectionType;
import io.camunda.zeebe.protocol.record.intent.AuthorizationIntent;
import io.camunda.zeebe.protocol.record.intent.UserIntent;
import io.camunda.zeebe.protocol.record.value.AuthorizationOwnerType;
import io.camunda.zeebe.protocol.record.value.AuthorizationResourceMatcher;
import io.camunda.zeebe.protocol.record.value.AuthorizationResourceType;
import io.camunda.zeebe.protocol.record.value.PermissionType;
import io.camunda.zeebe.stream.api.records.TypedRecord;
import io.camunda.zeebe.stream.api.state.KeyGenerator;
import java.util.Set;

public class UserCreateProcessor implements DistributedTypedRecordProcessor<UserRecord> {

  private static final String USER_ALREADY_EXISTS_ERROR_MESSAGE =
      "Expected to create user with username '%s', but a user with this username already exists";
  private final UserState userState;
  private final KeyGenerator keyGenerator;
  private final StateWriter stateWriter;
  private final TypedRejectionWriter rejectionWriter;
  private final TypedResponseWriter responseWriter;
  private final CommandDistributionBehavior distributionBehavior;
  private final PermissionsBehavior permissionsBehavior;
  private final PolicyUpdateBehavior policyUpdateBehavior;
  private final TypedCommandWriter commandWriter;

  public UserCreateProcessor(
      final KeyGenerator keyGenerator,
      final ProcessingState state,
      final Writers writers,
      final CommandDistributionBehavior distributionBehavior,
      final PermissionsBehavior permissionsBehavior,
      final PolicyUpdateBehavior policyUpdateBehavior) {
    userState = state.getUserState();
    this.keyGenerator = keyGenerator;
    stateWriter = writers.state();
    rejectionWriter = writers.rejection();
    responseWriter = writers.response();
    this.distributionBehavior = distributionBehavior;
    this.permissionsBehavior = permissionsBehavior;
    this.policyUpdateBehavior = policyUpdateBehavior;
    commandWriter = writers.command();
  }

  @Override
  public void processNewCommand(final TypedRecord<UserRecord> command) {
    final var rejection = policyUpdateBehavior.checkUserCommandAllowed(command);
    if (rejection.isPresent()) {
      rejectionWriter.appendRejection(command, rejection.get().type(), rejection.get().reason());
      responseWriter.writeRejectedResponseOnCommand(
          command, rejection.get().type(), rejection.get().reason());
      return;
    }

    final var authResult =
        permissionsBehavior.isAuthorized(
            command, AuthorizationResourceType.USER, PermissionType.CREATE);
    if (authResult.isLeft()) {
      final var authRejection = authResult.getLeft();
      rejectionWriter.appendRejection(command, authRejection.type(), authRejection.reason());
      responseWriter.writeRejectedResponseOnCommand(
          command, authRejection.type(), authRejection.reason());
      return;
    }

    final var username = command.getValue().getUsername();
    final var user = userState.getUser(username);

    if (user.isPresent()) {
      final var message = USER_ALREADY_EXISTS_ERROR_MESSAGE.formatted(user.get().getUsername());
      rejectionWriter.appendRejection(command, RejectionType.ALREADY_EXISTS, message);
      responseWriter.writeRejectedResponseOnCommand(command, RejectionType.ALREADY_EXISTS, message);
      return;
    }

    final long key = keyGenerator.nextKey();
    command.getValue().setUserKey(key);

    stateWriter.appendFollowUpEvent(key, UserIntent.CREATED, command.getValue());
    addUserPermissions(key, username);
    responseWriter.writeAcceptedResponseOnCommand(
        key, UserIntent.CREATED, command.getValue(), command);

    distributionBehavior
        .withKey(key)
        .inQueue(DistributionQueue.IDENTITY.getQueueId())
        .distribute(command);
  }

  @Override
  public void processDistributedCommand(final TypedRecord<UserRecord> command) {
    final var record = command.getValue();

    userState
        .getUser(record.getUserKey())
        .ifPresentOrElse(
            user -> {
              final var message = USER_ALREADY_EXISTS_ERROR_MESSAGE.formatted(user.getUsername());
              rejectionWriter.appendRejection(command, RejectionType.ALREADY_EXISTS, message);
            },
            () -> {
              stateWriter.appendFollowUpEvent(command.getKey(), UserIntent.CREATED, record);
            });

    distributionBehavior.acknowledgeCommand(command);
  }

  private void addUserPermissions(final long key, final String username) {
    final var authorizationRecord =
        new AuthorizationRecord()
            .setOwnerId(username)
            .setOwnerType(AuthorizationOwnerType.USER)
            .setResourceType(AuthorizationResourceType.USER)
            .setResourceMatcher(AuthorizationResourceMatcher.ID)
            .setResourceId(username)
            .setPermissionTypes(Set.of(PermissionType.READ));

    commandWriter.appendFollowUpCommand(key, AuthorizationIntent.CREATE, authorizationRecord);
  }
}

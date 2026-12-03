/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.processing.comment;

import io.camunda.security.core.auth.RequiredAuthorization;
import io.camunda.zeebe.auth.Authorization;
import io.camunda.zeebe.engine.processing.Rejection;
import io.camunda.zeebe.engine.processing.identity.AuthorizationRejectionMapper;
import io.camunda.zeebe.engine.processing.identity.authorization.CslAuthorizationCheck;
import io.camunda.zeebe.engine.processing.streamprocessor.TypedRecordProcessor;
import io.camunda.zeebe.engine.processing.streamprocessor.writers.StateWriter;
import io.camunda.zeebe.engine.processing.streamprocessor.writers.TypedRejectionWriter;
import io.camunda.zeebe.engine.processing.streamprocessor.writers.TypedResponseWriter;
import io.camunda.zeebe.engine.processing.streamprocessor.writers.Writers;
import io.camunda.zeebe.engine.state.immutable.ElementInstanceState;
import io.camunda.zeebe.engine.state.immutable.ProcessingState;
import io.camunda.zeebe.protocol.impl.record.value.comment.CommentRecord;
import io.camunda.zeebe.protocol.impl.record.value.processinstance.ProcessInstanceRecord;
import io.camunda.zeebe.protocol.record.RejectionType;
import io.camunda.zeebe.protocol.record.intent.CommentIntent;
import io.camunda.zeebe.protocol.record.mapper.AuthzModelMapper;
import io.camunda.zeebe.protocol.record.value.AuthorizationResourceType;
import io.camunda.zeebe.protocol.record.value.BpmnElementType;
import io.camunda.zeebe.protocol.record.value.PermissionType;
import io.camunda.zeebe.stream.api.records.TypedRecord;
import io.camunda.zeebe.stream.api.state.KeyGenerator;
import java.util.Map;

/**
 * Adds a comment to an active process instance. The engine only knows active process instances, so
 * a completed or terminated process instance can't receive comments. The creator is taken from the
 * authenticated user or client of the command, never from the request.
 */
public final class CommentCreateProcessor implements TypedRecordProcessor<CommentRecord> {

  public static final int MAX_CONTENT_LENGTH = 10_000;

  private static final String ERROR_NOT_FOUND =
      "Expected to add a comment to process instance with key '%d', but no such process instance was found";
  private static final String ERROR_NOT_ACTIVE =
      "Expected to add a comment to process instance with key '%d', but the process instance is not active";
  private static final String ERROR_EMPTY_CONTENT =
      "Expected to add a comment to process instance with key '%d', but the content is empty";
  private static final String ERROR_CONTENT_TOO_LONG =
      "Expected to add a comment to process instance with key '%d', but the content has %d characters, more than the maximum of %d";

  private static final String CREATOR_TYPE_USER = "USER";
  private static final String CREATOR_TYPE_CLIENT = "CLIENT";

  private final StateWriter stateWriter;
  private final TypedResponseWriter responseWriter;
  private final TypedRejectionWriter rejectionWriter;
  private final ElementInstanceState elementInstanceState;
  private final CslAuthorizationCheck cslCheck;
  private final KeyGenerator keyGenerator;

  public CommentCreateProcessor(
      final Writers writers,
      final ProcessingState processingState,
      final CslAuthorizationCheck cslCheck,
      final KeyGenerator keyGenerator) {
    stateWriter = writers.state();
    responseWriter = writers.response();
    rejectionWriter = writers.rejection();
    elementInstanceState = processingState.getElementInstanceState();
    this.cslCheck = cslCheck;
    this.keyGenerator = keyGenerator;
  }

  @Override
  public void processRecord(final TypedRecord<CommentRecord> command) {
    final CommentRecord value = command.getValue();
    final long processInstanceKey = value.getProcessInstanceKey();
    final var processInstance = elementInstanceState.getInstance(processInstanceKey);

    if (processInstance == null
        || processInstance.getValue().getBpmnElementType() != BpmnElementType.PROCESS) {
      reject(command, RejectionType.NOT_FOUND, ERROR_NOT_FOUND.formatted(processInstanceKey));
      return;
    }

    final ProcessInstanceRecord processInstanceRecord = processInstance.getValue();
    final var isAuthorized =
        cslCheck.checkAuthorizationAndTenant(
            command,
            RequiredAuthorization.of(
                b ->
                    b.resourceType(
                            AuthzModelMapper.fromProtocol(
                                AuthorizationResourceType.PROCESS_DEFINITION))
                        .permissionType(
                            AuthzModelMapper.fromProtocol(PermissionType.UPDATE_PROCESS_INSTANCE))
                        .resourceId(processInstanceRecord.getBpmnProcessId())),
            processInstanceRecord,
            AuthorizationRejectionMapper.forbidden(
                PermissionType.UPDATE_PROCESS_INSTANCE,
                AuthorizationResourceType.PROCESS_DEFINITION),
            processInstanceRecord.getTenantId(),
            new Rejection(RejectionType.NOT_FOUND, ERROR_NOT_FOUND.formatted(processInstanceKey)));
    if (isAuthorized.isLeft()) {
      final var rejection = isAuthorized.getLeft();
      reject(command, rejection.type(), rejection.reason());
      return;
    }

    if (processInstance.isTerminating() || processInstance.isInFinalState()) {
      reject(command, RejectionType.INVALID_STATE, ERROR_NOT_ACTIVE.formatted(processInstanceKey));
      return;
    }

    final String content = value.getContent();
    if (content.isBlank()) {
      reject(
          command,
          RejectionType.INVALID_ARGUMENT,
          ERROR_EMPTY_CONTENT.formatted(processInstanceKey));
      return;
    }
    if (content.length() > MAX_CONTENT_LENGTH) {
      reject(
          command,
          RejectionType.INVALID_ARGUMENT,
          ERROR_CONTENT_TOO_LONG.formatted(
              processInstanceKey, content.length(), MAX_CONTENT_LENGTH));
      return;
    }

    final var comment =
        new CommentRecord()
            .setProcessInstanceKey(processInstanceKey)
            .setRootProcessInstanceKey(processInstanceRecord.getRootProcessInstanceKey())
            .setProcessDefinitionKey(processInstanceRecord.getProcessDefinitionKey())
            .setBpmnProcessId(processInstanceRecord.getBpmnProcessId())
            .setTenantId(processInstanceRecord.getTenantId())
            .setStorageOrdinal(processInstanceRecord.getStorageOrdinal())
            .setContent(content);
    setCreator(comment, command.getAuthorizations());

    final long commentKey = keyGenerator.nextKey();
    stateWriter.appendFollowUpEvent(commentKey, CommentIntent.CREATED, comment);
    responseWriter.writeAcceptedResponseOnCommand(
        commentKey, CommentIntent.CREATED, comment, command);
  }

  /**
   * A user is the author of what they write, so a username wins over a client id when a command
   * carries both, for example a user signed in to a web app that has its own client.
   */
  private static void setCreator(final CommentRecord comment, final Map<String, Object> claims) {
    final Object username = claims.get(Authorization.AUTHORIZED_USERNAME);
    if (username != null) {
      comment.setCreatorId(username.toString()).setCreatorType(CREATOR_TYPE_USER);
      return;
    }

    final Object clientId = claims.get(Authorization.AUTHORIZED_CLIENT_ID);
    if (clientId != null) {
      comment.setCreatorId(clientId.toString()).setCreatorType(CREATOR_TYPE_CLIENT);
    }
  }

  private void reject(
      final TypedRecord<CommentRecord> command,
      final RejectionType rejectionType,
      final String reason) {
    rejectionWriter.appendRejection(command, rejectionType, reason);
    responseWriter.writeRejectedResponseOnCommand(command, rejectionType, reason);
  }
}

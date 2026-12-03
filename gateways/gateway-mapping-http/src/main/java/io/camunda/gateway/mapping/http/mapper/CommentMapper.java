/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.gateway.mapping.http.mapper;

import static io.camunda.gateway.mapping.http.validator.ErrorMessages.ERROR_MESSAGE_EMPTY_ATTRIBUTE;
import static io.camunda.gateway.mapping.http.validator.ErrorMessages.ERROR_MESSAGE_TOO_MANY_CHARACTERS;
import static io.camunda.gateway.mapping.http.validator.RequestValidator.validate;

import io.camunda.gateway.mapping.http.RequestMapper;
import io.camunda.gateway.mapping.http.util.KeyUtil;
import io.camunda.gateway.protocol.model.CommentCreationInstruction;
import io.camunda.gateway.protocol.model.CommentCreationResult;
import io.camunda.service.CommentServices.CommentCreateRequest;
import io.camunda.service.CommentServices.CreatedComment;
import io.camunda.zeebe.util.Either;
import org.apache.commons.lang3.StringUtils;
import org.springframework.http.ProblemDetail;

public final class CommentMapper {

  /** Same limit as the engine, which rejects longer comments. */
  public static final int MAX_CONTENT_LENGTH = 10_000;

  private CommentMapper() {}

  public static Either<ProblemDetail, CommentCreateRequest> toCreateComment(
      final long processInstanceKey, final CommentCreationInstruction request) {
    final String content = request == null ? null : request.getContent();
    return RequestMapper.getResult(
        validate(
            violations -> {
              if (StringUtils.isBlank(content)) {
                violations.add(ERROR_MESSAGE_EMPTY_ATTRIBUTE.formatted("content"));
              } else if (content.length() > MAX_CONTENT_LENGTH) {
                violations.add(
                    ERROR_MESSAGE_TOO_MANY_CHARACTERS.formatted("content", MAX_CONTENT_LENGTH));
              }
            }),
        () -> new CommentCreateRequest(processInstanceKey, content));
  }

  public static CommentCreationResult toCommentCreationResult(final CreatedComment created) {
    return CommentCreationResult.Builder.create()
        .commentKey(KeyUtil.keyToString(created.commentKey()))
        .processInstanceKey(KeyUtil.keyToString(created.comment().getProcessInstanceKey()))
        .build();
  }
}

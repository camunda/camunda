/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.gateway.mapping.http.validator;

import static io.camunda.gateway.mapping.http.validator.ErrorMessages.ERROR_MESSAGE_AT_LEAST_ONE_FIELD;
import static io.camunda.gateway.mapping.http.validator.ErrorMessages.ERROR_MESSAGE_EMPTY_ATTRIBUTE;
import static io.camunda.gateway.mapping.http.validator.ErrorMessages.ERROR_MESSAGE_ILLEGAL_CHARACTER;
import static io.camunda.gateway.mapping.http.validator.ErrorMessages.ERROR_MESSAGE_INVALID_ATTRIBUTE_VALUE;
import static io.camunda.gateway.mapping.http.validator.ErrorMessages.ERROR_MESSAGE_TOO_MANY_CHARACTERS;
import static io.camunda.gateway.mapping.http.validator.RequestValidator.validate;
import static io.camunda.gateway.mapping.http.validator.RequestValidator.validateBusinessId;

import io.camunda.gateway.mapping.http.search.SearchQueryFilterMapper;
import io.camunda.gateway.protocol.model.JobActivationCancellationRequest;
import io.camunda.gateway.protocol.model.JobActivationRequest;
import io.camunda.gateway.protocol.model.JobBatchUpdateRequest;
import io.camunda.gateway.protocol.model.JobChangeset;
import io.camunda.gateway.protocol.model.JobCompletionRequest;
import io.camunda.gateway.protocol.model.JobErrorRequest;
import io.camunda.gateway.protocol.model.JobUpdateRequest;
import java.util.List;
import java.util.Optional;
import java.util.regex.Pattern;
import org.springframework.http.ProblemDetail;

public final class JobRequestValidator {

  private static final String WORKER_INSTANCE_ID = "workerInstanceId";
  private static final int WORKER_INSTANCE_ID_MAX_LENGTH = 64;
  private static final Pattern WORKER_INSTANCE_ID_PATTERN = Pattern.compile("^[A-Za-z0-9._:\\-]+$");

  public static Optional<ProblemDetail> validateJobActivationRequest(
      final JobActivationRequest activationRequest) {
    return validate(
        violations -> {
          if (activationRequest.getType() == null || activationRequest.getType().isBlank()) {
            violations.add(ERROR_MESSAGE_EMPTY_ATTRIBUTE.formatted("type"));
          }
          if (activationRequest.getTimeout() == null) {
            violations.add(ERROR_MESSAGE_EMPTY_ATTRIBUTE.formatted("timeout"));
          } else if (activationRequest.getTimeout() < 1) {
            violations.add(
                ERROR_MESSAGE_INVALID_ATTRIBUTE_VALUE.formatted(
                    "timeout", activationRequest.getTimeout(), "greater than 0"));
          }
          if (activationRequest.getMaxJobsToActivate() == null) {
            violations.add(ERROR_MESSAGE_EMPTY_ATTRIBUTE.formatted("maxJobsToActivate"));
          } else if (activationRequest.getMaxJobsToActivate() < 1) {
            violations.add(
                ERROR_MESSAGE_INVALID_ATTRIBUTE_VALUE.formatted(
                    "maxJobsToActivate", activationRequest.getTimeout(), "greater than 0"));
          }
          if (activationRequest.getWorkerInstanceId() != null) {
            validateWorkerInstanceId(activationRequest.getWorkerInstanceId(), violations);
          }
        });
  }

  public static Optional<ProblemDetail> validateJobActivationCancellationRequest(
      final JobActivationCancellationRequest cancellationRequest) {
    return validate(
        violations ->
            validateWorkerInstanceId(cancellationRequest.getWorkerInstanceId(), violations));
  }

  private static void validateWorkerInstanceId(
      final String workerInstanceId, final List<String> violations) {
    if (workerInstanceId == null || workerInstanceId.isEmpty()) {
      violations.add(ERROR_MESSAGE_EMPTY_ATTRIBUTE.formatted(WORKER_INSTANCE_ID));
    } else if (workerInstanceId.length() > WORKER_INSTANCE_ID_MAX_LENGTH) {
      violations.add(
          ERROR_MESSAGE_TOO_MANY_CHARACTERS.formatted(
              WORKER_INSTANCE_ID, WORKER_INSTANCE_ID_MAX_LENGTH));
    } else if (!WORKER_INSTANCE_ID_PATTERN.matcher(workerInstanceId).matches()) {
      violations.add(
          ERROR_MESSAGE_ILLEGAL_CHARACTER.formatted(
              WORKER_INSTANCE_ID, WORKER_INSTANCE_ID_PATTERN.pattern()));
    }
  }

  public static Optional<ProblemDetail> validateJobErrorRequest(
      final JobErrorRequest errorRequest) {
    return validate(
        violations -> {
          // errorCode can't be null or empty
          if (errorRequest.getErrorCode() == null || errorRequest.getErrorCode().isBlank()) {
            violations.add(ERROR_MESSAGE_EMPTY_ATTRIBUTE.formatted("errorCode"));
          }
        });
  }

  public static Optional<ProblemDetail> validateJobCompletionRequest(
      final JobCompletionRequest completionRequest) {
    return validate(
        violations -> {
          if (completionRequest == null) {
            return;
          }
          final String businessId = completionRequest.getBusinessId();
          if (businessId == null) {
            return;
          }
          if (businessId.isBlank()) {
            violations.add(ERROR_MESSAGE_EMPTY_ATTRIBUTE.formatted("businessId"));
          } else {
            validateBusinessId(businessId, violations);
          }
        });
  }

  public static Optional<ProblemDetail> validateJobUpdateRequest(
      final JobUpdateRequest updateRequest) {
    return validate(
        violations -> {
          final JobChangeset changeset = updateRequest.getChangeset();
          if (changeset == null
              || (changeset.getRetries() == null
                  && changeset.getTimeout() == null
                  && changeset.getPriority() == null)) {
            violations.add(
                ERROR_MESSAGE_AT_LEAST_ONE_FIELD.formatted(
                    List.of("retries", "timeout", "priority")));
          }
        });
  }

  public static Optional<ProblemDetail> validateJobBatchUpdateRequest(
      final JobBatchUpdateRequest request) {
    return validate(
        violations -> {
          final var filter = SearchQueryFilterMapper.toRequiredJobFilter(request.getFilter());
          filter.ifLeft(violations::addAll);

          final JobChangeset changeset = request.getChangeset();
          if (changeset == null) {
            violations.add(ERROR_MESSAGE_EMPTY_ATTRIBUTE.formatted("changeset"));
          } else if (changeset.getRetries() == null
              && changeset.getTimeout() == null
              && changeset.getPriority() == null) {
            violations.add(
                ERROR_MESSAGE_AT_LEAST_ONE_FIELD.formatted(
                    List.of("retries", "timeout", "priority")));
          }
        });
  }
}

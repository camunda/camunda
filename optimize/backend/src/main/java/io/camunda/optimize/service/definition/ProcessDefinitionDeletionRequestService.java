/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.optimize.service.definition;

import io.camunda.optimize.dto.optimize.ProcessDefinitionOptimizeDto;
import io.camunda.optimize.dto.optimize.query.job.EntityType;
import io.camunda.optimize.dto.optimize.query.job.JobRegistryEntryDto;
import io.camunda.optimize.dto.optimize.query.job.JobStatus;
import io.camunda.optimize.dto.optimize.query.job.JobType;
import io.camunda.optimize.rest.exceptions.BadRequestException;
import io.camunda.optimize.rest.exceptions.ForbiddenException;
import io.camunda.optimize.rest.exceptions.NotFoundException;
import io.camunda.optimize.service.db.reader.JobRegistryReader;
import io.camunda.optimize.service.db.reader.ProcessDefinitionReader;
import io.camunda.optimize.service.db.writer.JobRegistryWriter;
import io.camunda.optimize.service.exceptions.conflict.OptimizeConflictException;
import io.camunda.optimize.service.security.ReportAuthorizationService;
import io.camunda.optimize.service.security.util.definition.DataSourceDefinitionAuthorizationService;
import java.util.Optional;
import org.slf4j.Logger;
import org.springframework.stereotype.Component;

@Component
public class ProcessDefinitionDeletionRequestService {

  private static final Logger LOG =
      org.slf4j.LoggerFactory.getLogger(ProcessDefinitionDeletionRequestService.class);

  private static final String REST_API_IDENTIFIER_NAME = "processDefinitionKey";

  private final ProcessDefinitionReader processDefinitionReader;
  private final JobRegistryReader jobRegistryReader;
  private final JobRegistryWriter jobRegistryWriter;
  private final DataSourceDefinitionAuthorizationService definitionAuthorizationService;
  private final ReportAuthorizationService reportAuthorizationService;

  public ProcessDefinitionDeletionRequestService(
      final ProcessDefinitionReader processDefinitionReader,
      final JobRegistryReader jobRegistryReader,
      final JobRegistryWriter jobRegistryWriter,
      final DataSourceDefinitionAuthorizationService definitionAuthorizationService,
      final ReportAuthorizationService reportAuthorizationService) {
    this.processDefinitionReader = processDefinitionReader;
    this.jobRegistryReader = jobRegistryReader;
    this.jobRegistryWriter = jobRegistryWriter;
    this.definitionAuthorizationService = definitionAuthorizationService;
    this.reportAuthorizationService = reportAuthorizationService;
  }

  public void queueProcessDefinitionDeletion(
      final String processDefinitionId, final String requestedBy) {
    LOG.info(
        "Received request to delete Optimize data for process definition [{}] from client [{}].",
        processDefinitionId,
        requestedBy);

    validateIsNumeric(processDefinitionId);
    final ProcessDefinitionOptimizeDto definition = getDefinitionOrFail(processDefinitionId);
    validateApiClientAuthorizedToTenantOrFail(definition);
    validateNoBlockingJobExists(processDefinitionId);

    final JobRegistryEntryDto job =
        jobRegistryWriter.createJobEntry(
            JobType.DELETE, EntityType.PROCESS_DEFINITION, processDefinitionId, requestedBy);
    LOG.info(
        "Queued deletion job [{}] for process definition [{}] requested by client [{}].",
        job.getId(),
        processDefinitionId,
        requestedBy);
  }

  private void validateIsNumeric(final String processDefinitionId) {
    try {
      Long.parseLong(processDefinitionId);
    } catch (final NumberFormatException e) {
      throw new BadRequestException(
          String.format("%s [%s] must be numeric.", REST_API_IDENTIFIER_NAME, processDefinitionId));
    }
  }

  private ProcessDefinitionOptimizeDto getDefinitionOrFail(final String processDefinitionId) {
    return processDefinitionReader
        .getProcessDefinition(processDefinitionId, false)
        .orElseThrow(
            () ->
                new NotFoundException(
                    String.format(
                        "No process definition found for %s [%s].",
                        REST_API_IDENTIFIER_NAME, processDefinitionId)));
  }

  private void validateApiClientAuthorizedToTenantOrFail(
      final ProcessDefinitionOptimizeDto definition) {
    if (reportAuthorizationService.scopesApiClientsToTenants()
        && !definitionAuthorizationService.isAuthorizedToAccessDefinition(definition)) {
      throw new ForbiddenException(
          String.format(
              "Not authorized to the tenant of process definition with %s [%s].",
              REST_API_IDENTIFIER_NAME, definition.getId()));
    }
  }

  private void validateNoBlockingJobExists(final String processDefinitionId) {
    final Optional<JobRegistryEntryDto> existingEntry =
        jobRegistryReader.findLastByJobTypeAndEntityId(
            JobType.DELETE, EntityType.PROCESS_DEFINITION, processDefinitionId);
    final boolean deleteJobAlreadyExists =
        existingEntry.filter(entry -> entry.getStatus() == JobStatus.QUEUED).isPresent();
    if (deleteJobAlreadyExists) {
      throw new OptimizeConflictException(
          String.format(
              "A deletion job for %s [%s] already exists with status [%s].",
              REST_API_IDENTIFIER_NAME, processDefinitionId, existingEntry.get().getStatus()));
    }
  }
}

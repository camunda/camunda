/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.optimize.service.db.writer;

import io.camunda.optimize.dto.optimize.query.job.EntityType;
import io.camunda.optimize.dto.optimize.query.job.JobRegistryEntryDto;
import io.camunda.optimize.dto.optimize.query.job.JobStatus;
import io.camunda.optimize.dto.optimize.query.job.JobType;

public interface JobRegistryWriter {

  /**
   * @param requestedBy the API client that requested the job, or null when the requester is not
   *     tracked
   */
  JobRegistryEntryDto createJobEntry(
      JobType jobType, EntityType entityType, String entityId, String requestedBy);

  default JobRegistryEntryDto createJobEntry(
      final JobType jobType, final EntityType entityType, final String entityId) {
    return createJobEntry(jobType, entityType, entityId, null);
  }

  void updateJobStatus(String id, JobStatus status, String errorMessage);
}

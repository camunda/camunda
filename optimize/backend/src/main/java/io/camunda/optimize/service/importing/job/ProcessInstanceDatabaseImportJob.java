/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.optimize.service.importing.job;

import io.camunda.optimize.dto.optimize.ImportRequestDto;
import io.camunda.optimize.dto.optimize.ProcessInstanceDto;
import io.camunda.optimize.service.db.DatabaseClient;
import io.camunda.optimize.service.db.writer.ProcessInstanceWriter;
import io.camunda.optimize.service.importing.DatabaseImportJob;
import io.camunda.optimize.service.util.configuration.ConfigurationService;
import java.util.List;
import java.util.function.Consumer;

public class ProcessInstanceDatabaseImportJob extends DatabaseImportJob<ProcessInstanceDto> {

  private final ProcessInstanceWriter zeebeProcessInstanceWriter;
  private final ConfigurationService configurationService;
  private final String sourceExportIndex;
  private final Consumer<List<ProcessInstanceDto>> afterPersist;

  public ProcessInstanceDatabaseImportJob(
      final ProcessInstanceWriter zeebeProcessInstanceWriter,
      final ConfigurationService configurationService,
      final Runnable importCompleteCallback,
      final String sourceExportIndex,
      final DatabaseClient databaseClient,
      final String recordType,
      final int partitionId) {
    this(
        zeebeProcessInstanceWriter,
        configurationService,
        importCompleteCallback,
        sourceExportIndex,
        databaseClient,
        recordType,
        partitionId,
        processInstances -> {});
  }

  /**
   * @param afterPersist called with the process instances of the page once they are stored; it must
   *     handle its own errors, since an error would make the import store the page again
   */
  public ProcessInstanceDatabaseImportJob(
      final ProcessInstanceWriter zeebeProcessInstanceWriter,
      final ConfigurationService configurationService,
      final Runnable importCompleteCallback,
      final String sourceExportIndex,
      final DatabaseClient databaseClient,
      final String recordType,
      final int partitionId,
      final Consumer<List<ProcessInstanceDto>> afterPersist) {
    super(importCompleteCallback, databaseClient, recordType, partitionId);
    this.zeebeProcessInstanceWriter = zeebeProcessInstanceWriter;
    this.configurationService = configurationService;
    this.sourceExportIndex = sourceExportIndex;
    this.afterPersist = afterPersist;
  }

  @Override
  protected void persistEntities(final List<ProcessInstanceDto> processInstances) {
    final List<ImportRequestDto> importRequests =
        zeebeProcessInstanceWriter.generateProcessInstanceImports(
            processInstances, sourceExportIndex);
    databaseClient.executeImportRequestsAsBulk(
        "Zeebe process instances",
        importRequests,
        configurationService.getSkipDataAfterNestedDocLimitReached());
    afterPersist.accept(processInstances);
  }
}

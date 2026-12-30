/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.optimize.upgrade.steps.document;

import io.camunda.optimize.service.db.es.schema.index.RoleIndexES;
import io.camunda.optimize.service.security.migration.MiAccessMigration;
import io.camunda.optimize.upgrade.db.SchemaUpgradeClient;
import io.camunda.optimize.upgrade.exception.UpgradeRuntimeException;
import io.camunda.optimize.upgrade.steps.UpgradeStep;
import io.camunda.optimize.upgrade.steps.UpgradeStepType;
import java.util.function.Supplier;

/**
 * Migrates the access in Management Identity into the access store. It writes to every index of the
 * store but is logged under the role index, so the step log knows it as one step. A failure aborts
 * the upgrade before the step is logged, so the next run of the upgrade redoes it.
 */
public class MiAccessMigrationStep extends UpgradeStep {

  private final Supplier<MiAccessMigration> migration;

  public MiAccessMigrationStep(final Supplier<MiAccessMigration> migration) {
    super(new RoleIndexES());
    this.migration = migration;
  }

  @Override
  public UpgradeStepType getType() {
    return UpgradeStepType.DATA_INSERT;
  }

  @Override
  protected void performUpgradeStep(final SchemaUpgradeClient<?, ?, ?> schemaUpgradeClient) {
    try {
      migration.get().run();
    } catch (final RuntimeException e) {
      throw new UpgradeRuntimeException(e.getMessage(), e);
    }
  }
}

/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.migration.es9.command;

import io.camunda.migration.es9.MigratorSettings;
import io.camunda.migration.es9.classify.IndexClassifier;
import io.camunda.migration.es9.es.ClusterInspector;
import io.camunda.migration.es9.es.ElasticsearchClientFactory;
import io.camunda.migration.es9.es.Fence;
import io.camunda.migration.es9.es.IlmControl;
import io.camunda.migration.es9.es.IndexDeleter;
import io.camunda.migration.es9.es.IndexOperations;
import io.camunda.migration.es9.es.Retrier;
import io.camunda.migration.es9.es.StateStore;
import io.camunda.migration.es9.es.SystemFeatureMigrator;
import io.camunda.migration.es9.migrate.IndexCopier;
import io.camunda.migration.es9.migrate.MigrateExecutor;
import io.camunda.migration.es9.migrate.Quiescence;
import io.camunda.migration.es9.model.Group;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.env.StandardEnvironment;
import picocli.CommandLine.Command;
import picocli.CommandLine.Option;

@Command(
    mixinStandardHelpOptions = true,
    name = "migrate",
    description = "Rewrites the pre-8 indices of one group.")
public final class MigrateCommand implements Mode {

  private static final Logger LOG = LoggerFactory.getLogger(MigrateCommand.class);

  @Option(
      names = "--group",
      required = true,
      description = "Index group to migrate: oc or optimize",
      converter = GroupConverter.class)
  private Group group;

  @Override
  public ModeResult run() throws Exception {
    LOG.info("migrate --group={}", group.id());
    final var environment = new StandardEnvironment();
    final var settings = new MigratorSettings(environment);
    try (final var client = ElasticsearchClientFactory.create(environment)) {
      final var retrier = new Retrier();
      final var inspector = new ClusterInspector(client, retrier);
      final var stateStore = new StateStore(client, retrier);
      stateStore.acquire(settings.jobUid());
      final var fence = new Fence(stateStore, settings.jobUid());
      final var deleter = new IndexDeleter(client, retrier, fence);
      return new MigrateExecutor(
              inspector,
              deleter,
              new IndexClassifier(),
              new IndexCopier(
                  new IndexOperations(client, retrier, settings), inspector, deleter, fence),
              fence,
              new Quiescence(inspector, settings),
              new IlmControl(client, retrier, settings),
              new SystemFeatureMigrator(client, retrier, settings))
          .run(group);
    }
  }
}

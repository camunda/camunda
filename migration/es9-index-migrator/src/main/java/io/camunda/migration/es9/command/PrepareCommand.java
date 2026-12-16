/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.migration.es9.command;

import io.camunda.migration.es9.classify.IndexClassifier;
import io.camunda.migration.es9.classify.PreflightChecks;
import io.camunda.migration.es9.es.ClusterInspector;
import io.camunda.migration.es9.es.ElasticsearchClientFactory;
import io.camunda.migration.es9.es.Retrier;
import io.camunda.migration.es9.es.StateStore;
import io.camunda.migration.es9.prepare.PrepareExecutor;
import java.nio.file.Path;
import org.jspecify.annotations.NullMarked;
import org.springframework.core.env.StandardEnvironment;
import picocli.CommandLine.Command;
import picocli.CommandLine.Option;

@Command(
    mixinStandardHelpOptions = true,
    name = "prepare",
    description = "Detects what has to be migrated; changes no data.")
@NullMarked
public final class PrepareCommand implements Mode {

  /** Shards that must be free below the cluster limit when there is work to do. */
  static final String REQUIRED_FREE_SHARDS_VARIABLE = "ES9_MIGRATION_REQUIRED_FREE_SHARDS";

  @Option(
      names = "--termination-log",
      description = "Where the termination message is written (default: ${DEFAULT-VALUE})")
  private Path terminationLog = Path.of("/dev/termination-log");

  @Override
  public ModeResult run() throws Exception {
    final var environment = new StandardEnvironment();
    final int requiredFreeShards =
        environment.getProperty(
            REQUIRED_FREE_SHARDS_VARIABLE,
            Integer.class,
            PreflightChecks.DEFAULT_REQUIRED_FREE_SHARDS);
    try (final var client = ElasticsearchClientFactory.create(environment)) {
      final var retrier = new Retrier();
      return new PrepareExecutor(
              new ClusterInspector(client, retrier),
              new StateStore(client, retrier),
              new IndexClassifier(),
              requiredFreeShards)
          .run(terminationLog);
    }
  }
}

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

  @Option(
      names = "--termination-log",
      description = "Where the termination message is written (default: ${DEFAULT-VALUE})")
  private Path terminationLog = Path.of("/dev/termination-log");

  @Override
  public ModeResult run() throws Exception {
    final var environment = new StandardEnvironment();
    final var settings = new MigratorSettings(environment);
    try (final var client = ElasticsearchClientFactory.create(environment)) {
      final var retrier = new Retrier();
      return new PrepareExecutor(
              new ClusterInspector(client, retrier),
              new StateStore(client, retrier),
              new IndexClassifier(),
              settings.requiredFreeShards())
          .run(terminationLog);
    }
  }
}

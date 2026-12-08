/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.migration.es9.prepare;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

final class PrepareExecutorTest {

  @ParameterizedTest
  @CsvSource({
    "ilm-history-5,true",
    "ilm-history-5-000001,true",
    ".logs-deprecation.elasticsearch-default,true",
    "ilm-history-7,false",
    "logs-app,false"
  })
  void shouldTellWhichStreamsMigrateDeletes(final String stream, final boolean deleted) {
    assertThat(PrepareExecutor.migrateDeletes(stream)).isEqualTo(deleted);
  }
}

/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.migration.es9.es;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import co.elastic.clients.elasticsearch._types.ShardStatistics;
import java.io.IOException;
import org.junit.jupiter.api.Test;

final class ClusterInspectorTest {

  @Test
  void shouldAcceptAnAnswerFromEveryShard() {
    // given
    final var shards = ShardStatistics.of(s -> s.total(3).successful(3).failed(0));

    // when / then
    assertThatCode(() -> ClusterInspector.requireNoFailedShards(shards, "index"))
        .doesNotThrowAnyException();
  }

  @Test
  void shouldFailWhenAShardDidNotAnswer() {
    // given: HTTP 200 with a failed shard counts too few documents
    final var shards = ShardStatistics.of(s -> s.total(3).successful(2).failed(1));

    // when / then
    assertThatThrownBy(() -> ClusterInspector.requireNoFailedShards(shards, "index"))
        .isInstanceOf(IOException.class)
        .hasMessage("1 of 3 shards of index failed to answer");
  }
}

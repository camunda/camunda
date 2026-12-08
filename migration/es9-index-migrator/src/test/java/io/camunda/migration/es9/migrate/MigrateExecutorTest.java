/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.migration.es9.migrate;

import static org.assertj.core.api.Assertions.assertThat;

import io.camunda.migration.es9.classify.IndexClassifier.Action;
import io.camunda.migration.es9.classify.IndexClassifier.Classification;
import io.camunda.migration.es9.model.Group;
import io.camunda.migration.es9.model.IndexInfo;
import java.util.List;
import org.junit.jupiter.api.Test;

final class MigrateExecutorTest {

  @Test
  void shouldCopySmallestIndicesOfTheGroupFirst() {
    // given
    final var classified =
        List.of(
            classification("big", 1000, Action.COPY, Group.OC),
            classification("small", 1, Action.COPY, Group.OC),
            classification("tie-b", 10, Action.COPY, Group.OC),
            classification("tie-a", 10, Action.COPY, Group.OC),
            classification("other-group", 0, Action.COPY, Group.OPTIMIZE),
            classification("deleted", 0, Action.DELETE, Group.OC));

    // when
    final var order = MigrateExecutor.copyOrder(Group.OC, classified);

    // then
    assertThat(order).containsExactly("small", "tie-a", "tie-b", "big");
  }

  private static Classification classification(
      final String name, final long size, final Action action, final Group group) {
    return new Classification(
        new IndexInfo(name, false, false, false, 1, size, false), action, group);
  }
}

/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.state.distribution;

import static org.assertj.core.api.Assertions.assertThat;

import io.camunda.zeebe.protocol.record.ValueType;
import io.camunda.zeebe.protocol.record.intent.DeploymentIntent;
import org.junit.jupiter.api.Test;

final class DistributionReferenceTest {

  /**
   * The id is persisted as a RocksDB key, see {@link DistributionReference#toId()}. If this test
   * fails, the change breaks deferrals and references stored by earlier versions: revert it or add
   * a state migration.
   */
  @Test
  void shouldNotChangeThePersistedIdFormatAsThatIsABreakingChange() {
    // given
    final var reference =
        DistributionReference.of(ValueType.DEPLOYMENT, DeploymentIntent.CREATE, 123L);

    // when
    final var id = reference.toId();

    // then value type number : intent number : reference key
    assertThat(id).isEqualTo("4:0:123");
  }
}

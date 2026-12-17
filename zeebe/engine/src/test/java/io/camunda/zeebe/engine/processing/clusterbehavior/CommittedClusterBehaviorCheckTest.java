/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.processing.clusterbehavior;

import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.camunda.zeebe.clusterbehavior.ClusterBehavior;
import io.camunda.zeebe.stream.api.IncompatibleStateException;
import io.camunda.zeebe.util.SemanticVersion;
import org.jspecify.annotations.NullMarked;
import org.junit.jupiter.api.Test;

@NullMarked
final class CommittedClusterBehaviorCheckTest {

  @Test
  void shouldListTheUnknownOrdinalsOfACompactSetUpToTheHighestOrdinal() {
    // given
    final var version = new SemanticVersion(8, 11, 0, null, null);
    final var supported = ClusterBehavior.ofOrdinals(version, 0, 1, 2, 5);
    final var check = new CommittedClusterBehaviorCheck(1, supported, true);
    // ordinals 0 to 2147483645 are implied, and the one word holds 2147483647 but not 2147483646
    final var committed =
        new ClusterBehavior(2147483646, new long[] {0xbfffffffffffffffL}, version);

    // when - then
    assertThatThrownBy(() -> check.check(committed))
        .isInstanceOf(IncompatibleStateException.class)
        .hasMessage(
            "Partition 1 cannot replay committed cluster behavior: committed behavior version"
                + " 8.11.0, binary version 8.11.0; unknown capabilities"
                + " [3-4, 6-2147483645, 2147483647]. Upgrade to a compatible broker, version"
                + " 8.11.1 or newer.");
  }
}

/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.state.appliers;

import static org.assertj.core.api.Assertions.assertThat;

import io.camunda.zeebe.clusterbehavior.ClusterBehavior;
import io.camunda.zeebe.clusterbehavior.encoding.ClusterBehaviorValue;
import io.camunda.zeebe.engine.state.mutable.MutableClusterBehaviorState;
import io.camunda.zeebe.engine.state.mutable.MutableProcessingState;
import io.camunda.zeebe.engine.util.ProcessingStateExtension;
import io.camunda.zeebe.protocol.impl.record.value.clusterbehavior.ClusterBehaviorRecord;
import io.camunda.zeebe.test.util.MsgPackUtil;
import io.camunda.zeebe.util.SemanticVersion;
import io.camunda.zeebe.util.buffer.BufferUtil;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

@ExtendWith(ProcessingStateExtension.class)
final class ClusterBehaviorCommittedApplierTest {

  private static final SemanticVersion V_8_11 = new SemanticVersion(8, 11, 0, null, null);
  private static final SemanticVersion V_8_12 = new SemanticVersion(8, 12, 0, null, null);

  /** Injected by {@link ProcessingStateExtension} */
  private MutableProcessingState processingState;

  private MutableClusterBehaviorState clusterBehaviorState;
  private ClusterBehaviorCommittedApplier applier;

  @BeforeEach
  void setup() {
    clusterBehaviorState = processingState.getClusterBehaviorState();
    applier = new ClusterBehaviorCommittedApplier(clusterBehaviorState);
  }

  @Test
  void shouldStoreTheClusterBehaviorOfTheEvent() {
    // given
    final var committed = ClusterBehavior.ofOrdinals(V_8_11, 0, 1, 2);

    // when
    applier.applyState(1L, new ClusterBehaviorRecord().setClusterBehavior(committed));

    // then
    final var stored = clusterBehaviorState.getCurrentClusterBehavior().toClusterBehavior();
    assertThat(stored).isEqualTo(committed);
  }

  @Test
  void shouldReplaceTheStoredClusterBehaviorWithoutComparingIt() {
    // given a stored behavior that the event neither contains nor is greater than
    clusterBehaviorState.setCurrentClusterBehavior(
        ClusterBehaviorValue.fromClusterBehavior(ClusterBehavior.ofOrdinals(V_8_12, 0, 1, 2, 3)));
    final var committed = ClusterBehavior.ofOrdinals(V_8_11, 0, 1, 5);

    // when
    applier.applyState(1L, new ClusterBehaviorRecord().setClusterBehavior(committed));

    // then
    final var stored = clusterBehaviorState.getCurrentClusterBehavior().toClusterBehavior();
    assertThat(stored).isEqualTo(committed);
  }

  @Test
  void shouldKeepWhatANewerBinaryWrote() {
    // given an event as a newer binary writes it: ordinal 200, above the catalog of this binary, a
    // higher behavior version and a property that this binary does not know. The bitmask is stored
    // in 64-bit words from the word of the first unsupported ordinal (4), here word 0:
    final long word0 = 0b1111L; // ordinals 0-3 enabled, the bits below the first unsupported one
    final long word1 = 0L; // ordinals 64-127
    final long word2 = 0L; // ordinals 128-191
    final long word3 = 0b1_0000_0000L; // bit 8 of ordinals 192-255: ordinal 200
    final var clusterBehavior =
        """
        {
          "firstUnsupportedCapability": 4,
          "capabilityBitmask": [%d, %d, %d, %d],
          "behaviorVersion": "8.12.0",
          "futureProperty": 7
        }"""
            .formatted(word0, word1, word2, word3);
    final var event = new ClusterBehaviorRecord();
    event.wrap(MsgPackUtil.asMsgPack("{\"clusterBehavior\": %s}".formatted(clusterBehavior)));

    // when
    applier.applyState(1L, event);

    // then
    final var stored = clusterBehaviorState.getCurrentClusterBehavior();
    assertThat(stored.toClusterBehavior())
        .isEqualTo(ClusterBehavior.ofOrdinals(V_8_12, 0, 1, 2, 3, 200));
    MsgPackUtil.assertEquality(BufferUtil.createCopy(stored), clusterBehavior);
  }
}

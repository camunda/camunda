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
import io.camunda.zeebe.protocol.record.intent.ClusterBehaviorIntent;
import io.camunda.zeebe.util.SemanticVersion;
import java.nio.charset.StandardCharsets;
import org.agrona.concurrent.UnsafeBuffer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

@ExtendWith(ProcessingStateExtension.class)
final class ClusterBehaviorCommittedApplierTest {

  private static final SemanticVersion V_8_11 = new SemanticVersion(8, 11, 0, null, null);
  private static final SemanticVersion V_8_12 = new SemanticVersion(8, 12, 0, null, null);

  /** Injected by {@link ProcessingStateExtension} */
  private MutableProcessingState processingState;

  private MutableClusterBehaviorState state;
  private EventAppliers eventAppliers;

  @BeforeEach
  void setUp() {
    state = processingState.getClusterBehaviorState();
    eventAppliers = new EventAppliers().registerEventAppliers(processingState);
  }

  @Test
  void shouldStoreTheClusterBehaviorOfTheEvent() {
    // given
    final var committed = ClusterBehavior.ofOrdinals(V_8_11, 0, 1, 2);

    // when
    replay(record(committed));

    // then
    final var stored = state.getClusterBehavior().toClusterBehavior();
    assertThat(stored).isEqualTo(committed);
    assertThat(stored.behaviorVersion()).isEqualTo(V_8_11);
  }

  @Test
  void shouldStoreTheEventAsIsWithoutComparingIt() {
    // given a stored behavior that the event neither contains nor is greater than
    replay(record(ClusterBehavior.ofOrdinals(V_8_12, 0, 1, 2, 3)));
    final var committed = ClusterBehavior.ofOrdinals(V_8_11, 0, 1, 5);

    // when
    replay(record(committed));

    // then
    final var stored = state.getClusterBehavior().toClusterBehavior();
    assertThat(stored).isEqualTo(committed);
    assertThat(stored.behaviorVersion()).isEqualTo(V_8_11);
  }

  @Test
  void shouldKeepCapabilitiesAndVersionOfANewerBinary() {
    // given an event as a newer binary writes it: ordinals above the catalog of this binary, a
    // higher behavior version and a property that this binary does not know
    final var newer = ClusterBehavior.ofOrdinals(V_8_12, 0, 1, 2, 3, 200, 1000);
    final var bytes = withAdditionalProperty(newer);

    // when
    replay(recordFromBytes(bytes));

    // then
    final var stored = state.getClusterBehavior();
    assertThat(stored.toClusterBehavior()).isEqualTo(newer);
    assertThat(stored.toClusterBehavior().behaviorVersion()).isEqualTo(V_8_12);
    assertThat(toBytes(stored)).isEqualTo(bytes);
  }

  @Test
  void shouldChangeNothingWhenTheSameEventIsReplayedTwice() {
    // given
    final var bytes = withAdditionalProperty(ClusterBehavior.ofOrdinals(V_8_12, 0, 1, 70));
    replay(recordFromBytes(bytes));
    final var afterFirst = toBytes(state.getClusterBehavior());

    // when
    replay(recordFromBytes(bytes));

    // then
    assertThat(toBytes(state.getClusterBehavior())).isEqualTo(afterFirst).isEqualTo(bytes);
  }

  @Test
  void shouldRegisterTheApplierAsVersionOne() {
    // when
    final var committed = ClusterBehavior.ofOrdinals(V_8_11, 0, 1);
    eventAppliers.applyState(1L, ClusterBehaviorIntent.COMMITTED, record(committed), 1);

    // then
    assertThat(state.getClusterBehavior().toClusterBehavior()).isEqualTo(committed);
  }

  private void replay(final ClusterBehaviorRecord record) {
    eventAppliers.applyState(1L, ClusterBehaviorIntent.COMMITTED, record, 1);
  }

  private static ClusterBehaviorRecord record(final ClusterBehavior clusterBehavior) {
    return new ClusterBehaviorRecord().setClusterBehavior(clusterBehavior);
  }

  private static ClusterBehaviorRecord recordFromBytes(final byte[] clusterBehaviorBytes) {
    final var value = new ClusterBehaviorValue();
    value.wrap(new UnsafeBuffer(clusterBehaviorBytes), 0, clusterBehaviorBytes.length);
    final var record = new ClusterBehaviorRecord();
    // copies the bytes, including the properties that this binary does not know
    record.getClusterBehavior().copyFrom(value);
    return record;
  }

  private static byte[] toBytes(final ClusterBehaviorValue value) {
    final var bytes = new byte[value.getLength()];
    value.write(new UnsafeBuffer(bytes), 0);
    return bytes;
  }

  /** The bytes of the cluster behavior with one more property: "futureProperty" = 7. */
  private static byte[] withAdditionalProperty(final ClusterBehavior clusterBehavior) {
    final var known = toBytes(ClusterBehaviorValue.fromClusterBehavior(clusterBehavior));
    final var key = "futureProperty".getBytes(StandardCharsets.UTF_8);
    final var bytes = new byte[known.length + 1 + key.length + 1];
    System.arraycopy(known, 0, bytes, 0, known.length);
    // the three known properties make a fixmap of 3: it becomes a fixmap of 4
    bytes[0] = (byte) 0x84;
    bytes[known.length] = (byte) (0xa0 | key.length);
    System.arraycopy(key, 0, bytes, known.length + 1, key.length);
    bytes[bytes.length - 1] = 7;
    return bytes;
  }
}

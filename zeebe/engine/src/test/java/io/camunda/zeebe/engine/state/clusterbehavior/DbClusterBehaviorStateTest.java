/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.state.clusterbehavior;

import static org.assertj.core.api.Assertions.assertThat;

import io.camunda.zeebe.clusterbehavior.ClusterBehavior;
import io.camunda.zeebe.clusterbehavior.encoding.ClusterBehaviorValue;
import io.camunda.zeebe.db.ZeebeDb;
import io.camunda.zeebe.engine.state.DefaultZeebeDbFactory;
import io.camunda.zeebe.engine.state.mutable.MutableClusterBehaviorState;
import io.camunda.zeebe.engine.state.mutable.MutableProcessingState;
import io.camunda.zeebe.engine.util.ProcessingStateExtension;
import io.camunda.zeebe.protocol.ZbColumnFamilies;
import io.camunda.zeebe.util.SemanticVersion;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import org.agrona.concurrent.UnsafeBuffer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;

@ExtendWith(ProcessingStateExtension.class)
final class DbClusterBehaviorStateTest {

  private static final SemanticVersion V_8_11 = new SemanticVersion(8, 11, 0, null, null);
  private static final SemanticVersion V_8_12 = new SemanticVersion(8, 12, 0, null, null);

  private ZeebeDb<ZbColumnFamilies> zeebeDb;
  private MutableProcessingState processingState;
  private MutableClusterBehaviorState state;

  @BeforeEach
  void setUp() {
    state = processingState.getClusterBehaviorState();
  }

  @Test
  void shouldReadAnAbsentEntryAsNoCapabilityActive() {
    // when
    final var clusterBehavior = state.getCurrentClusterBehavior().toClusterBehavior();

    // then
    assertThat(clusterBehavior).isEqualTo(ClusterBehavior.empty());
    assertThat(clusterBehavior.behaviorVersion()).isEqualTo(ClusterBehavior.UNKNOWN_VERSION);
  }

  @Test
  void shouldStoreAndReadTheClusterBehavior() {
    // given
    final var committed = ClusterBehavior.ofOrdinals(V_8_11, 0, 3, 70);

    // when
    state.setCurrentClusterBehavior(ClusterBehaviorValue.fromClusterBehavior(committed));

    // then
    final var read = state.getCurrentClusterBehavior().toClusterBehavior();
    assertThat(read).isEqualTo(committed);
    assertThat(read.behaviorVersion()).isEqualTo(V_8_11);
  }

  @Test
  void shouldReplaceTheStoredEntryAsIs() {
    // given
    state.setCurrentClusterBehavior(
        ClusterBehaviorValue.fromClusterBehavior(ClusterBehavior.ofOrdinals(V_8_12, 0, 1, 2)));

    // when a value that is not a superset is applied: the state does not compare
    final var applied = ClusterBehavior.ofOrdinals(V_8_11, 0, 5);
    state.setCurrentClusterBehavior(ClusterBehaviorValue.fromClusterBehavior(applied));

    // then
    final var read = state.getCurrentClusterBehavior().toClusterBehavior();
    assertThat(read).isEqualTo(applied);
    assertThat(read.behaviorVersion()).isEqualTo(V_8_11);
  }

  @Test
  void shouldKeepCapabilitiesOfANewerBinary() {
    // given a capability that the catalog of this binary does not list
    final var committed = ClusterBehavior.ofOrdinals(V_8_12, 0, 1_000);

    // when
    state.setCurrentClusterBehavior(ClusterBehaviorValue.fromClusterBehavior(committed));

    // then
    assertThat(state.getCurrentClusterBehavior().toClusterBehavior()).isEqualTo(committed);
  }

  @Test
  void shouldKeepPropertiesThatThisBinaryDoesNotKnow() {
    // given a value with an additional property, as a newer binary writes it
    final var withExtra = withAdditionalProperty(ClusterBehavior.ofOrdinals(V_8_12, 0, 2));
    final var source = new ClusterBehaviorValue();
    source.wrap(new UnsafeBuffer(withExtra), 0, withExtra.length);

    // when
    state.setCurrentClusterBehavior(source);

    // then the stored bytes are those of the value, including the additional property
    assertThat(toBytes(state.getCurrentClusterBehavior())).isEqualTo(withExtra);
  }

  @Test
  void shouldHandOutAValueThatSurvivesLaterWrites() {
    // given
    state.setCurrentClusterBehavior(
        ClusterBehaviorValue.fromClusterBehavior(ClusterBehavior.ofOrdinals(V_8_11, 0)));
    final var read = state.getCurrentClusterBehavior();

    // when
    state.setCurrentClusterBehavior(
        ClusterBehaviorValue.fromClusterBehavior(ClusterBehavior.ofOrdinals(V_8_12, 0, 1)));

    // then
    assertThat(read.toClusterBehavior()).isEqualTo(ClusterBehavior.ofOrdinals(V_8_11, 0));
  }

  @Test
  void shouldReadTheClusterBehaviorFromASnapshot(final @TempDir Path tempDir) throws Exception {
    // given
    final var committed = ClusterBehavior.ofOrdinals(V_8_11, 0, 3, 70);
    final var withExtra = withAdditionalProperty(committed);
    final var source = new ClusterBehaviorValue();
    source.wrap(new UnsafeBuffer(withExtra), 0, withExtra.length);
    state.setCurrentClusterBehavior(source);
    final var snapshotDir = tempDir.resolve("snapshot").toFile();
    zeebeDb.createSnapshot(snapshotDir);

    // when
    try (final var recovered = DefaultZeebeDbFactory.defaultFactory().createDb(snapshotDir)) {
      final var recoveredState = new DbClusterBehaviorState(recovered, recovered.createContext());

      // then
      assertThat(toBytes(recoveredState.getCurrentClusterBehavior())).isEqualTo(withExtra);
      assertThat(recoveredState.getCurrentClusterBehavior().toClusterBehavior())
          .isEqualTo(committed);
    }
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

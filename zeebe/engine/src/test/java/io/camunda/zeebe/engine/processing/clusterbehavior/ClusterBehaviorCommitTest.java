/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.processing.clusterbehavior;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;

import io.camunda.zeebe.clusterbehavior.ClusterBehavior;
import io.camunda.zeebe.clusterbehavior.encoding.ClusterBehaviorValue;
import io.camunda.zeebe.engine.util.EngineRule;
import io.camunda.zeebe.engine.util.RecordToWrite;
import io.camunda.zeebe.protocol.ZbColumnFamilies;
import io.camunda.zeebe.protocol.impl.record.value.clusterbehavior.ClusterBehaviorRecord;
import io.camunda.zeebe.protocol.record.RecordType;
import io.camunda.zeebe.protocol.record.intent.ClusterBehaviorIntent;
import io.camunda.zeebe.test.util.record.RecordingExporter;
import io.camunda.zeebe.test.util.record.RecordingExporterTestWatcher;
import io.camunda.zeebe.util.SemanticVersion;
import org.junit.Rule;
import org.junit.Test;

public final class ClusterBehaviorCommitTest {

  private static final SemanticVersion V_8_12 = new SemanticVersion(8, 12, 0, null, null);

  @Rule public final EngineRule engine = EngineRule.singlePartition();

  @Rule
  public final RecordingExporterTestWatcher recordingExporterTestWatcher =
      new RecordingExporterTestWatcher();

  @Test
  public void shouldWriteCommittedWithTheSameClusterBehavior() {
    // given a cluster behavior with ordinals above the catalog of this binary
    final var clusterBehavior = ClusterBehavior.ofOrdinals(V_8_12, 0, 1, 2, 3, 200);

    // when
    commit(clusterBehavior);

    // then
    final var committed =
        RecordingExporter.clusterBehaviorRecords(ClusterBehaviorIntent.COMMITTED).getFirst();
    assertThat(committed.getRecordType()).isEqualTo(RecordType.EVENT);
    assertThat(committed.getValue().getClusterBehavior().getCapabilityBitmask())
        .isEqualTo(
            ClusterBehaviorValue.fromClusterBehavior(clusterBehavior).getCapabilityBitmask());
    assertThat(committed.getValue().getClusterBehavior().getFirstUnsupportedCapability())
        .isEqualTo(clusterBehavior.firstUnsupportedCapability());
    assertThat(committed.getValue().getClusterBehavior().getBehaviorVersion()).isEqualTo("8.12.0");
  }

  @Test
  public void shouldNotRejectACommitThatDoesNotGrowTheSet() {
    // given
    commit(ClusterBehavior.ofOrdinals(V_8_12, 0, 1, 2, 3));

    // when a smaller set is committed: whether to commit is decided before the command
    commit(ClusterBehavior.ofOrdinals(V_8_12, 0, 1));

    // then both commands are followed by an event, none is rejected
    assertThat(RecordingExporter.clusterBehaviorRecords().limit(4))
        .extracting(r -> r.getRecordType(), r -> r.getIntent())
        .containsExactly(
            tuple(RecordType.COMMAND, ClusterBehaviorIntent.COMMIT),
            tuple(RecordType.EVENT, ClusterBehaviorIntent.COMMITTED),
            tuple(RecordType.COMMAND, ClusterBehaviorIntent.COMMIT),
            tuple(RecordType.EVENT, ClusterBehaviorIntent.COMMITTED));
  }

  @Test
  public void shouldHaveTheSameStateAfterReplay() {
    // given
    commit(ClusterBehavior.ofOrdinals(V_8_12, 0, 1, 2, 70));
    RecordingExporter.clusterBehaviorRecords(ClusterBehaviorIntent.COMMITTED).getFirst();
    final var before = engine.collectState().get(ZbColumnFamilies.COMMITTED_CLUSTER_BEHAVIOR);
    assertThat(before).hasSize(1);

    // when the engine rebuilds its state from the log
    engine.stop();
    engine.start();

    // then
    assertThat(engine.collectState().get(ZbColumnFamilies.COMMITTED_CLUSTER_BEHAVIOR))
        .isEqualTo(before);
  }

  private void commit(final ClusterBehavior clusterBehavior) {
    final var record = new ClusterBehaviorRecord().setClusterBehavior(clusterBehavior);
    engine.writeRecords(
        RecordToWrite.commandWithoutClaims().clusterBehavior(ClusterBehaviorIntent.COMMIT, record));
  }
}

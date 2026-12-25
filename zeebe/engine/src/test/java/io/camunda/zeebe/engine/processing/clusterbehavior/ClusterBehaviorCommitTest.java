/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.processing.clusterbehavior;

import static org.assertj.core.api.Assertions.assertThat;

import io.camunda.zeebe.clusterbehavior.ClusterBehavior;
import io.camunda.zeebe.clusterbehavior.encoding.ClusterBehaviorValue;
import io.camunda.zeebe.engine.util.EngineRule;
import io.camunda.zeebe.protocol.record.RecordType;
import io.camunda.zeebe.protocol.record.intent.ClusterBehaviorIntent;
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
    final var expected = ClusterBehavior.ofOrdinals(V_8_12, 0, 1, 2, 3, 200);

    // when
    final var committed = engine.clusterBehavior().withClusterBehavior(expected).commit();

    // then
    assertThat(committed.getRecordType()).isEqualTo(RecordType.EVENT);
    assertThat(committed.getIntent()).isEqualTo(ClusterBehaviorIntent.COMMITTED);
    final var value = (ClusterBehaviorValue) committed.getValue().getClusterBehavior();
    assertThat(value.toClusterBehavior()).isEqualTo(expected);
  }
}

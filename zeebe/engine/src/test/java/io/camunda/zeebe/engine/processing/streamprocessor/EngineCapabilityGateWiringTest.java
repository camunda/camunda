/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.processing.streamprocessor;

import static io.camunda.zeebe.test.util.TestUtil.waitUntil;
import static org.assertj.core.api.Assertions.assertThat;

import io.camunda.zeebe.clusterbehavior.ClusterBehavior;
import io.camunda.zeebe.engine.util.StreamProcessorRule;
import io.camunda.zeebe.protocol.impl.record.value.clusterbehavior.ClusterBehaviorRecord;
import io.camunda.zeebe.protocol.record.ValueType;
import io.camunda.zeebe.protocol.record.intent.ClusterBehaviorIntent;
import io.camunda.zeebe.stream.api.records.TypedRecord;
import io.camunda.zeebe.util.SemanticVersion;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.Rule;
import org.junit.Test;

/**
 * The engine as it is built for production: it gets no gate from the test. The processor commits
 * the cluster behavior of each command, as the real one does, and records what the gate answered
 * before it did.
 */
public final class EngineCapabilityGateWiringTest {

  private static final int PARTITION_ID = 1;
  private static final int CAPABILITY = 3;
  private static final SemanticVersion V_8_11 = new SemanticVersion(8, 11, 0, null, null);

  @Rule public final StreamProcessorRule rule = new StreamProcessorRule(PARTITION_ID);

  /** What the gate answers: 8.11 enables every capability. */
  private final List<Boolean> answers = new CopyOnWriteArrayList<>();

  /** What the partition state answers: the commits that the partition applied. */
  private final List<Boolean> stateAnswers = new CopyOnWriteArrayList<>();

  @Test
  public void shouldEnableACapabilityWhileTheStateCommittedNothingIn811() {
    // given
    startProcessor();

    // when
    rule.writeCommand(
        ClusterBehaviorIntent.COMMIT,
        new ClusterBehaviorRecord().setClusterBehavior(ClusterBehavior.ofOrdinals(V_8_11, 0)));

    // then a partition without a commit has no capability committed, and 8.11 still enables it
    waitUntil(() -> answers.size() == 1);
    assertThat(answers).as(EngineCapabilityGateTest.REMOVE_IN_8_12).containsExactly(true);
    assertThat(stateAnswers).containsExactly(false);
  }

  @Test
  public void shouldSeeACommitThatIsAppliedAfterTheGateWasCreated() {
    // given
    startProcessor();

    // when the second command is processed after the first commit was applied
    rule.writeCommand(
        ClusterBehaviorIntent.COMMIT,
        new ClusterBehaviorRecord()
            .setClusterBehavior(ClusterBehavior.ofOrdinals(V_8_11, 0, CAPABILITY)));
    rule.writeCommand(
        ClusterBehaviorIntent.COMMIT,
        new ClusterBehaviorRecord()
            .setClusterBehavior(ClusterBehavior.ofOrdinals(V_8_11, 0, CAPABILITY)));

    // then
    waitUntil(() -> answers.size() == 2);
    assertThat(answers).as(EngineCapabilityGateTest.REMOVE_IN_8_12).containsExactly(true, true);
    assertThat(stateAnswers).containsExactly(false, true);
  }

  @Test
  public void shouldSeeACommitAfterRecoveryFromASnapshot() {
    // given a snapshot that contains the commit
    startProcessor();
    rule.writeCommand(
        ClusterBehaviorIntent.COMMIT,
        new ClusterBehaviorRecord()
            .setClusterBehavior(ClusterBehavior.ofOrdinals(V_8_11, 0, CAPABILITY)));
    waitUntil(() -> answers.size() == 1);
    rule.snapshot();
    rule.closeStreamProcessor(PARTITION_ID);

    // when
    startProcessor();
    rule.writeCommand(
        ClusterBehaviorIntent.COMMIT,
        new ClusterBehaviorRecord()
            .setClusterBehavior(ClusterBehavior.ofOrdinals(V_8_11, 0, CAPABILITY)));

    // then
    waitUntil(() -> answers.size() == 2);
    assertThat(answers).as(EngineCapabilityGateTest.REMOVE_IN_8_12).containsExactly(true, true);
    assertThat(stateAnswers).containsExactly(false, true);
  }

  @Test
  public void shouldSeeACommitAfterReplayOfTheLog() {
    // given a snapshot from before the commit: the commit comes back by replay of the log
    startProcessor();
    rule.snapshot();
    rule.writeCommand(
        ClusterBehaviorIntent.COMMIT,
        new ClusterBehaviorRecord()
            .setClusterBehavior(ClusterBehavior.ofOrdinals(V_8_11, 0, CAPABILITY)));
    waitUntil(() -> answers.size() == 1);
    rule.closeStreamProcessor(PARTITION_ID);

    // when
    startProcessor();
    rule.writeCommand(
        ClusterBehaviorIntent.COMMIT,
        new ClusterBehaviorRecord()
            .setClusterBehavior(ClusterBehavior.ofOrdinals(V_8_11, 0, CAPABILITY)));

    // then
    waitUntil(() -> answers.size() == 2);
    assertThat(answers).as(EngineCapabilityGateTest.REMOVE_IN_8_12).containsExactly(true, true);
    assertThat(stateAnswers).containsExactly(false, true);
  }

  private void startProcessor() {
    rule.startTypedStreamProcessor(
        (processors, context) -> {
          // created before any commit
          final var gate = (EngineCapabilityGateImpl) context.getCapabilityGate();
          final var stateWriter = context.getWriters().state();
          final var keyGenerator = context.getProcessingState().getKeyGenerator();
          final var capability = EngineCapabilityGateTest.mockCapability(CAPABILITY);
          return processors.onCommand(
              ValueType.CLUSTER_BEHAVIOR,
              ClusterBehaviorIntent.COMMIT,
              new TypedRecordProcessor<ClusterBehaviorRecord>() {
                @Override
                public void processRecord(final TypedRecord<ClusterBehaviorRecord> command) {
                  // the tests wait for answers, so it is added last
                  stateAnswers.add(gate.isEnabledInState(capability));
                  answers.add(gate.isCapabilityEnabled(capability));
                  stateWriter.appendFollowUpEvent(
                      keyGenerator.nextKey(), ClusterBehaviorIntent.COMMITTED, command.getValue());
                }
              });
        });
  }
}

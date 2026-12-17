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

import io.camunda.zeebe.clusterbehavior.CapabilityCatalog;
import io.camunda.zeebe.clusterbehavior.ClusterBehavior;
import io.camunda.zeebe.engine.util.StreamProcessorRule;
import io.camunda.zeebe.protocol.impl.record.value.clusterbehavior.ClusterBehaviorRecord;
import io.camunda.zeebe.protocol.record.ValueType;
import io.camunda.zeebe.protocol.record.intent.ClusterBehaviorIntent;
import io.camunda.zeebe.stream.api.records.TypedRecord;
import io.camunda.zeebe.util.SemanticVersion;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.Rule;
import org.junit.Test;

/** A test can replace the gate of the engine, to control what the processors are told. */
public final class EngineCapabilityGateOverrideTest {

  private static final int PARTITION_ID = 1;
  private static final SemanticVersion V_8_11 = new SemanticVersion(8, 11, 0, null, null);

  private final AtomicBoolean enabled = new AtomicBoolean();
  private final CapabilityCatalog capability = EngineCapabilityGateTest.mockCapability(3);
  private final EngineCapabilityGate gate = asked -> enabled.get();

  /** What the gate answered to the processor, one answer for each command. */
  private final List<Boolean> answers = new CopyOnWriteArrayList<>();

  @Rule
  public final StreamProcessorRule rule =
      new StreamProcessorRule(PARTITION_ID).withCapabilityGate(gate);

  @Test
  public void shouldAskTheGateOfTheTestAtTheTimeOfUse() {
    // given a processor that got the gate when it was created
    rule.startTypedStreamProcessor(
        (processors, context) -> {
          final var contextGate = context.getCapabilityGate();
          return processors.onCommand(
              ValueType.CLUSTER_BEHAVIOR,
              ClusterBehaviorIntent.COMMIT,
              new TypedRecordProcessor<ClusterBehaviorRecord>() {
                @Override
                public void processRecord(final TypedRecord<ClusterBehaviorRecord> command) {
                  answers.add(contextGate.isCapabilityEnabled(capability));
                }
              });
        });

    // when the answer of the gate changes between two commands
    rule.writeCommand(
        ClusterBehaviorIntent.COMMIT,
        new ClusterBehaviorRecord().setClusterBehavior(ClusterBehavior.ofOrdinals(V_8_11, 0)));
    waitUntil(() -> answers.size() == 1);
    enabled.set(true);
    rule.writeCommand(
        ClusterBehaviorIntent.COMMIT,
        new ClusterBehaviorRecord().setClusterBehavior(ClusterBehavior.ofOrdinals(V_8_11, 0)));

    // then the processor sees the change: it asks on each command
    waitUntil(() -> answers.size() == 2);
    assertThat(answers).containsExactly(false, true);
  }
}

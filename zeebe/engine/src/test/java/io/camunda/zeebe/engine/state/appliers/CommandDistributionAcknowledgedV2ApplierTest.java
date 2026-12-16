/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.state.appliers;

import static org.assertj.core.api.Assertions.assertThat;

import io.camunda.zeebe.engine.state.mutable.MutableDistributionState;
import io.camunda.zeebe.engine.state.mutable.MutableProcessingState;
import io.camunda.zeebe.engine.util.ProcessingStateExtension;
import io.camunda.zeebe.protocol.impl.record.value.distribution.CommandDistributionRecord;
import io.camunda.zeebe.protocol.impl.record.value.processdefinition.ProcessDefinitionSuspensionRecord;
import io.camunda.zeebe.protocol.record.ValueType;
import io.camunda.zeebe.protocol.record.intent.ProcessDefinitionSuspensionIntent;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

@ExtendWith(ProcessingStateExtension.class)
final class CommandDistributionAcknowledgedV2ApplierTest {

  private static final long DISTRIBUTION_KEY = 10L;
  private static final int PARTITION = 2;

  /** Injected by {@link ProcessingStateExtension} */
  private MutableProcessingState processingState;

  private MutableDistributionState distributionState;

  @BeforeEach
  void setUp() {
    distributionState = processingState.getDistributionState();
    new CommandDistributionStartedV2Applier(distributionState)
        .applyState(
            DISTRIBUTION_KEY,
            new CommandDistributionRecord()
                .setPartitionId(1)
                .setValueType(ValueType.PROCESS_DEFINITION_SUSPENSION)
                .setIntent(ProcessDefinitionSuspensionIntent.SUSPEND)
                .setCommandValue(
                    new ProcessDefinitionSuspensionRecord().setProcessDefinitionKey(1L)));
    new CommandDistributionDistributingApplierV2(distributionState)
        .applyState(DISTRIBUTION_KEY, new CommandDistributionRecord().setPartitionId(PARTITION));
  }

  @Test
  void shouldStorePendingCompletionWhenCompletionDeferred() {
    // when
    new CommandDistributionAcknowledgedV2Applier(distributionState)
        .applyState(
            DISTRIBUTION_KEY,
            new CommandDistributionRecord().setPartitionId(PARTITION).setCompletionDeferred(true));

    // then
    assertThat(distributionState.hasPendingDistribution(DISTRIBUTION_KEY, PARTITION)).isFalse();
    assertThat(distributionState.hasPendingCompletion(DISTRIBUTION_KEY)).isTrue();
  }

  @Test
  void shouldNotStorePendingCompletionWhenNotDeferred() {
    // when
    new CommandDistributionAcknowledgedV2Applier(distributionState)
        .applyState(DISTRIBUTION_KEY, new CommandDistributionRecord().setPartitionId(PARTITION));

    // then
    assertThat(distributionState.hasPendingDistribution(DISTRIBUTION_KEY, PARTITION)).isFalse();
    assertThat(distributionState.hasPendingCompletion(DISTRIBUTION_KEY)).isFalse();
  }
}

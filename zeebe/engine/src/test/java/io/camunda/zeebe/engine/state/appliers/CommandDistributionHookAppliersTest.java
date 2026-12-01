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
import io.camunda.zeebe.protocol.impl.record.value.distribution.CommandDistributionHook;
import io.camunda.zeebe.protocol.impl.record.value.distribution.CommandDistributionHook.Trigger;
import io.camunda.zeebe.protocol.impl.record.value.distribution.CommandDistributionRecord;
import io.camunda.zeebe.protocol.impl.record.value.processdefinition.ProcessDefinitionSuspensionRecord;
import io.camunda.zeebe.protocol.record.ValueType;
import io.camunda.zeebe.protocol.record.intent.ProcessDefinitionSuspensionIntent;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

/**
 * The hooks of a distribution live from STARTED v2 until their trigger: FINISHED v2 for the
 * all-acknowledged hook, COMPLETED v1 for the all-completed hook.
 */
@ExtendWith(ProcessingStateExtension.class)
final class CommandDistributionHookAppliersTest {

  private static final long DISTRIBUTION_KEY = 10L;

  /** Injected by {@link ProcessingStateExtension} */
  private MutableProcessingState processingState;

  private MutableDistributionState distributionState;
  private final ProcessDefinitionSuspensionRecord hookValue =
      new ProcessDefinitionSuspensionRecord().setProcessDefinitionKey(1L);
  private final ProcessDefinitionSuspensionRecord completedHookValue =
      new ProcessDefinitionSuspensionRecord().setProcessDefinitionKey(2L);

  @BeforeEach
  void setUp() {
    distributionState = processingState.getDistributionState();
  }

  @Test
  void shouldStoreDistributionAndHooksOnStartedV2() {
    // when
    new CommandDistributionStartedApplierV2(distributionState)
        .applyState(DISTRIBUTION_KEY, distributionWithHooks());

    // then
    assertThat(distributionState.getCommandDistributionRecord(DISTRIBUTION_KEY, 1)).isNotNull();
    assertThat(distributionState.getHook(DISTRIBUTION_KEY, Trigger.ALL_ACKNOWLEDGED))
        .map(CommandDistributionHook::getCommandValue)
        .contains(hookValue);
    assertThat(distributionState.getHook(DISTRIBUTION_KEY, Trigger.ALL_COMPLETED))
        .map(CommandDistributionHook::getCommandValue)
        .contains(completedHookValue);
  }

  @Test
  void shouldRemoveDistributionAndOnlyAllAcknowledgedHookOnFinishedV2() {
    // given
    new CommandDistributionStartedApplierV2(distributionState)
        .applyState(DISTRIBUTION_KEY, distributionWithHooks());

    // when
    new CommandDistributionFinishedApplierV2(distributionState)
        .applyState(DISTRIBUTION_KEY, new CommandDistributionRecord().setPartitionId(1));

    // then
    assertThat(distributionState.getCommandDistributionRecord(DISTRIBUTION_KEY, 1)).isNull();
    assertThat(distributionState.getHook(DISTRIBUTION_KEY, Trigger.ALL_ACKNOWLEDGED)).isEmpty();
    assertThat(distributionState.getHook(DISTRIBUTION_KEY, Trigger.ALL_COMPLETED)).isPresent();
  }

  @Test
  void shouldRemoveAllCompletedHookOnCompleted() {
    // given
    new CommandDistributionStartedApplierV2(distributionState)
        .applyState(DISTRIBUTION_KEY, distributionWithHooks());
    new CommandDistributionFinishedApplierV2(distributionState)
        .applyState(DISTRIBUTION_KEY, new CommandDistributionRecord().setPartitionId(1));

    // when
    new CommandDistributionCompletedApplier(distributionState)
        .applyState(DISTRIBUTION_KEY, new CommandDistributionRecord().setPartitionId(1));

    // then
    assertThat(distributionState.getHook(DISTRIBUTION_KEY, Trigger.ALL_COMPLETED)).isEmpty();
  }

  private CommandDistributionRecord distributionWithHooks() {
    return new CommandDistributionRecord()
        .setPartitionId(1)
        .setValueType(ValueType.PROCESS_DEFINITION_SUSPENSION)
        .setIntent(ProcessDefinitionSuspensionIntent.SUSPEND)
        .setCommandValue(new ProcessDefinitionSuspensionRecord().setProcessDefinitionKey(3L))
        .addHook(
            new CommandDistributionHook()
                .setTrigger(Trigger.ALL_ACKNOWLEDGED)
                .setCommand(ProcessDefinitionSuspensionIntent.SUSPEND, hookValue))
        .addHook(
            new CommandDistributionHook()
                .setTrigger(Trigger.ALL_COMPLETED)
                .setCommand(ProcessDefinitionSuspensionIntent.SUSPEND, completedHookValue));
  }
}

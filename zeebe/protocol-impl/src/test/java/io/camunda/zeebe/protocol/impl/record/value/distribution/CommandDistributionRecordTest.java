/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.protocol.impl.record.value.distribution;

import static org.assertj.core.api.Assertions.assertThat;

import io.camunda.zeebe.msgpack.pojo.MsgpackBufferValue;
import io.camunda.zeebe.protocol.impl.record.MsgpackRecordValue;
import io.camunda.zeebe.protocol.impl.record.value.NestedRecord;
import io.camunda.zeebe.protocol.impl.record.value.distribution.CommandDistributionHook.Trigger;
import io.camunda.zeebe.protocol.impl.record.value.processdefinition.ProcessDefinitionSuspensionRecord;
import io.camunda.zeebe.protocol.impl.record.value.processinstance.BufferedCommandRecord;
import io.camunda.zeebe.protocol.record.ValueType;
import io.camunda.zeebe.protocol.record.intent.ProcessDefinitionSuspensionIntent;
import io.camunda.zeebe.util.buffer.BufferUtil;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.stream.Stream;
import org.agrona.concurrent.UnsafeBuffer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

final class CommandDistributionRecordTest {
  private static Stream<Arguments> embeddedValues() {
    final var type = ValueType.PROCESS_DEFINITION_SUSPENSION;
    final var intent = ProcessDefinitionSuspensionIntent.SUSPEND;
    final var distribution = new CommandDistributionRecord().setPartitionId(1).setIntent(intent);
    final var buffered = new BufferedCommandRecord().setValueType(type).setIntent(intent);
    final var hook = new CommandDistributionHook().setTrigger(Trigger.ALL_COMPLETED);
    final var nested = new NestedRecord().setValueType(type).setIntent(intent);
    return Stream.of(
        embedded(distribution, distribution::setCommandValue, distribution::getCommandValue),
        embedded(buffered, buffered::setCommandValue, buffered::getCommandValue),
        embedded(hook, value -> hook.setCommand(intent, value), hook::getCommandValue),
        embedded(nested, nested::setRecordValue, nested::getRecordValue));
  }

  private static Arguments embedded(
      final MsgpackBufferValue<?> parent,
      final Consumer<MsgpackRecordValue> setter,
      final Supplier<MsgpackRecordValue> getter) {
    return Arguments.of(parent, setter, getter);
  }

  @ParameterizedTest(name = "{index}")
  @MethodSource("embeddedValues")
  void shouldSnapshotEmbeddedValues(
      final MsgpackBufferValue<?> parent,
      final Consumer<MsgpackRecordValue> setter,
      final Supplier<MsgpackRecordValue> getter) {
    // given
    final var original = new ProcessDefinitionSuspensionRecord().setBpmnProcessId("original");
    setter.accept(original);

    // when
    original.setBpmnProcessId("changed");
    final var decoded = (ProcessDefinitionSuspensionRecord) getter.get();
    assertThat(decoded.getBpmnProcessId()).isEqualTo("original");
    decoded.setBpmnProcessId("edited");

    // then
    assertThat(((ProcessDefinitionSuspensionRecord) getter.get()).getBpmnProcessId())
        .isEqualTo("original");
    setter.accept(decoded);
    assertThat(((ProcessDefinitionSuspensionRecord) getter.get()).getBpmnProcessId())
        .isEqualTo("edited");
  }

  @ParameterizedTest(name = "{index}")
  @MethodSource("embeddedValues")
  void shouldDetachDecodedValueFromParentBuffer(
      final MsgpackBufferValue<?> parent,
      final Consumer<MsgpackRecordValue> setter,
      final Supplier<MsgpackRecordValue> getter) {
    // given
    setter.accept(new ProcessDefinitionSuspensionRecord().setBpmnProcessId("original"));
    final var bytes = new UnsafeBuffer(BufferUtil.createCopy(parent));
    parent.wrap(bytes);
    final var decoded = (ProcessDefinitionSuspensionRecord) getter.get();

    // when
    parent.reset();
    bytes.setMemory(0, bytes.capacity(), (byte) 0);

    // then
    assertThat(decoded.getBpmnProcessId()).isEqualTo("original");
  }

  @Test
  void shouldDeriveTypeFromCommandWhenReusingRecord() {
    // given
    final var record =
        new CommandDistributionRecord()
            .setValueType(ValueType.TENANT)
            .setIntent(ProcessDefinitionSuspensionIntent.SUSPEND);

    // when
    record.setCommandValue(new ProcessDefinitionSuspensionRecord().setProcessDefinitionKey(123L));

    // then
    assertThat(record.getValueType()).isEqualTo(ValueType.PROCESS_DEFINITION_SUSPENSION);
    assertThat(record.getCommandValue())
        .isInstanceOfSatisfying(
            ProcessDefinitionSuspensionRecord.class,
            suspension -> assertThat(suspension.getProcessDefinitionKey()).isEqualTo(123L));
  }

  @Test
  void shouldClearCommandAndValueTypeWhenSettingNull() {
    // given
    final var record = new CommandDistributionRecord().setPartitionId(1);
    final var empty = BufferUtil.createCopy(record);
    record.setCommandValue(new ProcessDefinitionSuspensionRecord().setProcessDefinitionKey(123L));

    // when
    record.setCommandValue(null);

    // then
    assertThat(record.getValueType()).isEqualTo(ValueType.NULL_VAL);
    assertThat(record.getCommandValue()).isNull();
    assertThat(BufferUtil.createCopy(record)).isEqualTo(empty);
  }

  @Test
  void shouldKeepTypeWhenCopyingAnEmptyCommand() {
    // given
    final var record =
        new CommandDistributionRecord()
            .setPartitionId(1)
            .setValueType(ValueType.PROCESS_DEFINITION_SUSPENSION)
            .setIntent(ProcessDefinitionSuspensionIntent.SUSPEND);

    // when
    final var copy = new CommandDistributionRecord().wrap(record);

    // then
    assertThat(copy.getValueType()).isEqualTo(ValueType.PROCESS_DEFINITION_SUSPENSION);
    assertThat(BufferUtil.createCopy(copy)).isEqualTo(BufferUtil.createCopy(record));
  }

  @Test
  void shouldReadBackHook() {
    // given
    final var hookValue = new ProcessDefinitionSuspensionRecord().setProcessDefinitionKey(1L);
    final var record =
        new CommandDistributionRecord()
            .setPartitionId(1)
            .setValueType(ValueType.PROCESS_DEFINITION_SUSPENSION)
            .setIntent(ProcessDefinitionSuspensionIntent.SUSPEND)
            .setCommandValue(new ProcessDefinitionSuspensionRecord().setProcessDefinitionKey(123L))
            .addHook(
                new CommandDistributionHook()
                    .setTrigger(Trigger.ALL_ACKNOWLEDGED)
                    .setCommand(ProcessDefinitionSuspensionIntent.SUSPEND, hookValue));

    // when
    final var readBack = new CommandDistributionRecord();
    readBack.wrap(BufferUtil.createCopy(record));

    // then
    assertThat(readBack.getHooks()).hasSize(1);
    final var hook = readBack.getHooks().get(0);
    assertThat(hook.getTrigger()).isEqualTo(Trigger.ALL_ACKNOWLEDGED);
    assertThat(hook.getValueType()).isEqualTo(ValueType.PROCESS_DEFINITION_SUSPENSION);
    assertThat(hook.getIntent()).isEqualTo(ProcessDefinitionSuspensionIntent.SUSPEND);
    assertThat(hook.getCommandValue()).isEqualTo(hookValue);
  }
}

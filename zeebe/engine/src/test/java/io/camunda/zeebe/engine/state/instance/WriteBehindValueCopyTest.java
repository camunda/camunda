/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.state.instance;

import static org.assertj.core.api.Assertions.assertThat;

import io.camunda.zeebe.db.CopyableDbValue;
import io.camunda.zeebe.db.DbValue;
import io.camunda.zeebe.protocol.record.intent.ProcessInstanceIntent;
import org.agrona.ExpandableArrayBuffer;
import org.agrona.concurrent.UnsafeBuffer;
import org.junit.jupiter.api.Test;

final class WriteBehindValueCopyTest {

  @Test
  void shouldIsolateTheJobRecordAndItsBuffers() {
    // given
    final var job = new JobRecordValue();
    final var type = new UnsafeBuffer(new byte[] {1, 2, 3});
    job.getRecord().setType(type).setRetries(3);

    // when / then
    assertSnapshot(
        job,
        () -> {
          type.putByte(0, (byte) 4);
          job.getRecord().setRetries(1);
        });
  }

  @Test
  void shouldIsolateNestedElementStateAndSequenceFlowIds() {
    // given
    final var instance = new ElementInstance();
    instance.setState(ProcessInstanceIntent.ELEMENT_ACTIVATED);
    instance.getValue().setElementId("task");
    final var flow = new UnsafeBuffer(new byte[] {1, 2, 3});
    instance.addActiveSequenceFlowId(flow);

    // when / then
    assertSnapshot(
        instance,
        () -> {
          flow.putByte(0, (byte) 4);
          instance.resetActiveSequenceFlows();
          instance.getValue().setElementId("end");
        });
  }

  private static <T extends CopyableDbValue<T>> void assertSnapshot(
      final T value, final Runnable mutate) {
    final var expected = encode(value);
    final var snapshot = value.copy();
    mutate.run();
    assertThat(encode(snapshot)).isEqualTo(expected);
    value.copyFrom(snapshot);
    assertThat(encode(value)).isEqualTo(expected);
    mutate.run();
    assertThat(encode(snapshot)).isEqualTo(expected);
  }

  private static byte[] encode(final DbValue value) {
    final var buffer = new ExpandableArrayBuffer();
    final int length = value.write(buffer, 0);
    assertThat(length).isEqualTo(value.getLength());
    final var bytes = new byte[length];
    buffer.getBytes(0, bytes);
    return bytes;
  }
}

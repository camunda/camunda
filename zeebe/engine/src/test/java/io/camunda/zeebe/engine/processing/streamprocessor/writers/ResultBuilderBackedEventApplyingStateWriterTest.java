/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.processing.streamprocessor.writers;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

import io.camunda.zeebe.engine.state.EventApplier;
import io.camunda.zeebe.protocol.impl.record.RecordMetadata;
import io.camunda.zeebe.protocol.impl.record.value.authorization.RoleRecord;
import io.camunda.zeebe.protocol.record.intent.RoleIntent;
import io.camunda.zeebe.stream.api.KeyValidator;
import io.camunda.zeebe.stream.api.ProcessingResultBuilder;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

final class ResultBuilderBackedEventApplyingStateWriterTest {

  private final ProcessingResultBuilder result = mock(ProcessingResultBuilder.class);
  private final EventApplier applier = mock(EventApplier.class);
  private final KeyValidator validator = mock(KeyValidator.class);
  private final ResultBuilderBackedEventApplyingStateWriter writer =
      new ResultBuilderBackedEventApplyingStateWriter(() -> result, applier);

  @Test
  void shouldValidateKeyOnceWhenWritingVersionedEvent() {
    // given
    writer.setKeyValidator(validator);
    final var record = new RoleRecord();

    // when
    writer.appendFollowUpEvent(1L, RoleIntent.CREATED, record, 3);

    // then
    verify(validator).validateKey(1L);
    final var metadata = ArgumentCaptor.forClass(RecordMetadata.class);
    verify(result).appendRecord(eq(1L), eq(record), metadata.capture());
    assertThat(metadata.getValue().getRecordVersion()).isEqualTo(3);
    verify(applier).applyState(1L, RoleIntent.CREATED, record, 3);
  }

  @Test
  void shouldRejectInvalidKeyBeforeBuildingMetadata() {
    // given
    writer.setKeyValidator(validator);
    final var failure = new IllegalArgumentException("invalid key");
    doThrow(failure).when(validator).validateKey(1L);

    // when / then
    assertThatThrownBy(
            () ->
                writer.appendFollowUpEvent(
                    1L,
                    RoleIntent.CREATED,
                    new RoleRecord(),
                    builder -> {
                      throw new AssertionError("must not build metadata for an invalid key");
                    }))
        .isSameAs(failure);
    verifyNoInteractions(result, applier);
  }
}

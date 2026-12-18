/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.migration.es9.es;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import io.camunda.migration.es9.es.StateStore.WriteResult;
import java.io.IOException;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.Test;

final class FenceTest {

  private static final String JOB = "job";

  private final StateStore store = mock(StateStore.class);
  private final Fence fence = new Fence(store, JOB);

  private ThrowingCallable writeLostTo(final WriteResult.Superseded lost) throws IOException {
    when(store.write(any())).thenReturn(lost);
    return () -> fence.write(doc -> doc);
  }

  @Test
  void shouldBeSupersededByAnotherJobWhenAWriteLostToIt() throws Exception {
    // given
    final var other = StateDoc.fresh("other-token", "other-job", null);

    // when
    final var write = writeLostTo(new WriteResult.Superseded(other));

    // then
    assertThatThrownBy(write)
        .isInstanceOfSatisfying(
            SupersededException.class, e -> assertThat(e.sameJobOrMissing()).isFalse());
  }

  @Test
  void shouldBeSupersededByThePodOfTheSameJobWhenAWriteLostToIt() throws Exception {
    // given
    final var sibling = StateDoc.fresh("other-token", JOB, null);

    // when
    final var write = writeLostTo(new WriteResult.Superseded(sibling));

    // then
    assertThatThrownBy(write)
        .isInstanceOfSatisfying(
            SupersededException.class, e -> assertThat(e.sameJobOrMissing()).isTrue());
  }

  @Test
  void shouldBeSupersededByAMissingDocumentWhenAWriteFindsNone() throws Exception {
    // when
    final var write = writeLostTo(new WriteResult.Superseded(null));

    // then
    assertThatThrownBy(write)
        .isInstanceOfSatisfying(
            SupersededException.class, e -> assertThat(e.sameJobOrMissing()).isTrue());
  }
}

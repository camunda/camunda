/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.metadata.store.impl.entry;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.camunda.zeebe.metadata.store.api.NamespaceScope;
import io.camunda.zeebe.metadata.store.impl.entry.EntryIds.LifecycleId;
import io.camunda.zeebe.metadata.store.impl.entry.EntryIds.OperationId;
import io.camunda.zeebe.metadata.store.impl.entry.EntryIds.ScopeId;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Pins the ids of the entry format. An id that is stored in a log is never changed or reused, so a
 * failure here is a change of the format, not of the test.
 */
final class EntryIdsTest {

  @Test
  void shouldPinTheScopeIds() {
    assertThat(ScopeId.of(NamespaceScope.CLUSTER).id).isEqualTo(1);
    assertThat(ScopeId.of(NamespaceScope.PHYSICAL_TENANT).id).isEqualTo(2);
    assertThat(ScopeId.fromId(1).scope).isEqualTo(NamespaceScope.CLUSTER);
    assertThat(ScopeId.fromId(2).scope).isEqualTo(NamespaceScope.PHYSICAL_TENANT);
  }

  @Test
  void shouldHaveAnIdForEveryScope() {
    for (final var scope : NamespaceScope.values()) {
      assertThat(ScopeId.fromId(ScopeId.of(scope).id).scope).isEqualTo(scope);
    }
  }

  @Test
  void shouldPinTheLifecycleIds() {
    assertThat(LifecycleId.NONE.id).isEqualTo(0);
    assertThat(LifecycleId.CREATED.id).isEqualTo(1);
    assertThat(LifecycleId.DELETED.id).isEqualTo(2);
  }

  @Test
  void shouldPinTheOperationIds() {
    assertThat(OperationId.PUT.id).isEqualTo(1);
    assertThat(OperationId.DELETE.id).isEqualTo(2);
  }

  @ParameterizedTest
  @ValueSource(ints = {-1, 3})
  void shouldRejectAnUnknownIdWithItsId(final int id) {
    assertThatThrownBy(() -> ScopeId.fromId(id))
        .isInstanceOf(InvalidEntryException.class)
        .hasMessageContaining("scope id")
        .hasMessageContaining(String.valueOf(id));
    assertThatThrownBy(() -> LifecycleId.fromId(id))
        .isInstanceOf(InvalidEntryException.class)
        .hasMessageContaining("lifecycle id")
        .hasMessageContaining(String.valueOf(id));
    assertThatThrownBy(() -> OperationId.fromId(id))
        .isInstanceOf(InvalidEntryException.class)
        .hasMessageContaining("operation id")
        .hasMessageContaining(String.valueOf(id));
  }
}

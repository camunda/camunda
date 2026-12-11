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
import org.junit.jupiter.api.Test;

/**
 * Pins the ids of the entry format. An id that is stored in a log is never changed or reused, so a
 * failure here is a change of the format, not of the test.
 */
final class EntryIdsTest {

  @Test
  void shouldPinTheScopeIds() {
    assertThat(EntryIds.scopeId(NamespaceScope.CLUSTER)).isEqualTo(1);
    assertThat(EntryIds.scopeId(NamespaceScope.PHYSICAL_TENANT)).isEqualTo(2);
    assertThat(EntryIds.scope(1)).isEqualTo(NamespaceScope.CLUSTER);
    assertThat(EntryIds.scope(2)).isEqualTo(NamespaceScope.PHYSICAL_TENANT);
  }

  @Test
  void shouldHaveAnIdForEveryScope() {
    for (final var scope : NamespaceScope.values()) {
      assertThat(EntryIds.scope(EntryIds.scopeId(scope))).isEqualTo(scope);
    }
  }

  @Test
  void shouldPinTheLifecycleIds() {
    assertThat(EntryIds.LIFECYCLE_NONE).isEqualTo(0);
    assertThat(EntryIds.LIFECYCLE_CREATED).isEqualTo(1);
    assertThat(EntryIds.LIFECYCLE_DELETED).isEqualTo(2);
  }

  @Test
  void shouldPinTheOperationIds() {
    assertThat(EntryIds.OPERATION_PUT).isEqualTo(1);
    assertThat(EntryIds.OPERATION_DELETE).isEqualTo(2);
  }

  @Test
  void shouldRejectAnUnknownScopeIdWithItsId() {
    assertThatThrownBy(() -> EntryIds.scope(3))
        .isInstanceOf(InvalidEntryException.class)
        .hasMessageContaining("scope id")
        .hasMessageContaining("3");
  }
}

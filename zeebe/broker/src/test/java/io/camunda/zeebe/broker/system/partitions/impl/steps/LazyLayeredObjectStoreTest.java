/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.broker.system.partitions.impl.steps;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.camunda.cluster.PartitionId;
import io.camunda.zeebe.backup.api.BackupStore;
import io.camunda.zeebe.backup.api.ObjectStore;
import io.camunda.zeebe.backup.api.ObjectStoreLayer;
import io.camunda.zeebe.broker.backup.upload.ObjectStoreUnsupportedException;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.opentelemetry.api.OpenTelemetry;
import java.util.List;
import org.junit.jupiter.api.Test;

final class LazyLayeredObjectStoreTest {

  private final SimpleMeterRegistry registry = new SimpleMeterRegistry();
  private final BackupStore backupStore = mock(BackupStore.class);
  private final LazyLayeredObjectStore store =
      new LazyLayeredObjectStore(
          1,
          () ->
              LayeredObjectStore.open(
                  backupStore,
                  registry,
                  OpenTelemetry.noop(),
                  new PartitionId("tenant", 1),
                  "log-uploader"));

  @Test
  void shouldOpenStoreOnceOnFirstUse() {
    // given
    final var rawObjectStore = mock(ObjectStore.class);
    when(backupStore.objectStore(any()))
        .thenAnswer(call -> call.<ObjectStoreLayer>getArgument(0).wrap(rawObjectStore));

    // when
    store.delete("first");
    store.delete(List.of("second", "third"));

    // then
    verify(backupStore, times(1)).objectStore(any());
    verify(rawObjectStore).delete("first");
    verify(rawObjectStore).delete(List.of("second", "third"));
  }

  @Test
  void shouldAskStoreWithoutObjectStoreOnlyOnce() {
    // given
    when(backupStore.objectStore(any()))
        .thenThrow(new UnsupportedOperationException("no object store"));

    // when / then
    assertThatThrownBy(() -> store.delete("first"))
        .isInstanceOf(ObjectStoreUnsupportedException.class)
        .hasRootCauseMessage("no object store");
    assertThatThrownBy(() -> store.delete("second"))
        .isInstanceOf(ObjectStoreUnsupportedException.class);
    verify(backupStore, times(1)).objectStore(any());
  }

  @Test
  void shouldRemoveMetersAndRejectUseOnClose() {
    // given
    when(backupStore.objectStore(any()))
        .thenAnswer(call -> call.<ObjectStoreLayer>getArgument(0).wrap(mock(ObjectStore.class)));
    store.delete("key");
    assertThat(registry.getMeters()).isNotEmpty();

    // when
    store.close();

    // then
    assertThat(registry.getMeters()).isEmpty();
    assertThatThrownBy(() -> store.delete("key")).isInstanceOf(IllegalStateException.class);
  }
}

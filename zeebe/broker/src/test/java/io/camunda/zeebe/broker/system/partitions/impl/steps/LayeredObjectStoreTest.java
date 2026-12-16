/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.broker.system.partitions.impl.steps;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.camunda.zeebe.backup.api.BackupStore;
import io.camunda.zeebe.backup.api.ObjectStore;
import io.camunda.zeebe.backup.api.ObjectStoreLayer;
import io.micrometer.core.instrument.Meter;
import io.micrometer.core.instrument.Tags;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.opentelemetry.api.OpenTelemetry;
import java.util.List;
import org.junit.jupiter.api.Test;

final class LayeredObjectStoreTest {

  private static final Tags LOG_UPLOADS = Tags.of("component", "log-uploads");
  private static final Tags BACKUPS = Tags.of("component", "backups");

  private final SimpleMeterRegistry registry = new SimpleMeterRegistry();
  private final BackupStore backupStore = mock(BackupStore.class);
  private final ObjectStore rawObjectStore = mock(ObjectStore.class);

  @Test
  void shouldLetPartitionComponentsShareRegistryWithDistinctTags() throws Exception {
    // given
    when(backupStore.objectStore(any()))
        .thenAnswer(call -> call.<ObjectStoreLayer>getArgument(0).wrap(rawObjectStore));

    // when - two components of one partition open their own view of the shared store
    final var logUploads =
        LayeredObjectStore.open(backupStore, registry, OpenTelemetry.noop(), LOG_UPLOADS);
    final var backups =
        LayeredObjectStore.open(backupStore, registry, OpenTelemetry.noop(), BACKUPS);
    logUploads.store().delete("segment");
    backups.store().delete("manifest");

    // then - both reach the raw store, each through meters tagged with its component
    verify(rawObjectStore).delete("segment");
    verify(rawObjectStore).delete("manifest");
    assertThat(componentTags()).containsExactlyInAnyOrder("log-uploads", "backups");

    // when - one component closes its view
    logUploads.metrics().close();

    // then - only its meters are removed
    assertThat(componentTags()).containsExactly("backups");
    backups.metrics().close();
  }

  private List<String> componentTags() {
    return registry.getMeters().stream()
        .map(Meter::getId)
        .map(id -> id.getTag("component"))
        .distinct()
        .toList();
  }
}

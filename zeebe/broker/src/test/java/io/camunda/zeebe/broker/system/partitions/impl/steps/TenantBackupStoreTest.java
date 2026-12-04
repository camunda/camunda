/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.broker.system.partitions.impl.steps;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.camunda.zeebe.backup.api.BackupStore;
import io.camunda.zeebe.broker.system.InvalidConfigurationException;
import io.camunda.zeebe.broker.system.configuration.backup.BackupCfg;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

final class TenantBackupStoreTest {

  private static final Duration TIMEOUT = Duration.ofSeconds(5);

  @Test
  void shouldLazilyCreateAndShareSingleStoreAcrossPartitions() {
    final var created = new AtomicInteger();
    final var store = mock(BackupStore.class);
    when(store.closeAsync()).thenReturn(CompletableFuture.completedFuture(null));
    final var tenantStore =
        new TenantBackupStore(
            cfg -> {
              created.incrementAndGet();
              return store;
            });

    assertThat(created.get()).isZero();

    final var cfg = new BackupCfg();
    final var first = tenantStore.acquire(cfg).join();
    final var second = tenantStore.acquire(cfg).join();

    assertThat(first).isSameAs(store);
    assertThat(second).isSameAs(store);
    assertThat(created.get()).isEqualTo(1);

    assertThat(tenantStore.closeAsync()).succeedsWithin(TIMEOUT);
    assertThat(tenantStore.closeAsync()).succeedsWithin(TIMEOUT);
    verify(store, times(1)).closeAsync();
  }

  @Test
  void shouldCoalesceConcurrentColdStartVerificationForRequiredStore() {
    final var created = new AtomicInteger();
    final var store = mock(BackupStore.class);
    final var verifyFuture = new CompletableFuture<Void>();
    when(store.verifyConnection()).thenReturn(verifyFuture);
    when(store.closeAsync()).thenReturn(CompletableFuture.completedFuture(null));

    final var tenantStore =
        new TenantBackupStore(
            cfg -> {
              created.incrementAndGet();
              return store;
            });
    final var cfg = new BackupCfg();
    cfg.setRequired(true);

    final var f1 = tenantStore.acquire(cfg);
    final var f2 = tenantStore.acquire(cfg);

    assertThat(created.get()).isEqualTo(1);
    assertThat(f1).isNotDone();
    assertThat(f2).isNotDone();

    verifyFuture.complete(null);

    assertThat(f1).succeedsWithin(TIMEOUT).isSameAs(store);
    assertThat(f2).succeedsWithin(TIMEOUT).isSameAs(store);
    verify(store, times(1)).verifyConnection();
    verify(store, never()).closeAsync();

    tenantStore.closeAsync().join();
    verify(store, times(1)).closeAsync();
  }

  @Test
  void shouldCloseFailedColdStartStoreAndAllowSubsequentRetry() {
    final var firstStore = mock(BackupStore.class);
    final var secondStore = mock(BackupStore.class);
    when(firstStore.verifyConnection())
        .thenReturn(CompletableFuture.failedFuture(new IllegalStateException("unreachable")));
    when(firstStore.closeAsync()).thenReturn(CompletableFuture.completedFuture(null));
    when(secondStore.verifyConnection()).thenReturn(CompletableFuture.completedFuture(null));
    when(secondStore.closeAsync()).thenReturn(CompletableFuture.completedFuture(null));

    final var attempts = new AtomicInteger();
    final var tenantStore =
        new TenantBackupStore(cfg -> attempts.incrementAndGet() == 1 ? firstStore : secondStore);
    final var cfg = new BackupCfg();
    cfg.setRequired(true);

    assertThat(tenantStore.acquire(cfg))
        .failsWithin(TIMEOUT)
        .withThrowableOfType(ExecutionException.class)
        .withMessageContaining("unreachable");
    verify(firstStore, times(1)).closeAsync();

    assertThat(tenantStore.acquire(cfg)).succeedsWithin(TIMEOUT).isSameAs(secondStore);
    tenantStore.closeAsync().join();
    verify(secondStore, times(1)).closeAsync();
  }

  @Test
  void shouldNotCloseAlreadySharedStoreWhenLaterRequiredVerificationFails() {
    final var store = mock(BackupStore.class);
    when(store.verifyConnection())
        .thenReturn(CompletableFuture.completedFuture(null))
        .thenReturn(CompletableFuture.failedFuture(new IllegalStateException("transient")));
    when(store.closeAsync()).thenReturn(CompletableFuture.completedFuture(null));

    final var tenantStore = new TenantBackupStore(cfg -> store);
    final var cfg = new BackupCfg();
    cfg.setRequired(true);

    assertThat(tenantStore.acquire(cfg)).succeedsWithin(TIMEOUT).isSameAs(store);
    assertThat(tenantStore.acquire(cfg))
        .failsWithin(TIMEOUT)
        .withThrowableOfType(ExecutionException.class)
        .withMessageContaining("transient");
    verify(store, never()).closeAsync();

    tenantStore.closeAsync().join();
    verify(store, times(1)).closeAsync();
  }

  @Test
  void shouldCloseInFlightStoreWhenClosedDuringColdStartVerification() {
    final var store = mock(BackupStore.class);
    final var verifyFuture = new CompletableFuture<Void>();
    when(store.verifyConnection()).thenReturn(verifyFuture);
    when(store.closeAsync()).thenReturn(CompletableFuture.completedFuture(null));

    final var tenantStore = new TenantBackupStore(cfg -> store);
    final var cfg = new BackupCfg();
    cfg.setRequired(true);

    final var acquireFuture = tenantStore.acquire(cfg);
    final var closeFuture = tenantStore.closeAsync();
    assertThat(closeFuture).isNotDone();

    verifyFuture.complete(null);

    assertThat(closeFuture).succeedsWithin(TIMEOUT);
    assertThat(acquireFuture)
        .failsWithin(TIMEOUT)
        .withThrowableOfType(ExecutionException.class)
        .withCauseInstanceOf(IllegalStateException.class);
    verify(store, times(1)).closeAsync();
  }

  @Test
  void shouldFailWhenRequiredStoreIsNoneAndRejectAcquireAfterClose() {
    final var tenantStore = new TenantBackupStore(cfg -> null);
    final var requiredCfg = new BackupCfg();
    requiredCfg.setRequired(true);

    assertThat(tenantStore.acquire(requiredCfg))
        .failsWithin(TIMEOUT)
        .withThrowableOfType(ExecutionException.class)
        .withCauseInstanceOf(InvalidConfigurationException.class);

    assertThat(tenantStore.acquire(new BackupCfg())).succeedsWithin(TIMEOUT).isNull();
    assertThat(tenantStore.closeAsync()).succeedsWithin(TIMEOUT);
    assertThat(tenantStore.acquire(new BackupCfg()))
        .failsWithin(TIMEOUT)
        .withThrowableOfType(ExecutionException.class)
        .withCauseInstanceOf(IllegalStateException.class);
  }
}

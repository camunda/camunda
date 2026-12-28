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
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.camunda.zeebe.backup.api.Backup;
import io.camunda.zeebe.backup.api.BackupStore;
import io.camunda.zeebe.backup.common.BackupReadRateLimiter;
import io.camunda.zeebe.broker.system.InvalidConfigurationException;
import io.camunda.zeebe.broker.system.configuration.backup.BackupCfg;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.opentelemetry.api.OpenTelemetry;
import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

final class TenantBackupStoreTest {

  private static final Duration TIMEOUT = Duration.ofSeconds(5);

  @Test
  void shouldPublishOneLimitPerInstalledStore(@TempDir final Path dir) {
    // given
    final var registry = new SimpleMeterRegistry();
    final var tenant =
        new TenantBackupStore(
            BackupReadRateLimiter.unlimited(), registry, "tenant-a", OpenTelemetry.noop());
    final var cfg = new BackupCfg();
    cfg.setStore(BackupCfg.BackupStoreType.FILESYSTEM);
    cfg.getFilesystem().setBasePath(dir.toString());
    cfg.getFilesystem().setMaxConcurrentTransfers(3);
    final var name = "zeebe.backup.object.store.inflight.limit";

    // when
    final var first = tenant.openPartitionHandle(1, tenant.acquire(cfg).join());
    tenant.openPartitionHandle(2, tenant.acquire(cfg).join());

    // then
    assertThat(first.maxConcurrentObjectStoreRequests()).isEqualTo(3);
    assertThat(registry.get(name).gauges()).hasSize(1);
    assertThat(registry.get(name).tag("physicalTenant", "tenant-a").gauge().value()).isEqualTo(3);
    tenant.releaseAsync().join();
    assertThat(registry.find(name).gauges()).isEmpty();
    cfg.getFilesystem().setMaxConcurrentTransfers(5);
    tenant.acquire(cfg).join();
    assertThat(registry.get(name).gauge().value()).isEqualTo(5);
    tenant.closeAsync().join();
    assertThat(registry.find(name).gauges()).isEmpty();
  }

  @Test
  void shouldShareFilesystemTransferLimitAcrossNormalAndRecoveryStores(@TempDir final Path dir)
      throws IOException {
    // given
    final var cfg = new BackupCfg();
    cfg.setStore(BackupCfg.BackupStoreType.FILESYSTEM);
    cfg.getFilesystem().setBasePath(dir.toString());
    cfg.getFilesystem().setMaxConcurrentTransfers(1);
    final var tenant =
        new TenantBackupStore(
            BackupReadRateLimiter.unlimited(),
            new SimpleMeterRegistry(),
            "tenant-a",
            OpenTelemetry.noop());
    final var store = tenant.acquire(cfg).join().objectStore();
    store.put("key", new byte[] {1});
    final var recovery = BackupCfg.BackupStoreFactory.createStore(cfg);
    try {
      final var recoveryStore = recovery.objectStore();
      final CompletableFuture<byte[]> transfer;
      try (final var stream = store.openStream("key").orElseThrow()) {
        // when
        transfer = CompletableFuture.supplyAsync(() -> recoveryStore.get("key").orElseThrow());

        // then
        assertThat(transfer)
            .failsWithin(Duration.ofSeconds(1))
            .withThrowableOfType(TimeoutException.class);
      }
      assertThat(transfer).succeedsWithin(TIMEOUT).isEqualTo(new byte[] {1});
    } finally {
      recovery.closeAsync().join();
      tenant.closeAsync().join();
    }
  }

  @Test
  void shouldLazilyShareSingleStoreAcrossPartitions() {
    // given
    final var created = new AtomicInteger();
    final var store = mock(BackupStore.class);
    when(store.closeAsync()).thenReturn(CompletableFuture.completedFuture(null));
    final var tenantStore =
        newTenantStore(
            cfg -> {
              created.incrementAndGet();
              return store;
            });
    assertThat(created.get()).isZero();
    final var cfg = new BackupCfg();

    // when
    final var first = tenantStore.acquire(cfg).join();
    final var second = tenantStore.acquire(cfg).join();

    // then
    assertThat(first).isSameAs(store);
    assertThat(second).isSameAs(store);
    assertThat(created.get()).isEqualTo(1);
    assertThat(tenantStore.closeAsync()).succeedsWithin(TIMEOUT);
    assertThat(tenantStore.closeAsync()).succeedsWithin(TIMEOUT);
    verify(store, times(1)).closeAsync();
  }

  @Test
  void shouldCoalesceConcurrentColdStartVerificationForRequiredStore() {
    // given
    final var created = new AtomicInteger();
    final var store = mock(BackupStore.class);
    final var verifyFuture = new CompletableFuture<Void>();
    when(store.verifyConnection()).thenReturn(verifyFuture);
    when(store.closeAsync()).thenReturn(CompletableFuture.completedFuture(null));
    final var tenantStore =
        newTenantStore(
            cfg -> {
              created.incrementAndGet();
              return store;
            });
    final var cfg = new BackupCfg();
    cfg.setRequired(true);

    // when
    final var f1 = tenantStore.acquire(cfg);
    final var f2 = tenantStore.acquire(cfg);

    // then - only one store created and both callers share verification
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
  void shouldCloseFailedColdStartStoreAllowingSubsequentRetry() {
    // given
    final var firstStore = mock(BackupStore.class);
    final var secondStore = mock(BackupStore.class);
    when(firstStore.verifyConnection())
        .thenReturn(CompletableFuture.failedFuture(new IllegalStateException("unreachable")));
    when(firstStore.closeAsync()).thenReturn(CompletableFuture.completedFuture(null));
    when(secondStore.verifyConnection()).thenReturn(CompletableFuture.completedFuture(null));
    when(secondStore.closeAsync()).thenReturn(CompletableFuture.completedFuture(null));
    final var attempts = new AtomicInteger();
    final var tenantStore =
        newTenantStore(cfg -> attempts.incrementAndGet() == 1 ? firstStore : secondStore);
    final var cfg = new BackupCfg();
    cfg.setRequired(true);

    // when - first acquire fails verification, second retries
    final var firstAttempt = tenantStore.acquire(cfg);

    // then
    assertThat(firstAttempt)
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
    // given
    final var store = mock(BackupStore.class);
    when(store.verifyConnection())
        .thenReturn(CompletableFuture.completedFuture(null))
        .thenReturn(CompletableFuture.failedFuture(new IllegalStateException("transient")));
    when(store.closeAsync()).thenReturn(CompletableFuture.completedFuture(null));
    final var tenantStore = newTenantStore(cfg -> store);
    final var cfg = new BackupCfg();
    cfg.setRequired(true);
    assertThat(tenantStore.acquire(cfg)).succeedsWithin(TIMEOUT).isSameAs(store);

    // when
    final var secondAcquire = tenantStore.acquire(cfg);

    // then
    assertThat(secondAcquire)
        .failsWithin(TIMEOUT)
        .withThrowableOfType(ExecutionException.class)
        .withMessageContaining("transient");
    verify(store, never()).closeAsync();
    tenantStore.closeAsync().join();
    verify(store, times(1)).closeAsync();
  }

  @Test
  void shouldCloseInFlightStoreWhenClosedDuringColdStartVerification() {
    // given
    final var store = mock(BackupStore.class);
    final var verifyFuture = new CompletableFuture<Void>();
    when(store.verifyConnection()).thenReturn(verifyFuture);
    when(store.closeAsync()).thenReturn(CompletableFuture.completedFuture(null));
    final var tenantStore = newTenantStore(cfg -> store);
    final var cfg = new BackupCfg();
    cfg.setRequired(true);

    // when
    final var acquireFuture = tenantStore.acquire(cfg);
    final var closeFuture = tenantStore.closeAsync();
    assertThat(closeFuture).isNotDone();
    verifyFuture.complete(null);

    // then
    assertThat(closeFuture).succeedsWithin(TIMEOUT);
    assertThat(acquireFuture)
        .failsWithin(TIMEOUT)
        .withThrowableOfType(ExecutionException.class)
        .withCauseInstanceOf(IllegalStateException.class);
    verify(store, times(1)).closeAsync();
  }

  @Test
  void shouldFailAcquireWhenRequiredStoreIsNone() {
    // given
    final var tenantStore = newTenantStore(cfg -> null);
    final var requiredCfg = new BackupCfg();
    requiredCfg.setRequired(true);

    // when
    final var result = tenantStore.acquire(requiredCfg);

    // then
    assertThat(result)
        .failsWithin(TIMEOUT)
        .withThrowableOfType(ExecutionException.class)
        .withCauseInstanceOf(InvalidConfigurationException.class);
  }

  @Test
  void shouldRejectAcquireAfterClose() {
    // given
    final var tenantStore = newTenantStore(cfg -> null);
    assertThat(tenantStore.acquire(new BackupCfg())).succeedsWithin(TIMEOUT).isNull();
    assertThat(tenantStore.closeAsync()).succeedsWithin(TIMEOUT);

    // when
    final var result = tenantStore.acquire(new BackupCfg());

    // then
    assertThat(result)
        .failsWithin(TIMEOUT)
        .withThrowableOfType(ExecutionException.class)
        .withCauseInstanceOf(IllegalStateException.class);
  }

  @Test
  void shouldNotHoldLockWhileStoreFactoryBlocks() throws InterruptedException {
    // given - the default executor builds the store off the caller thread
    final var store = mock(BackupStore.class);
    when(store.closeAsync()).thenReturn(CompletableFuture.completedFuture(null));
    final var factoryEntered = new CountDownLatch(1);
    final var unblockFactory = new CountDownLatch(1);
    final var tenantStore =
        new TenantBackupStore(
            cfg -> {
              factoryEntered.countDown();
              awaitUninterruptibly(unblockFactory);
              return store;
            });
    final var cfg = new BackupCfg();

    try {
      // when - release and close run while the factory is blocked
      final var acquired = tenantStore.acquire(cfg);
      assertThat(factoryEntered.await(TIMEOUT.toMillis(), TimeUnit.MILLISECONDS)).isTrue();
      final var released = tenantStore.releaseAsync();
      final var closed = tenantStore.closeAsync();

      // then - neither waited for the factory, but both wait for the detached store to close
      assertThat(acquired).isNotDone();
      assertThat(released).isNotDone();
      assertThat(closed).isNotDone();

      unblockFactory.countDown();
      assertThat(acquired)
          .failsWithin(TIMEOUT)
          .withThrowableOfType(ExecutionException.class)
          .withCauseInstanceOf(IllegalStateException.class);
      assertThat(released).succeedsWithin(TIMEOUT);
      assertThat(closed).succeedsWithin(TIMEOUT);
      verify(store, times(1)).closeAsync();
    } finally {
      unblockFactory.countDown();
    }
  }

  @Test
  void shouldFailAcquirePromptlyWhileFailedColdStartStoreCloseIsStalled() {
    // given
    final var firstStore = mock(BackupStore.class);
    final var secondStore = mock(BackupStore.class);
    final var verifyFuture = new CompletableFuture<Void>();
    final var delayedClose = new CompletableFuture<Void>();
    when(firstStore.verifyConnection()).thenReturn(verifyFuture);
    when(firstStore.closeAsync()).thenReturn(delayedClose);
    when(secondStore.verifyConnection()).thenReturn(CompletableFuture.completedFuture(null));
    when(secondStore.closeAsync()).thenReturn(CompletableFuture.completedFuture(null));
    final var created = new AtomicInteger();
    final var tenantStore =
        newTenantStore(cfg -> created.incrementAndGet() == 1 ? firstStore : secondStore);
    final var cfg = new BackupCfg();
    cfg.setRequired(true);

    // when - verification fails while the failed store's closeAsync() stalls
    final var firstAcquire = tenantStore.acquire(cfg);
    verifyFuture.completeExceptionally(new IllegalStateException("unreachable"));

    // then - the failure is delivered without waiting for cleanup, and a retry starts fresh
    assertThat(firstAcquire)
        .failsWithin(TIMEOUT)
        .withThrowableOfType(ExecutionException.class)
        .withMessageContaining("unreachable");
    verify(firstStore, times(1)).closeAsync();
    assertThat(tenantStore.acquire(cfg)).succeedsWithin(TIMEOUT).isSameAs(secondStore);

    // when
    final var closeFuture = tenantStore.closeAsync();

    // then - terminal close waits for the stalled cleanup
    verify(secondStore, times(1)).closeAsync();
    assertThat(closeFuture).isNotDone();
    delayedClose.complete(null);
    assertThat(closeFuture).succeedsWithin(TIMEOUT);
  }

  @Test
  void shouldFailAcquirePromptlyWhenVerificationThrowsAndCloseIsStalled() {
    // given
    final var firstStore = mock(BackupStore.class);
    final var delayedClose = new CompletableFuture<Void>();
    when(firstStore.verifyConnection()).thenThrow(new IllegalStateException("sync-boom"));
    when(firstStore.closeAsync()).thenReturn(delayedClose);
    final var tenantStore = newTenantStore(cfg -> firstStore);
    final var cfg = new BackupCfg();
    cfg.setRequired(true);

    // when
    final var firstAcquire = tenantStore.acquire(cfg);
    final var closeFuture = tenantStore.closeAsync();

    // then - acquire fails right away, teardown waits for the delayed cleanup
    assertThat(firstAcquire)
        .failsWithin(TIMEOUT)
        .withThrowableOfType(ExecutionException.class)
        .withMessageContaining("sync-boom");
    verify(firstStore, times(1)).closeAsync();
    assertThat(closeFuture).isNotDone();

    delayedClose.complete(null);
    assertThat(closeFuture).succeedsWithin(TIMEOUT);
  }

  @Test
  void shouldNotBlockAcquireOnStalledReleaseClose() {
    // given
    final var firstStore = mock(BackupStore.class);
    final var secondStore = mock(BackupStore.class);
    final var delayedClose = new CompletableFuture<Void>();
    when(firstStore.closeAsync()).thenReturn(delayedClose);
    when(secondStore.closeAsync()).thenReturn(CompletableFuture.completedFuture(null));
    final var created = new AtomicInteger();
    final var tenantStore =
        newTenantStore(cfg -> created.incrementAndGet() == 1 ? firstStore : secondStore);
    final var cfg = new BackupCfg();
    assertThat(tenantStore.acquire(cfg).join()).isSameAs(firstStore);

    // when - release stalls closing the old store, a later acquire arrives
    final var released = tenantStore.releaseAsync();
    final var reacquired = tenantStore.acquire(cfg);

    // then - a fresh store is created without waiting for the stalled close
    assertThat(released).isNotDone();
    verify(firstStore, times(1)).closeAsync();
    assertThat(reacquired).succeedsWithin(TIMEOUT).isSameAs(secondStore);
    assertThat(created.get()).isEqualTo(2);

    // when
    final var closeFuture = tenantStore.closeAsync();

    // then - terminal close still waits for the stalled release
    verify(secondStore, times(1)).closeAsync();
    assertThat(closeFuture).isNotDone();
    delayedClose.complete(null);
    assertThat(released).succeedsWithin(TIMEOUT);
    assertThat(closeFuture).succeedsWithin(TIMEOUT);
  }

  @Test
  void shouldNotFailAcquireWhenReleaseCloseFails() {
    // given
    final var firstStore = mock(BackupStore.class);
    final var secondStore = mock(BackupStore.class);
    when(firstStore.closeAsync())
        .thenReturn(CompletableFuture.failedFuture(new IllegalStateException("close-boom")));
    when(secondStore.closeAsync()).thenReturn(CompletableFuture.completedFuture(null));
    final var created = new AtomicInteger();
    final var tenantStore =
        newTenantStore(cfg -> created.incrementAndGet() == 1 ? firstStore : secondStore);
    final var cfg = new BackupCfg();
    assertThat(tenantStore.acquire(cfg).join()).isSameAs(firstStore);

    // when
    final var released = tenantStore.releaseAsync();
    final var reacquired = tenantStore.acquire(cfg);

    // then - only the release reports the close failure
    assertThat(released)
        .failsWithin(TIMEOUT)
        .withThrowableOfType(ExecutionException.class)
        .withMessageContaining("close-boom");
    assertThat(reacquired).succeedsWithin(TIMEOUT).isSameAs(secondStore);
    assertThat(tenantStore.closeAsync()).succeedsWithin(TIMEOUT);
    verify(secondStore, times(1)).closeAsync();
  }

  @Test
  void shouldDiscardPendingInitStoreWhenReleasedDuringColdStartVerification() {
    // given
    final var firstStore = mock(BackupStore.class);
    final var secondStore = mock(BackupStore.class);
    final var verifyFuture = new CompletableFuture<Void>();
    when(firstStore.verifyConnection()).thenReturn(verifyFuture);
    when(firstStore.closeAsync()).thenReturn(CompletableFuture.completedFuture(null));
    when(secondStore.verifyConnection()).thenReturn(CompletableFuture.completedFuture(null));
    when(secondStore.closeAsync()).thenReturn(CompletableFuture.completedFuture(null));
    final var created = new AtomicInteger();
    final var tenantStore =
        newTenantStore(cfg -> created.incrementAndGet() == 1 ? firstStore : secondStore);
    final var cfg = new BackupCfg();
    cfg.setRequired(true);

    // when - release bumps generation while verifyConnection() is pending
    final var firstAcquire = tenantStore.acquire(cfg);
    final var releaseFuture = tenantStore.releaseAsync();
    assertThat(firstAcquire).isNotDone();
    assertThat(releaseFuture).isNotDone();
    verifyFuture.complete(null);

    // then - stale acquire fails, firstStore closes, subsequent acquire creates secondStore
    assertThat(releaseFuture).succeedsWithin(TIMEOUT);
    assertThat(firstAcquire)
        .failsWithin(TIMEOUT)
        .withThrowableOfType(ExecutionException.class)
        .withCauseInstanceOf(IllegalStateException.class)
        .withMessageContaining("Tenant backup store was released during initialization.");
    verify(firstStore, times(1)).closeAsync();
    assertThat(tenantStore.acquire(cfg)).succeedsWithin(TIMEOUT).isSameAs(secondStore);
    assertThat(created.get()).isEqualTo(2);
    assertThat(tenantStore.closeAsync()).succeedsWithin(TIMEOUT);
    verify(secondStore, times(1)).closeAsync();
  }

  @Test
  void
      shouldCloseReleasedPendingInitStoreExactlyOnceWhenStoreIsClosedBeforeVerificationCompletes() {
    // given
    final var store = mock(BackupStore.class);
    final var verifyFuture = new CompletableFuture<Void>();
    when(store.verifyConnection()).thenReturn(verifyFuture);
    when(store.closeAsync()).thenReturn(CompletableFuture.completedFuture(null));
    final var tenantStore = newTenantStore(cfg -> store);
    final var cfg = new BackupCfg();
    cfg.setRequired(true);

    // when - release and then close while verifyConnection() is pending
    final var acquireFuture = tenantStore.acquire(cfg);
    final var releaseFuture = tenantStore.releaseAsync();
    final var closeFuture = tenantStore.closeAsync();
    verifyFuture.complete(null);

    // then - stale store is closed exactly once and never handed out
    assertThat(releaseFuture).succeedsWithin(TIMEOUT);
    assertThat(closeFuture).succeedsWithin(TIMEOUT);
    assertThat(acquireFuture)
        .failsWithin(TIMEOUT)
        .withThrowableOfType(ExecutionException.class)
        .withCauseInstanceOf(IllegalStateException.class);
    verify(store, times(1)).closeAsync();
  }

  @Test
  void shouldCloseStoreOnlyAfterOperationsOfClosedPartitionHandleFinish() {
    // given - a partition handle with an in-flight write on a draining tenant store
    final var shared = mock(BackupStore.class);
    when(shared.closeAsync()).thenReturn(CompletableFuture.completedFuture(null));
    final var inFlightMetadata = new CompletableFuture<Void>();
    when(shared.storeBackupMetadata(1, new byte[] {1})).thenReturn(inFlightMetadata);
    final var tenantStore = newTenantStore(cfg -> new DrainingBackupStore(shared));
    final var scoped =
        tenantStore.openPartitionHandle(1, tenantStore.acquire(new BackupCfg()).join());
    final var metadataFuture = scoped.storeBackupMetadata(1, new byte[] {1});

    // when - the partition steps down and the tenant closes its store
    assertThat(scoped.closeAsync()).isCompleted();
    final var closed = tenantStore.closeAsync();

    // then - the client stays open until the in-flight write finishes
    assertThat(closed).isNotDone();
    assertThat(metadataFuture).isNotDone();
    verify(shared, never()).closeAsync();

    // when
    inFlightMetadata.complete(null);

    // then
    assertThat(closed).succeedsWithin(TIMEOUT);
    assertThat(metadataFuture).isCompleted();
    verify(shared, times(1)).closeAsync();
  }

  @Test
  void shouldAwaitOnlyInFlightSavesOfTheGivenPartition() {
    // given - partitions 1 and 2 each have a save in flight
    final var shared = mock(BackupStore.class);
    final var partition1Backup = mock(Backup.class);
    final var partition2Backup = mock(Backup.class);
    final var partition1Save = new CompletableFuture<Void>();
    when(shared.save(partition1Backup)).thenReturn(partition1Save);
    when(shared.save(partition2Backup)).thenReturn(new CompletableFuture<>());
    final var tenantStore = newTenantStore(cfg -> shared);
    final var store = tenantStore.acquire(new BackupCfg()).join();
    final var partition1 = tenantStore.openPartitionHandle(1, store);
    final var partition2 = tenantStore.openPartitionHandle(2, store);
    partition1.save(partition1Backup);
    partition2.save(partition2Backup);
    // a role change does not wait for the save
    assertThat(partition1.closeAsync()).isCompleted();

    // when
    final var partition1SavesFinished = tenantStore.awaitSaves(1);

    // then
    assertThat(partition1SavesFinished).isNotDone();

    // when
    partition1Save.complete(null);

    // then - partition 2's save is still running
    assertThat(partition1SavesFinished).succeedsWithin(TIMEOUT);
  }

  @Test
  void shouldStopAwaitingSavesOfPartitionAfterTimeout() {
    // given
    final var shared = mock(BackupStore.class);
    when(shared.save(any())).thenReturn(new CompletableFuture<>());
    final var tenantStore = newTenantStore(cfg -> shared);
    final var partition =
        tenantStore.openPartitionHandle(1, tenantStore.acquire(new BackupCfg()).join());
    partition.save(mock(Backup.class));

    // when
    final var savesFinished = tenantStore.awaitSaves(1, Duration.ofMillis(50));

    // then
    assertThat(savesFinished).succeedsWithin(TIMEOUT);
  }

  private static TenantBackupStore newTenantStore(
      final Function<BackupCfg, @Nullable BackupStore> storeFactory) {
    return new TenantBackupStore(storeFactory, Runnable::run);
  }

  private static void awaitUninterruptibly(final CountDownLatch latch) {
    try {
      latch.await();
    } catch (final InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  }
}

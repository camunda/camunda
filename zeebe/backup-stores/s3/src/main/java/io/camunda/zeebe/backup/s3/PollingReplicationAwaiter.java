/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.backup.s3;

import io.camunda.zeebe.backup.api.BackupStatus;
import io.camunda.zeebe.backup.api.BackupStatusCode;
import io.camunda.zeebe.backup.common.BackupStatusImpl;
import io.camunda.zeebe.backup.s3.S3BackupStoreException.BackupReplicationFailed;
import io.camunda.zeebe.backup.s3.S3BackupStoreException.BackupReplicationTimedOut;
import java.time.Duration;
import java.time.Instant;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.Iterator;
import java.util.Optional;
import java.util.PriorityQueue;
import java.util.Queue;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import software.amazon.awssdk.services.s3.S3AsyncClient;
import software.amazon.awssdk.services.s3.model.HeadObjectResponse;
import software.amazon.awssdk.services.s3.model.ReplicationStatus;

/**
 * Waits until objects have been replicated by the bucket's own replication (S3 replication or MinIO
 * bucket replication), as reported by the {@code x-amz-replication-status} of each object on the
 * source bucket. Replication itself stays asynchronous and is managed by the object store; this
 * only observes it.
 *
 * <p>Polling never blocks a thread: each round issues HEAD requests for the objects that are still
 * pending, a bounded number at a time, and schedules the next round on a delayed executor.
 */
final class PollingReplicationAwaiter implements ReplicationAwaiter {

  private static final Logger LOG = LoggerFactory.getLogger(PollingReplicationAwaiter.class);
  private static final int MAX_KEYS_IN_MESSAGE = 10;
  // Time given to the single check made when the deadline has already passed
  private static final Duration FINAL_CHECK_GRACE = Duration.ofSeconds(5);

  private final S3AsyncClient client;
  private final Executor executor;
  private final String bucketName;
  private final Duration pollInterval;
  private final Duration timeout;
  private final int maxInFlight;
  // Guarded by ready. One queue entry per active round, not per key or sleeping wait.
  private final Queue<ReplicationWait> ready =
      new PriorityQueue<>(Comparator.comparingLong(wait -> wait.arrival));
  private long nextArrival;
  private final Set<ReplicationWait> active = new HashSet<>();
  private boolean closed;
  private int inFlight;

  PollingReplicationAwaiter(
      final S3AsyncClient client, final S3BackupConfig config, final Executor executor) {
    this.executor = executor;
    this.client = client;
    bucketName = config.bucketName();
    pollInterval = config.replicationPollInterval();
    timeout = config.replicationTimeout();
    // Same share of the connection pool as uploads, see FileSetManager
    maxInFlight = Math.max(1, config.maxConcurrentConnections() / 2);
  }

  @Override
  public void close() {
    final Set<ReplicationWait> waits;
    synchronized (ready) {
      closed = true;
      waits = Set.copyOf(active);
    }
    waits.forEach(wait -> wait.result.cancel(false));
  }

  @Override
  public Instant deadline() {
    return Instant.now().plus(timeout);
  }

  /**
   * Completes once every given object reports that it was replicated. Completes exceptionally with
   * {@link BackupReplicationFailed} as soon as one object reports a failed replication or no
   * replication status, and with {@link BackupReplicationTimedOut} if some objects are still
   * pending at the deadline.
   */
  @Override
  public CompletableFuture<Void> awaitReplication(
      final Collection<String> keys, final Instant deadline) {
    final var startedAt = Instant.now();
    final int keyCount = keys.size();
    LOG.debug("Waiting for replication of {} objects in bucket {}", keyCount, bucketName);
    final var wait = new ReplicationWait(keys).start(deadline);
    // log from a side stage, so that cancelling the returned future reaches the wait itself
    wait.thenRun(
        () ->
            LOG.debug(
                "Replication of {} objects completed after {}",
                keyCount,
                Duration.between(startedAt, Instant.now())));
    return wait;
  }

  /**
   * A completed manifest is reported by its own replication status: in progress while it is
   * pending, failed if its replication failed. The backup only counts as completed once the replica
   * site has its completed manifest too. Manifests without a replication status, for example ones
   * written before replication was set up, are reported as they are.
   */
  @Override
  public BackupStatus reportedStatus(
      final BackupStatus status, final Optional<ReplicationStatus> replicationStatus) {
    if (status.statusCode() != BackupStatusCode.COMPLETED) {
      return status;
    }
    return switch (ReplicationState.classify(replicationStatus)) {
      case REPLICATED, UNTRACKED -> status;
      case PENDING -> withStatus(status, BackupStatusCode.IN_PROGRESS, Optional.empty());
      case FAILED ->
          withStatus(
              status,
              BackupStatusCode.FAILED,
              Optional.of("The backup's manifest failed to replicate to the replica site."));
    };
  }

  private static BackupStatus withStatus(
      final BackupStatus status,
      final BackupStatusCode statusCode,
      final Optional<String> failureReason) {
    return new BackupStatusImpl(
        status.id(),
        status.descriptor(),
        statusCode,
        failureReason,
        status.created(),
        status.lastModified());
  }

  private BackupReplicationFailed replicationFailed(final String key) {
    return new BackupReplicationFailed(
        "Replication of object '%s' in bucket '%s' failed.".formatted(key, bucketName));
  }

  private BackupReplicationFailed notTracked(final String key) {
    return new BackupReplicationFailed(
        ("Object '%s' in bucket '%s' has no replication status. Check that the bucket's "
                + "replication rules cover all backup objects.")
            .formatted(key, bucketName));
  }

  private static Duration max(final Duration a, final Duration b) {
    return a.compareTo(b) >= 0 ? a : b;
  }

  private BackupReplicationTimedOut timedOut(final Set<String> pending) {
    final var sample = pending.stream().sorted().limit(MAX_KEYS_IN_MESSAGE).toList();
    return new BackupReplicationTimedOut(
        "Timed out after %s waiting for replication of %d objects in bucket '%s', for example %s"
            .formatted(timeout, pending.size(), bucketName, sample));
  }

  /**
   * Drain the oldest ready round first. A wait yields its slots between polls but keeps its
   * original place when it becomes ready again. Never call the SDK under the queue lock.
   */
  private void dispatch() {
    while (true) {
      final ReplicationWait wait;
      final String key;
      synchronized (ready) {
        if (closed || inFlight == maxInFlight || ready.isEmpty()) {
          return;
        }
        wait = ready.element();
        if (wait.result.isDone()) {
          ready.remove();
          continue;
        }
        key = wait.keys.next();
        if (!wait.keys.hasNext()) {
          ready.remove();
        }
        inFlight++;
      }
      wait.check(key);
    }
  }

  private final class ReplicationWait {
    private final CompletableFuture<Void> result = new CompletableFuture<>();
    private final Set<String> notReplicated = ConcurrentHashMap.newKeySet();
    private final Set<CompletableFuture<HeadObjectResponse>> outstandingRequests =
        ConcurrentHashMap.newKeySet();
    private final AtomicInteger remaining = new AtomicInteger();
    private long arrival;
    private Iterator<String> keys = Collections.emptyIterator();

    private ReplicationWait(final Collection<String> keys) {
      notReplicated.addAll(keys);
    }

    private CompletableFuture<Void> start(final Instant deadline) {
      final var now = Instant.now();
      // If the deadline has already passed, check once more instead of failing without looking:
      // the manifest's wait shares the deadline of the contents and may start right at it.
      final var enforcedDeadline =
          deadline.isAfter(now) ? deadline : now.plus(max(pollInterval, FINAL_CHECK_GRACE));
      synchronized (ready) {
        if (closed) {
          return CompletableFuture.failedFuture(
              new IllegalStateException("S3 backup store closed"));
        }
        arrival = nextArrival++;
        active.add(this);
      }
      result.whenComplete(
          (ignored, error) -> {
            synchronized (ready) {
              active.remove(this);
              ready.remove(this);
            }
            outstandingRequests.forEach(r -> r.cancel(true));
          });
      round();
      final var untilDeadline =
          max(Duration.between(Instant.now(), enforcedDeadline), Duration.ZERO);
      // The deadline also covers time in the queue and outstanding requests.
      final var wait =
          result
              .orTimeout(untilDeadline.toNanos(), TimeUnit.NANOSECONDS)
              .exceptionallyCompose(
                  error ->
                      CompletableFuture.failedFuture(
                          error instanceof TimeoutException
                              ? timedOut(Set.copyOf(notReplicated))
                              : error));
      // a dependent stage does not cancel its source, so end the wait when the caller cancels
      wait.whenComplete(
          (ignored, error) -> {
            if (error instanceof CancellationException) {
              result.cancel(false);
            }
          });
      return wait;
    }

    private void round() {
      if (notReplicated.isEmpty()) {
        result.complete(null);
        return;
      }
      synchronized (ready) {
        if (result.isDone()) {
          return;
        }
        remaining.set(notReplicated.size());
        keys = notReplicated.iterator();
        ready.add(this);
      }
      dispatch();
    }

    private CompletableFuture<HeadObjectResponse> head(final String key) {
      try {
        return client.headObject(req -> req.bucket(bucketName).key(key));
      } catch (final RuntimeException e) {
        return CompletableFuture.failedFuture(e);
      }
    }

    private void check(final String key) {
      final var request = head(key);
      outstandingRequests.add(request);
      // Timeout cleanup cancels HEADs on the JVM timer thread. Never dispatch SDK calls there.
      request.whenCompleteAsync(
          (response, error) -> {
            outstandingRequests.remove(request);
            synchronized (ready) {
              inFlight--;
            }
            if (error != null) {
              result.completeExceptionally(error);
            } else {
              checked(key, Optional.ofNullable(response.replicationStatus()));
            }
            dispatch();
          },
          executor);
      if (result.isDone()) {
        request.cancel(true);
      }
    }

    private void checked(final String key, final Optional<ReplicationStatus> status) {
      final var state = ReplicationState.classify(status);
      if (state == ReplicationState.FAILED) {
        result.completeExceptionally(replicationFailed(key));
      } else if (state == ReplicationState.UNTRACKED) {
        result.completeExceptionally(notTracked(key));
      } else if (state == ReplicationState.REPLICATED) {
        notReplicated.remove(key);
      }
      if (remaining.decrementAndGet() == 0 && !result.isDone()) {
        if (notReplicated.isEmpty()) {
          result.complete(null);
        } else {
          CompletableFuture.delayedExecutor(pollInterval.toNanos(), TimeUnit.NANOSECONDS, executor)
              .execute(this::round);
        }
      }
    }
  }
}

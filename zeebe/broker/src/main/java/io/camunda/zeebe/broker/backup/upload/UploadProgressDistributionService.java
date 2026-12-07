/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.broker.backup.upload;

import io.atomix.raft.RaftServer.Role;
import io.camunda.cluster.PartitionId;
import io.camunda.zeebe.backup.upload.UploadProgress;
import io.camunda.zeebe.backup.upload.UploadedPosition;
import io.camunda.zeebe.broker.system.partitions.PartitionMessagingService;
import io.camunda.zeebe.scheduler.Actor;
import io.camunda.zeebe.scheduler.ScheduledTimer;
import io.camunda.zeebe.util.logging.ThrottledLogger;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.time.Duration;
import java.util.Objects;
import java.util.function.LongSupplier;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * One-shot per-role actor replicating a partition's {@link UploadProgress} from the leader to
 * follower replicas over {@link PartitionMessagingService}.
 *
 * <p>On {@link Role#LEADER}, exposes {@link #broadcast(UploadedPosition)} and periodically
 * re-broadcasts the latest known progress so restarted or catching-up followers converge even when
 * no new log entries are arriving. On non-leader roles ({@link Role#FOLLOWER} / {@link
 * Role#CANDIDATE}), subscribes to the tenant- and partition-scoped subject, ignores broadcasts from
 * stale Raft terms, and persists received progress monotonically to {@link UploadProgress} on its
 * own I/O-bound actor thread.
 */
public final class UploadProgressDistributionService extends Actor
    implements UploadProgressBroadcaster {

  public static final Duration DEFAULT_DISTRIBUTION_INTERVAL = Duration.ofSeconds(10);
  public static final Duration MIN_DISTRIBUTION_INTERVAL = Duration.ofMillis(1);

  private static final Logger LOG =
      LoggerFactory.getLogger(UploadProgressDistributionService.class);
  private static final String SUBJECT_FORMAT = "backup-upload-progress-%s-%d";

  private final Logger throttledWarn = new ThrottledLogger(LOG, Duration.ofSeconds(30));
  private final PartitionId partitionId;
  private final String subject;
  private final long term;
  private final @Nullable LongSupplier currentTermSupplier;
  private final Role role;
  private final UploadProgress uploadProgress;
  private final PartitionMessagingService messagingService;
  private final Duration distributionInterval;

  private long highestSeenTerm;
  private @Nullable ScheduledTimer broadcastTimer;
  private boolean subscribed;

  public UploadProgressDistributionService(
      final PartitionId partitionId,
      final long term,
      final Role role,
      final UploadProgress uploadProgress,
      final PartitionMessagingService messagingService,
      final Duration distributionInterval) {
    this(partitionId, term, null, role, uploadProgress, messagingService, distributionInterval);
  }

  public UploadProgressDistributionService(
      final PartitionId partitionId,
      final long term,
      final @Nullable LongSupplier currentTermSupplier,
      final Role role,
      final UploadProgress uploadProgress,
      final PartitionMessagingService messagingService,
      final Duration distributionInterval) {
    super("UploadProgressDistribution", Objects.requireNonNull(partitionId, "partitionId"));
    if (term < 0L) {
      throw new IllegalArgumentException("Expected term >= 0, got " + term);
    }
    Objects.requireNonNull(role, "role");
    Objects.requireNonNull(uploadProgress, "uploadProgress");
    Objects.requireNonNull(messagingService, "messagingService");
    Objects.requireNonNull(distributionInterval, "distributionInterval");
    if (distributionInterval.isNegative() || distributionInterval.isZero()) {
      throw new IllegalArgumentException(
          "Expected positive distributionInterval, got " + distributionInterval);
    }
    this.partitionId = partitionId;
    subject = subjectFor(partitionId);
    this.term = term;
    this.currentTermSupplier = currentTermSupplier;
    this.role = role;
    this.uploadProgress = uploadProgress;
    this.messagingService = messagingService;
    this.distributionInterval = clampDistributionInterval(distributionInterval);
    highestSeenTerm = term;
  }

  /**
   * Returns the physical-tenant- and partition-scoped messaging subject so partitions with the same
   * numeric ID across different physical tenants never collide.
   */
  public static String subjectFor(final PartitionId partitionId) {
    Objects.requireNonNull(partitionId, "partitionId");
    return SUBJECT_FORMAT.formatted(partitionId.group(), partitionId.number());
  }

  /**
   * Computes the leader periodic re-broadcast interval, clamped to {@code [1ms, 10s]} so
   * sub-millisecond upload intervals never truncate to a zero-millisecond tight timer loop.
   */
  public static Duration distributionIntervalFor(final Duration logUploadInterval) {
    Objects.requireNonNull(logUploadInterval, "logUploadInterval");
    return clampDistributionInterval(
        logUploadInterval.compareTo(DEFAULT_DISTRIBUTION_INTERVAL) < 0
            ? logUploadInterval
            : DEFAULT_DISTRIBUTION_INTERVAL);
  }

  private static Duration clampDistributionInterval(final Duration interval) {
    return interval.compareTo(MIN_DISTRIBUTION_INTERVAL) < 0 ? MIN_DISTRIBUTION_INTERVAL : interval;
  }

  @Override
  protected void onActorStarted() {
    if (role == Role.LEADER) {
      broadcastCurrent();
      broadcastTimer = actor.runAtFixedRate(distributionInterval, this::broadcastCurrent);
    } else if (role != Role.INACTIVE) {
      messagingService.subscribe(subject, this::onMessageReceived, actor::run);
      subscribed = true;
    }
  }

  @Override
  protected void onActorClosing() {
    if (broadcastTimer != null) {
      broadcastTimer.cancel();
      broadcastTimer = null;
    }
    if (subscribed) {
      messagingService.unsubscribe(subject);
      subscribed = false;
    }
  }

  @Override
  public void broadcast(final UploadedPosition progress) {
    Objects.requireNonNull(progress, "progress");
    if (role != Role.LEADER || actor.isClosed()) {
      return;
    }
    actor.run(() -> sendProgress(progress));
  }

  private void broadcastCurrent() {
    uploadProgress.current().ifPresent(this::sendProgress);
  }

  private void sendProgress(final UploadedPosition progress) {
    final var payload = new UploadProgressMessage(term, progress).encode();
    messagingService.broadcast(subject, payload);
  }

  private void onMessageReceived(final ByteBuffer payload) {
    if (actor.isClosed()) {
      return;
    }
    final var decoded = UploadProgressMessage.decode(payload);
    if (decoded.isEmpty()) {
      throttledWarn.warn(
          "Ignoring malformed upload progress broadcast on partition {}", partitionId);
      return;
    }
    final var message = decoded.get();
    if (currentTermSupplier != null) {
      final long liveTerm = currentTermSupplier.getAsLong();
      if (liveTerm > highestSeenTerm) {
        highestSeenTerm = liveTerm;
      }
    }
    if (message.term() < highestSeenTerm) {
      LOG.debug(
          "Ignoring stale-term upload progress broadcast on partition {} (msgTerm={} < currentTerm={})",
          partitionId,
          message.term(),
          highestSeenTerm);
      return;
    }
    if (message.term() > highestSeenTerm) {
      highestSeenTerm = message.term();
    }
    try {
      uploadProgress.advance(message.progress());
    } catch (final UncheckedIOException e) {
      throttledWarn.warn(
          "Failed to persist replicated upload progress on partition {}", partitionId, e);
    }
  }
}

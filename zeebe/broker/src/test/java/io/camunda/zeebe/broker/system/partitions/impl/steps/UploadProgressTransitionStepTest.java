/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.broker.system.partitions.impl.steps;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.atomix.raft.RaftServer.Role;
import io.atomix.raft.partition.RaftPartition;
import io.camunda.zeebe.backup.upload.FileUploadProgress;
import io.camunda.zeebe.backup.upload.UploadProgress;
import io.camunda.zeebe.backup.upload.UploadedPosition;
import io.camunda.zeebe.broker.backup.upload.UploadProgressDistributionService;
import io.camunda.zeebe.broker.backup.upload.UploadProgressMessage;
import io.camunda.zeebe.broker.system.configuration.BrokerCfg;
import io.camunda.zeebe.broker.system.partitions.PartitionMessagingService;
import io.camunda.zeebe.broker.system.partitions.TestPartitionTransitionContext;
import io.camunda.zeebe.scheduler.testing.ActorSchedulerExtension;
import java.nio.ByteBuffer;
import java.nio.file.Path;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.function.Consumer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;

final class UploadProgressTransitionStepTest {

  @RegisterExtension
  private final ActorSchedulerExtension actorScheduler = new ActorSchedulerExtension();

  private final UploadProgressTransitionStep step = new UploadProgressTransitionStep();
  private TestPartitionTransitionContext context;
  private PartitionMessagingService messagingService;

  @BeforeEach
  void setUp(@TempDir final Path dir) {
    context = new TestPartitionTransitionContext();
    context.setActorSchedulingService(actorScheduler.get());
    messagingService = mock(PartitionMessagingService.class);
    context.setMessagingService(messagingService);
    context.setUploadProgress(FileUploadProgress.open(dir));
  }

  @AfterEach
  void tearDown() {
    final var service = context.getUploadProgressDistributionService();
    if (service != null) {
      service.closeAsync().join();
    }
  }

  @Test
  void shouldFenceOnDemandUploadsWithoutDistributingProgress() {
    // given
    final var cfg = new BrokerCfg();
    cfg.getData().getBackup().setLogUploadInterval(null);
    context.setBrokerCfg(cfg);

    final var progress = context.getUploadProgress();
    final var previousGeneration = progress.generation();
    final var upload = UploadedPosition.of("history", 3, 30, true);
    progress.reset(upload);

    // when
    step.prepareTransition(context, 1L, Role.LEADER).join();
    step.transitionTo(context, 1L, Role.LEADER).join();

    // then
    assertThat(context.getUploadProgressDistributionService()).isNull();
    assertThat(progress.verified()).isEmpty();
    assertThat(progress.resetIfClearedAt(upload, progress.clearedAtPosition(), previousGeneration))
        .isFalse();
  }

  @Test
  void shouldInstallFreshServicePerTransitionPreservingUploadProgress() {
    // given
    final var cfg = new BrokerCfg();
    cfg.getData().getBackup().setLogUploadInterval(Duration.ofSeconds(5));
    context.setBrokerCfg(cfg);
    final var initial = UploadedPosition.of("hist-1", 7, 70, true);
    // The previous leader may still have used the old bucket during a rolling restart.
    context.getUploadProgress().applyReplicated(initial, UploadProgress.NO_CLEAR_POSITION);
    assertThat(context.getUploadProgress().verified()).contains(initial);

    // when - transition to LEADER
    step.prepareTransition(context, 1L, Role.LEADER).join();
    step.transitionTo(context, 1L, Role.LEADER).join();

    // then
    final UploadProgressDistributionService leaderService =
        context.getUploadProgressDistributionService();
    assertThat(leaderService).isNotNull();
    assertThat(context.getUploadProgressBroadcaster()).isSameAs(leaderService);
    assertThat(context.getUploadProgress().current()).contains(initial);
    assertThat(context.getUploadProgress().verified()).isEmpty();
    context.getUploadProgress().reset(initial);

    // when - transition LEADER -> FOLLOWER
    step.prepareTransition(context, 2L, Role.FOLLOWER).join();
    assertThat(context.getUploadProgressDistributionService()).isNull();
    assertThat(context.getUploadProgressBroadcaster()).isNotSameAs(leaderService);
    step.transitionTo(context, 2L, Role.FOLLOWER).join();

    // then - fresh service installed, UploadProgress preserved
    final UploadProgressDistributionService followerService =
        context.getUploadProgressDistributionService();
    assertThat(followerService).isNotNull().isNotSameAs(leaderService);
    assertThat(context.getUploadProgress().verified()).isEmpty();
    assertThat(context.getUploadProgress().current()).contains(initial);

    // when - transition FOLLOWER -> CANDIDATE -> INACTIVE
    step.prepareTransition(context, 3L, Role.CANDIDATE).join();
    step.transitionTo(context, 3L, Role.CANDIDATE).join();
    final var candidateService = context.getUploadProgressDistributionService();
    step.prepareTransition(context, 4L, Role.INACTIVE).join();
    step.transitionTo(context, 4L, Role.INACTIVE).join();

    // then - fresh candidate service created and torn down cleanly on INACTIVE
    assertThat(candidateService).isNotNull().isNotSameAs(followerService);
    assertThat(context.getUploadProgressDistributionService()).isNull();
    assertThat(context.getUploadProgress().current()).contains(initial);
  }

  @Test
  void shouldRejectBroadcastsBelowLiveRaftTermWhenItExceedsTransitionTerm() {
    // given - transition term 2 but the live Raft term has already advanced to 5
    installFollower(2L, 5L);
    final var delivery = captureSubscription();

    // when / then - terms below the live Raft term are rejected, the live term is accepted
    deliver(delivery, 2L, UploadedPosition.of("hist-1", 1, 10, true));
    assertThat(context.getUploadProgress().current()).isEmpty();
    deliver(delivery, 4L, UploadedPosition.of("hist-1", 2, 20, true));
    assertThat(context.getUploadProgress().current()).isEmpty();
    final var accepted = UploadedPosition.of("hist-1", 3, 30, true);
    deliver(delivery, 5L, accepted);
    assertThat(context.getUploadProgress().verified()).contains(accepted);
    // No message follows the live term change: reads must invalidate the old broadcast anyway.
    when(context.getRaftPartition().term()).thenReturn(6L);
    assertThat(context.getUploadProgress().verified()).isEmpty();
  }

  @Test
  void shouldRejectBroadcastsBelowTransitionTermWhenLiveRaftTermIsLower() {
    // given - transition term 5 while the live Raft term still reports 2
    installFollower(5L, 2L);
    final var delivery = captureSubscription();

    // when / then - terms below the transition term are rejected, the transition term is accepted
    deliver(delivery, 3L, UploadedPosition.of("hist-1", 1, 10, true));
    assertThat(context.getUploadProgress().current()).isEmpty();
    final var accepted = UploadedPosition.of("hist-1", 2, 20, true);
    deliver(delivery, 5L, accepted);
    assertThat(context.getUploadProgress().current()).contains(accepted);
  }

  private void installFollower(final long transitionTerm, final long raftTerm) {
    final var cfg = new BrokerCfg();
    cfg.getData().getBackup().setLogUploadInterval(Duration.ofSeconds(5));
    context.setBrokerCfg(cfg);
    final var raftPartition = mock(RaftPartition.class);
    when(raftPartition.term()).thenReturn(raftTerm);
    context.setRaftPartition(raftPartition);

    step.prepareTransition(context, transitionTerm, Role.FOLLOWER).join();
    step.transitionTo(context, transitionTerm, Role.FOLLOWER).join();
  }

  private MessageDelivery captureSubscription() {
    final var subject = UploadProgressDistributionService.subjectFor(context.partitionId());
    final ArgumentCaptor<Consumer<ByteBuffer>> consumer = ArgumentCaptor.captor();
    final ArgumentCaptor<Executor> executor = ArgumentCaptor.captor();
    verify(messagingService, timeout(5000))
        .subscribe(eq(subject), consumer.capture(), executor.capture());
    return new MessageDelivery(consumer.getValue(), executor.getValue());
  }

  /** Delivers on the service actor and waits until the message has been fully processed. */
  private static void deliver(
      final MessageDelivery delivery, final long term, final UploadedPosition progress) {
    final var payload =
        new UploadProgressMessage(term, UploadProgress.NO_CLEAR_POSITION, progress).encode();
    final var processed = new CompletableFuture<Void>();
    delivery.executor().execute(() -> delivery.consumer().accept(payload));
    delivery.executor().execute(() -> processed.complete(null));
    processed.join();
  }

  private record MessageDelivery(Consumer<ByteBuffer> consumer, Executor executor) {}
}

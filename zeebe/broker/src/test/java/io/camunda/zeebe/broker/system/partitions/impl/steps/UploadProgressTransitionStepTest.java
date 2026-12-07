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

import io.atomix.raft.RaftServer.Role;
import io.camunda.zeebe.backup.upload.FileUploadProgress;
import io.camunda.zeebe.backup.upload.UploadedPosition;
import io.camunda.zeebe.broker.backup.upload.UploadProgressDistributionService;
import io.camunda.zeebe.broker.system.configuration.BrokerCfg;
import io.camunda.zeebe.broker.system.partitions.PartitionMessagingService;
import io.camunda.zeebe.broker.system.partitions.TestPartitionTransitionContext;
import io.camunda.zeebe.scheduler.testing.ActorSchedulerExtension;
import java.nio.file.Path;
import java.time.Duration;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.api.io.TempDir;

final class UploadProgressTransitionStepTest {

  @RegisterExtension
  private final ActorSchedulerExtension actorScheduler = new ActorSchedulerExtension();

  private final UploadProgressTransitionStep step = new UploadProgressTransitionStep();
  private TestPartitionTransitionContext context;

  @BeforeEach
  void setUp(@TempDir final Path dir) {
    context = new TestPartitionTransitionContext();
    context.setActorSchedulingService(actorScheduler.get());
    context.setMessagingService(mock(PartitionMessagingService.class));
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
  void shouldBeNoOpWhenLogUploadIntervalIsDisabled() {
    // given
    final var cfg = new BrokerCfg();
    cfg.getData().getBackup().setLogUploadInterval(null);
    context.setBrokerCfg(cfg);

    // when
    step.prepareTransition(context, 1L, Role.LEADER).join();
    step.transitionTo(context, 1L, Role.LEADER).join();

    // then
    assertThat(context.getUploadProgressDistributionService()).isNull();
  }

  @Test
  void shouldInstallFreshServicePerTransitionPreservingUploadProgress() {
    // given
    final var cfg = new BrokerCfg();
    cfg.getData().getBackup().setLogUploadInterval(Duration.ofSeconds(5));
    context.setBrokerCfg(cfg);
    final var initial = UploadedPosition.of("hist-1", 7, 70, true);
    context.getUploadProgress().advance(initial);

    // when - transition to LEADER
    step.prepareTransition(context, 1L, Role.LEADER).join();
    step.transitionTo(context, 1L, Role.LEADER).join();

    // then
    final UploadProgressDistributionService leaderService =
        context.getUploadProgressDistributionService();
    assertThat(leaderService).isNotNull();
    assertThat(context.getUploadProgressBroadcaster()).isSameAs(leaderService);

    // when - transition LEADER -> FOLLOWER
    step.prepareTransition(context, 2L, Role.FOLLOWER).join();
    assertThat(context.getUploadProgressDistributionService()).isNull();
    assertThat(context.getUploadProgressBroadcaster()).isNotSameAs(leaderService);
    step.transitionTo(context, 2L, Role.FOLLOWER).join();

    // then - fresh service installed, broadcaster cleared, UploadProgress preserved
    final UploadProgressDistributionService followerService =
        context.getUploadProgressDistributionService();
    assertThat(followerService).isNotNull().isNotSameAs(leaderService);
    assertThat(context.getUploadProgressBroadcaster()).isNotSameAs(followerService);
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
}

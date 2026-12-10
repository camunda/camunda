/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.processing.policy;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

import io.camunda.zeebe.engine.EngineConfiguration;
import io.camunda.zeebe.engine.api.FanoutFactories;
import io.camunda.zeebe.engine.processing.distribution.CommandDistributionBehavior;
import io.camunda.zeebe.engine.processing.policy.hub.HubUpdateScheduler;
import io.camunda.zeebe.engine.processing.streamprocessor.TypedRecordProcessors;
import io.camunda.zeebe.engine.processing.streamprocessor.writers.Writers;
import io.camunda.zeebe.engine.state.immutable.ProcessingState;
import io.camunda.zeebe.engine.state.immutable.ScheduledTaskState;
import io.camunda.zeebe.stream.api.state.KeyGenerator;
import org.junit.jupiter.api.Test;
import org.mockito.Answers;

/**
 * Only a hub-managed physical tenant reads the feed of Hub. Checked on the registration, as a test
 * through the feed could only show that nothing happened within some wait.
 */
final class HubUpdateSchedulerRegistrationTest {

  private static final String TARGET = "physical-tenant";

  @Test
  void shouldNotRegisterTheSchedulerForATenantThatHubDoesNotManage() {
    // given a target, which a tenant may set without being managed
    final var config = new EngineConfiguration().setHubManaged(false).setHubTarget(TARGET);

    // when
    final var processors = addPolicyUpdateProcessors(config);

    // then
    assertThat(processors.getLifecycleListeners()).noneMatch(HubUpdateScheduler.class::isInstance);
  }

  @Test
  void shouldRegisterTheSchedulerForAHubManagedTenant() {
    // given
    final var config = new EngineConfiguration().setHubManaged(true).setHubTarget(TARGET);

    // when
    final var processors = addPolicyUpdateProcessors(config);

    // then
    assertThat(processors.getLifecycleListeners())
        .filteredOn(HubUpdateScheduler.class::isInstance)
        .hasSize(1);
  }

  private static TypedRecordProcessors addPolicyUpdateProcessors(final EngineConfiguration config) {
    final var processors = TypedRecordProcessors.processors();
    PolicyUpdateProcessors.addPolicyUpdateProcessors(
        processors,
        mock(ProcessingState.class, Answers.RETURNS_MOCKS),
        mock(KeyGenerator.class),
        mock(Writers.class, Answers.RETURNS_MOCKS),
        mock(CommandDistributionBehavior.class),
        () -> mock(ScheduledTaskState.class),
        FanoutFactories.NOT_CONNECTED,
        config);
    return processors;
  }
}

/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.processing.hub;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

import io.camunda.zeebe.engine.EngineConfiguration;
import io.camunda.zeebe.engine.api.FanoutFactories;
import io.camunda.zeebe.engine.processing.streamprocessor.TypedRecordProcessors;
import io.camunda.zeebe.engine.state.immutable.ScheduledTaskState;
import org.junit.jupiter.api.Test;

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
    final var processors = addHubProcessors(config);

    // then
    assertThat(processors.getLifecycleListeners()).noneMatch(HubUpdateScheduler.class::isInstance);
  }

  @Test
  void shouldRegisterTheSchedulerForAHubManagedTenant() {
    // given
    final var config = new EngineConfiguration().setHubManaged(true).setHubTarget(TARGET);

    // when
    final var processors = addHubProcessors(config);

    // then
    assertThat(processors.getLifecycleListeners())
        .filteredOn(HubUpdateScheduler.class::isInstance)
        .hasSize(1);
  }

  @SuppressWarnings("unchecked")
  private static TypedRecordProcessors addHubProcessors(final EngineConfiguration config) {
    final var processors = TypedRecordProcessors.processors();
    HubProcessors.addHubProcessors(
        processors,
        () -> mock(ScheduledTaskState.class),
        state -> mock(HubEventHandler.class),
        FanoutFactories.NOT_CONNECTED,
        config);
    return processors;
  }
}

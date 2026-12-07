/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.processing.identity.initialize;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import io.camunda.security.configuration.EngineSecurityConfig;
import io.camunda.zeebe.protocol.Protocol;
import io.camunda.zeebe.stream.api.ReadonlyStreamProcessorContext;
import io.camunda.zeebe.stream.api.scheduling.ProcessingScheduleService;
import io.camunda.zeebe.stream.api.scheduling.Task;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Whether identity setup is started after recovery. Unlike an engine test, checking that nothing is
 * scheduled does not depend on how far the log has been written or exported.
 */
final class IdentitySetupInitializerTest {

  private final ReadonlyStreamProcessorContext context = mock(ReadonlyStreamProcessorContext.class);
  private final ProcessingScheduleService scheduleService = mock(ProcessingScheduleService.class);

  @BeforeEach
  void setUp() {
    when(context.getPartitionId()).thenReturn(Protocol.DEPLOYMENT_PARTITION);
    when(context.getScheduleService()).thenReturn(scheduleService);
  }

  @Test
  void shouldNotStartIdentitySetupOnAHubManagedPhysicalTenant() {
    // given
    final var initializer = initializer(true);

    // when
    initializer.onRecovered(context);

    // then
    verifyNoInteractions(scheduleService);
  }

  @Test
  void shouldStartIdentitySetupOnAPhysicalTenantThatHubDoesNotManage() {
    // given
    final var initializer = initializer(false);

    // when
    initializer.onRecovered(context);

    // then
    verify(scheduleService).runAtAsync(eq(0L), any(Task.class));
  }

  private static IdentitySetupInitializer initializer(final boolean hubManaged) {
    return new IdentitySetupInitializer(
        mock(EngineSecurityConfig.class),
        true,
        hubManaged,
        mock(AuthorizationConfigurer.class),
        mock(TenantConfigurer.class),
        mock(GroupConfigurer.class),
        mock(RoleConfigurer.class));
  }
}

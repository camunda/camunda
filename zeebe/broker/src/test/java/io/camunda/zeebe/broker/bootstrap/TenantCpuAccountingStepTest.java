/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.broker.bootstrap;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockConstruction;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

import io.atomix.cluster.MemberId;
import io.camunda.cluster.PhysicalTenantIds;
import io.camunda.zeebe.broker.partitioning.PhysicalTenantActorSchedulers;
import io.camunda.zeebe.broker.partitioning.PhysicalTenantCpuAccounting;
import io.camunda.zeebe.broker.partitioning.topology.ClusterConfigurationService;
import io.camunda.zeebe.broker.system.CpuAllocationConfiguration;
import io.camunda.zeebe.broker.system.PhysicalTenantContext;
import io.camunda.zeebe.dynamic.config.state.CurrentClusterConfiguration;
import io.camunda.zeebe.scheduler.ConcurrencyControl;
import io.camunda.zeebe.scheduler.cpu.ThreadGroupCpuSampler;
import io.camunda.zeebe.scheduler.future.CompletableActorFuture;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

final class TenantCpuAccountingStepTest {

  private static final Duration SAMPLE_PERIOD = Duration.ofMillis(250);

  private final TenantCpuAccountingStep step = new TenantCpuAccountingStep();
  private final BrokerStartupContext context = mock(BrokerStartupContext.class, RETURNS_DEEP_STUBS);
  private final ConcurrencyControl concurrencyControl = mock(ConcurrencyControl.class);
  private final ClusterConfigurationService configurationService =
      mock(ClusterConfigurationService.class);
  private final PhysicalTenantActorSchedulers schedulers =
      mock(PhysicalTenantActorSchedulers.class);

  @Test
  void shouldSkipStartupWhenAccountingIsDisabled() {
    // given
    doReturn(CpuAllocationConfiguration.disabled()).when(context).getCpuAllocationConfiguration();
    final var started = new CompletableActorFuture<BrokerStartupContext>();

    // when
    step.startupInternal(context, concurrencyControl, started);

    // then
    assertThat(started.join(0, TimeUnit.SECONDS)).isSameAs(context);
    verify(context).getCpuAllocationConfiguration();
    verifyNoMoreInteractions(context);
  }

  @Test
  void shouldStartAccountingAndDetachItOnShutdown() {
    // given
    configureAccounting();
    final var started = new CompletableActorFuture<BrokerStartupContext>();
    final var stopped = new CompletableActorFuture<BrokerStartupContext>();

    try (final var samplers =
        mockConstruction(
            ThreadGroupCpuSampler.class,
            (mock, construction) ->
                assertThat(construction.arguments().getFirst()).isEqualTo(SAMPLE_PERIOD))) {
      // when
      step.startupInternal(context, concurrencyControl, started);

      // then
      final var captor = ArgumentCaptor.forClass(PhysicalTenantCpuAccounting.class);
      verify(context).setPhysicalTenantCpuAccounting(captor.capture());
      final var accounting = captor.getValue();
      final var sampler = samplers.constructed().getFirst();
      assertThat(started.join(0, TimeUnit.SECONDS)).isSameAs(context);
      verify(configurationService).addUpdateListener(accounting);
      verify(schedulers).setPoolListener(accounting);
      verify(sampler).start();

      // when
      when(context.getPhysicalTenantCpuAccounting()).thenReturn(accounting);
      step.shutdownInternal(context, concurrencyControl, stopped);

      // then
      assertThat(stopped.join(0, TimeUnit.SECONDS)).isSameAs(context);
      verify(configurationService).removeUpdateListener(accounting);
      verify(schedulers).clearPoolListener(accounting);
      verify(context).setPhysicalTenantCpuAccounting(null);
      verify(sampler).close();
    }
  }

  @Test
  void shouldDetachAccountingWhenPoolListenerRegistrationFails() {
    // given
    configureAccounting();
    final var failure = new IllegalStateException("Pool listener could not be attached");
    doThrow(failure).when(schedulers).setPoolListener(any());
    final var started = new CompletableActorFuture<BrokerStartupContext>();

    try (final var samplers = mockConstruction(ThreadGroupCpuSampler.class)) {
      // when - then
      assertThatThrownBy(() -> step.startupInternal(context, concurrencyControl, started))
          .isSameAs(failure);
      final var captor = ArgumentCaptor.forClass(PhysicalTenantCpuAccounting.class);
      verify(configurationService).addUpdateListener(captor.capture());
      final var accounting = captor.getValue();
      verify(configurationService).removeUpdateListener(accounting);
      verify(schedulers).clearPoolListener(accounting);
      verify(samplers.constructed().getFirst()).close();
      verify(context, never()).setPhysicalTenantCpuAccounting(any());
    }
  }

  private void configureAccounting() {
    doReturn(CpuAllocationConfiguration.enabled(SAMPLE_PERIOD))
        .when(context)
        .getCpuAllocationConfiguration();
    when(context.getPhysicalTenantIds()).thenReturn(PhysicalTenantIds.DEFAULT);
    when(context.getPhysicalTenantContext(PhysicalTenantIds.DEFAULT_PHYSICAL_TENANT_ID))
        .thenReturn(new PhysicalTenantContext(null, null, null, null, null, null, null, 0.5, null));
    when(context.getPhysicalTenantActorSchedulers()).thenReturn(schedulers);
    when(context.getClusterConfigurationService()).thenReturn(configurationService);
    when(context.getClusterServices().getMembershipService().getLocalMember().id())
        .thenReturn(MemberId.from("0"));
    when(configurationService.getCurrentClusterConfiguration())
        .thenReturn(CurrentClusterConfiguration.init());
    when(context.getMeterRegistry()).thenReturn(new SimpleMeterRegistry());
  }
}

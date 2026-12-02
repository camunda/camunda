/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.broker.bootstrap;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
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
import io.camunda.zeebe.scheduler.future.CompletableActorFuture;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

final class TenantCpuAccountingStepTest {

  private final TenantCpuAccountingStep step = new TenantCpuAccountingStep();
  private final BrokerStartupContext context = mock(BrokerStartupContext.class, RETURNS_DEEP_STUBS);
  private final ConcurrencyControl concurrencyControl = mock(ConcurrencyControl.class);

  @Test
  void shouldSkipStartupWhenAccountingIsDisabled() {
    // given
    when(context.getCpuAllocationConfiguration()).thenReturn(CpuAllocationConfiguration.disabled());
    final var started = new CompletableActorFuture<BrokerStartupContext>();

    // when
    step.startupInternal(context, concurrencyControl, started);

    // then
    assertThat(started.join()).isSameAs(context);
    verify(context).getCpuAllocationConfiguration();
    verifyNoMoreInteractions(context);
  }

  @Test
  void shouldAttachAccountingOnStartupAndDetachItOnShutdown() {
    when(context.getCpuAllocationConfiguration()).thenReturn(CpuAllocationConfiguration.enabled());
    final var configurationService = mock(ClusterConfigurationService.class);
    final var schedulers = mock(PhysicalTenantActorSchedulers.class);
    when(context.getPhysicalTenantIds()).thenReturn(PhysicalTenantIds.DEFAULT);
    when(context.getPhysicalTenantContext(PhysicalTenantIds.DEFAULT_PHYSICAL_TENANT_ID))
        .thenReturn(new PhysicalTenantContext(null, null, null, null, null, null, null, 0.5));
    when(context.getPhysicalTenantActorSchedulers()).thenReturn(schedulers);
    when(context.getClusterConfigurationService()).thenReturn(configurationService);
    when(context.getClusterServices().getMembershipService().getLocalMember().id())
        .thenReturn(MemberId.from("0"));
    when(configurationService.getCurrentClusterConfiguration())
        .thenReturn(CurrentClusterConfiguration.init());

    final var started = new CompletableActorFuture<BrokerStartupContext>();
    step.startupInternal(context, concurrencyControl, started);
    final var captor = ArgumentCaptor.forClass(PhysicalTenantCpuAccounting.class);
    verify(context).setPhysicalTenantCpuAccounting(captor.capture());
    final var accounting = captor.getValue();
    try (accounting) {
      assertThat(started.join()).isSameAs(context);
      verify(configurationService).addUpdateListener(accounting);
      verify(schedulers).setPoolListener(accounting);

      when(context.getPhysicalTenantCpuAccounting()).thenReturn(accounting);
      final var stopped = new CompletableActorFuture<BrokerStartupContext>();
      step.shutdownInternal(context, concurrencyControl, stopped);

      assertThat(stopped.join()).isSameAs(context);
      verify(configurationService).removeUpdateListener(accounting);
      verify(schedulers).clearPoolListener(accounting);
      verify(context).setPhysicalTenantCpuAccounting(null);
    }
  }
}

/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.broker.client.impl;

import static org.assertj.core.api.Assertions.assertThat;

import io.atomix.cluster.messaging.ClusterEventService;
import io.atomix.cluster.messaging.MessagingService;
import io.camunda.zeebe.broker.client.api.BrokerClientRequestMetrics;
import io.camunda.zeebe.broker.client.api.BrokerClusterState;
import io.camunda.zeebe.broker.client.api.BrokerTopologyListener;
import io.camunda.zeebe.broker.client.api.BrokerTopologyManager;
import io.camunda.zeebe.broker.client.api.NoTopologyAvailableException;
import io.camunda.zeebe.broker.client.api.dto.BrokerExecuteCommand;
import io.camunda.zeebe.dynamic.config.state.CurrentClusterConfiguration;
import io.camunda.zeebe.protocol.impl.record.UnifiedRecordValue;
import io.camunda.zeebe.protocol.record.ValueType;
import io.camunda.zeebe.protocol.record.intent.JobIntent;
import io.camunda.zeebe.scheduler.ActorScheduler;
import io.camunda.zeebe.scheduler.ActorScheduler.DefaultActorThreadFactory;
import io.camunda.zeebe.scheduler.ActorSchedulingService;
import io.camunda.zeebe.scheduler.future.ActorFuture;
import io.camunda.zeebe.util.buffer.BufferWriter;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.opentelemetry.api.OpenTelemetry;
import java.lang.reflect.Proxy;
import java.time.Duration;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import org.agrona.DirectBuffer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

final class BrokerClientTenantRoutingTest {

  private ActorScheduler sharedScheduler;
  private ActorScheduler tenantAScheduler;
  private ActorScheduler tenantBScheduler;
  private ThreadGroup tenantAGroup;
  private ThreadGroup tenantBGroup;

  @BeforeEach
  void setUp() {
    sharedScheduler = newScheduler("shared", "gateway-", Thread.currentThread().getThreadGroup());
    tenantAGroup = new ThreadGroup("gateway-tenanta");
    tenantBGroup = new ThreadGroup("gateway-tenantb");
    tenantAScheduler = newScheduler("tenanta", "gateway-tenanta-", tenantAGroup);
    tenantBScheduler = newScheduler("tenantb", "gateway-tenantb-", tenantBGroup);
    sharedScheduler.start();
    tenantAScheduler.start();
    tenantBScheduler.start();
  }

  @AfterEach
  void tearDown() throws Exception {
    tenantAScheduler.close();
    tenantBScheduler.close();
    sharedScheduler.close();
  }

  @Test
  void shouldRouteBrokerRequestsToTenantGatewaySchedulerAndFallbackToShared() {
    // given
    final Map<String, Thread> threadsByTenant = new ConcurrentHashMap<>();
    final var topologyManager = recordingTopologyManager(threadsByTenant);
    final Map<String, ActorSchedulingService> tenantSchedulers =
        Map.of("tenanta", tenantAScheduler, "tenantb", tenantBScheduler);

    try (final var client =
        new BrokerClientImpl(
            Duration.ofSeconds(5),
            noopProxy(MessagingService.class),
            noopProxy(ClusterEventService.class),
            sharedScheduler,
            tenantId -> Optional.ofNullable(tenantSchedulers.get(tenantId)),
            topologyManager,
            new BrokerClientRequestMetrics(new SimpleMeterRegistry()),
            OpenTelemetry.noop())) {
      client.start().forEach(ActorFuture::join);

      // when
      assertThat(client.sendRequest(requestFor("tenanta")))
          .failsWithin(10, TimeUnit.SECONDS)
          .withThrowableThat()
          .withCauseInstanceOf(NoTopologyAvailableException.class);
      assertThat(client.sendRequest(requestFor("tenantb")))
          .failsWithin(10, TimeUnit.SECONDS)
          .withThrowableThat()
          .withCauseInstanceOf(NoTopologyAvailableException.class);
      assertThat(client.sendRequest(requestFor("tenantc")))
          .failsWithin(10, TimeUnit.SECONDS)
          .withThrowableThat()
          .withCauseInstanceOf(NoTopologyAvailableException.class);

      // then
      assertThat(threadsByTenant.get("tenanta").getThreadGroup()).isSameAs(tenantAGroup);
      assertThat(threadsByTenant.get("tenanta").getName()).startsWith("gateway-tenanta-");
      assertThat(threadsByTenant.get("tenantb").getThreadGroup()).isSameAs(tenantBGroup);
      assertThat(threadsByTenant.get("tenantb").getName()).startsWith("gateway-tenantb-");
      assertThat(threadsByTenant.get("tenantc").getThreadGroup())
          .isNotSameAs(tenantAGroup)
          .isNotSameAs(tenantBGroup);
      assertThat(threadsByTenant.get("tenantc").getName()).startsWith("gateway-zb-actors-");
    }
  }

  private static BrokerTopologyManager recordingTopologyManager(
      final Map<String, Thread> threadsByTenant) {
    return new BrokerTopologyManager() {
      @Override
      public BrokerClusterState getTopology(final String physicalTenantId) {
        threadsByTenant.put(physicalTenantId, Thread.currentThread());
        return null;
      }

      @Override
      public CurrentClusterConfiguration getClusterConfiguration() {
        return CurrentClusterConfiguration.init();
      }

      @Override
      public void addTopologyListener(final BrokerTopologyListener listener) {}

      @Override
      public void removeTopologyListener(final BrokerTopologyListener listener) {}

      @Override
      public void onClusterConfigurationUpdated(
          final CurrentClusterConfiguration clusterConfiguration) {}
    };
  }

  @SuppressWarnings("unchecked")
  private static <T> T noopProxy(final Class<T> type) {
    return (T)
        Proxy.newProxyInstance(
            type.getClassLoader(), new Class<?>[] {type}, (proxy, method, args) -> null);
  }

  private static BrokerExecuteCommand<Void> requestFor(final String physicalTenantId) {
    final var request =
        new BrokerExecuteCommand<Void>(ValueType.JOB, JobIntent.COMPLETE) {
          private final UnifiedRecordValue empty = new UnifiedRecordValue(0);

          @Override
          public BufferWriter getRequestWriter() {
            return empty;
          }

          @Override
          protected Void toResponseDto(final DirectBuffer buffer) {
            return null;
          }
        };
    request.setPartitionGroup(physicalTenantId);
    return request;
  }

  private static ActorScheduler newScheduler(
      final String name, final String prefix, final ThreadGroup group) {
    return ActorScheduler.newActorScheduler()
        .setSchedulerName(name)
        .setCpuBoundActorThreadCount(1)
        .setIoBoundActorThreadCount(0)
        .setActorThreadFactory(new DefaultActorThreadFactory(prefix, group))
        .build();
  }
}

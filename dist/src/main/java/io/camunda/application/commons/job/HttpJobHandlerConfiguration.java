/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.application.commons.job;

import io.camunda.application.commons.actor.GatewayActorScheduler;
import io.camunda.application.commons.condition.ConditionalOnAnyHttpGatewayEnabled;
import io.camunda.gateway.mapping.http.GatewayErrorMapper;
import io.camunda.gateway.mapping.http.ResponseMapper;
import io.camunda.gateway.protocol.model.JobActivationResult;
import io.camunda.zeebe.broker.client.api.BrokerClient;
import io.camunda.zeebe.broker.client.api.BrokerTopologyListener;
import io.camunda.zeebe.gateway.impl.configuration.LongPollingCfg;
import io.camunda.zeebe.gateway.impl.job.ActivateJobsHandler;
import io.camunda.zeebe.gateway.impl.job.LongPollingActivateJobsHandler;
import io.camunda.zeebe.gateway.impl.job.RoundRobinActivateJobsHandler;
import io.camunda.zeebe.gateway.impl.job.TenantAwareActivateJobsHandler;
import io.camunda.zeebe.gateway.metrics.LongPollingMetricsDoc;
import io.camunda.zeebe.gateway.metrics.LongPollingMetricsFactory;
import io.camunda.zeebe.gateway.rest.controller.JobActivationRequestResponseObserver;
import io.camunda.zeebe.gateway.rest.controller.ResponseObserverProvider;
import io.camunda.zeebe.scheduler.Actor;
import io.camunda.zeebe.scheduler.ActorScheduler;
import io.micrometer.core.instrument.MeterRegistry;
import java.util.concurrent.CompletableFuture;
import org.jspecify.annotations.Nullable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.util.unit.DataSize;

@Configuration(proxyBeanMethods = false)
@ConditionalOnAnyHttpGatewayEnabled
public class HttpJobHandlerConfiguration {

  private final ActivateJobHandlerConfiguration config;
  private final BrokerClient brokerClient;
  private final GatewayActorScheduler gatewayActorScheduler;
  private final ActorScheduler scheduler;
  private final MeterRegistry meterRegistry;

  @Autowired
  public HttpJobHandlerConfiguration(
      final ActivateJobHandlerConfiguration config,
      final BrokerClient brokerClient,
      final GatewayActorScheduler scheduler,
      final MeterRegistry meterRegistry) {
    this.config = config;
    this.brokerClient = brokerClient;
    gatewayActorScheduler = scheduler;
    this.scheduler = scheduler.scheduler();
    this.meterRegistry = meterRegistry;
  }

  @Bean
  public ResponseObserverProvider responseObserverProvider() {
    return JobActivationRequestResponseObserver::new;
  }

  @Bean(destroyMethod = "close")
  public TenantAwareActivateJobsHandler<JobActivationResult> activateJobsHandler() {
    final var metricsFactory =
        new LongPollingMetricsFactory(meterRegistry, LongPollingMetricsDoc.GatewayProtocol.REST);
    final var handler =
        new TenantAwareActivateJobsHandler<>(
            buildActivateJobsHandler(brokerClient, metricsFactory, null),
            physicalTenantId ->
                buildActivateJobsHandler(brokerClient, metricsFactory, physicalTenantId),
            config.actorName(),
            gatewayActorScheduler::tenantScheduler);
    if (config.longPolling().isEnabled()) {
      // Register for purge notifications so pending long-poll requests are cancelled on cluster
      // purge
      brokerClient
          .getTopologyManager()
          .addTopologyListener(
              new BrokerTopologyListener() {
                @Override
                public void clusterIncarnationChanged() {
                  handler.onClusterIncarnationChanged();
                }
              });
    }
    final var future = new CompletableFuture<ActivateJobsHandler<JobActivationResult>>();
    final var actor =
        Actor.newActor()
            .name(config.actorName())
            .actorStartedHandler(handler.andThen(t -> future.complete(handler)))
            .build();
    scheduler.submitActor(actor);
    return handler;
  }

  private ActivateJobsHandler<JobActivationResult> buildActivateJobsHandler(
      final BrokerClient brokerClient,
      final LongPollingMetricsFactory metricsFactory,
      final @Nullable String scopedPhysicalTenantId) {
    if (config.longPolling().isEnabled()) {
      return buildLongPollingHandler(brokerClient, metricsFactory, scopedPhysicalTenantId);
    } else {
      return new RoundRobinActivateJobsHandler<>(
          brokerClient,
          config.maxMessageSize().toBytes(),
          ResponseMapper::toActivateJobsResponse,
          RuntimeException::new);
    }
  }

  private LongPollingActivateJobsHandler<JobActivationResult> buildLongPollingHandler(
      final BrokerClient brokerClient,
      final LongPollingMetricsFactory metricsFactory,
      final @Nullable String scopedPhysicalTenantId) {
    return LongPollingActivateJobsHandler.<JobActivationResult>newBuilder()
        .setBrokerClient(brokerClient)
        .setMaxMessageSize(config.maxMessageSize().toBytes())
        .setLongPollingTimeout(config.longPolling().getTimeout())
        .setProbeTimeoutMillis(config.longPolling().getProbeTimeout())
        .setMinEmptyResponses(config.longPolling().getMinEmptyResponses())
        .setNotificationBatchWindow(config.longPolling().getNotificationBatchWindow())
        .setActivationResultMapper(ResponseMapper::toActivateJobsResponse)
        .setResourceExhaustedExceptionProvider(
            GatewayErrorMapper.RESOURCE_EXHAUSTED_EXCEPTION_PROVIDER)
        .setRequestCanceledExceptionProvider(GatewayErrorMapper.REQUEST_CANCELED_EXCEPTION_PROVIDER)
        .setMetricsFactory(metricsFactory)
        .setScopedPhysicalTenantId(scopedPhysicalTenantId)
        .build();
  }

  public record ActivateJobHandlerConfiguration(
      String actorName, LongPollingCfg longPolling, DataSize maxMessageSize) {}
}

/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.application.commons.job;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

import io.camunda.application.commons.actor.GatewayActorScheduler;
import io.camunda.application.commons.job.HttpJobHandlerConfiguration.ActivateJobHandlerConfiguration;
import io.camunda.application.commons.job.JobActivationsEndpoint.CancelResponse;
import io.camunda.zeebe.broker.client.api.BrokerClient;
import io.camunda.zeebe.gateway.impl.configuration.LongPollingCfg;
import io.camunda.zeebe.gateway.impl.job.RoundRobinActivateJobsHandler;
import io.camunda.zeebe.scheduler.ActorScheduler;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.util.unit.DataSize;

final class HttpJobHandlerConfigurationTest {

  private final HttpJobHandlerConfiguration configuration =
      new HttpJobHandlerConfiguration(
          new ActivateJobHandlerConfiguration(
              "test", new LongPollingCfg(), DataSize.ofMegabytes(4)),
          mock(BrokerClient.class),
          GatewayActorScheduler.shared(mock(ActorScheduler.class)),
          new SimpleMeterRegistry());

  @Test
  @SuppressWarnings("unchecked")
  void shouldCancelNoRequestsWithoutLongPolling() {
    // given
    final var endpoint =
        configuration.jobActivationsEndpoint(mock(RoundRobinActivateJobsHandler.class));

    // when
    final var response = endpoint.cancelAll();

    // then
    assertThat(response.getStatus()).isEqualTo(200);
    assertThat(response.getBody()).isEqualTo(new CancelResponse(0));
  }
}

/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.qa.util.actuator;

import feign.Feign;
import feign.Headers;
import feign.RequestLine;
import feign.Retryer;
import feign.Target.HardCodedTarget;
import feign.jackson.JacksonDecoder;
import feign.jackson.JacksonEncoder;
import io.camunda.application.commons.job.JobActivationsEndpoint.CancelResponse;
import io.camunda.zeebe.qa.util.cluster.TestApplication;

/** Java interface for the gateway's job activations actuator. */
public interface JobActivationsActuator {

  /**
   * Returns a {@link JobActivationsActuator} instance using the given node as upstream.
   *
   * @param node the node to connect to
   * @return a new instance of {@link JobActivationsActuator}
   */
  static JobActivationsActuator of(final TestApplication<?> node) {
    return of(node.actuatorUri("jobActivations").toString());
  }

  /**
   * Returns a {@link JobActivationsActuator} instance using the given endpoint as upstream. The
   * endpoint is expected to be a complete absolute URL, e.g.
   * "http://localhost:9600/actuator/jobActivations".
   *
   * @param endpoint the actuator URL to connect to
   * @return a new instance of {@link JobActivationsActuator}
   */
  @SuppressWarnings("JavadocLinkAsPlainText")
  static JobActivationsActuator of(final String endpoint) {
    final var target = new HardCodedTarget<>(JobActivationsActuator.class, endpoint);
    return Feign.builder()
        .encoder(new JacksonEncoder())
        .decoder(new JacksonDecoder())
        .retryer(Retryer.NEVER_RETRY)
        .target(target);
  }

  /**
   * Cancels all pending long-polling job activation requests of the gateway.
   *
   * @throws feign.FeignException if the request is not successful (e.g. 4xx or 5xx)
   */
  @RequestLine("DELETE")
  @Headers("Accept: application/json")
  CancelResponse cancelAll();
}

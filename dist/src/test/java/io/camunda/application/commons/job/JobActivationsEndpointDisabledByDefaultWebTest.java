/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.application.commons.job;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.verifyNoInteractions;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.SpringBootTest.WebEnvironment;
import org.springframework.boot.test.web.server.LocalManagementPort;

/**
 * Cancelling the requests disrupts all connected workers, so the endpoint must not be reachable
 * unless users opt in, even if all endpoints are exposed.
 */
@SpringBootTest(
    classes = JobActivationsEndpointWebTest.TestConfig.class,
    webEnvironment = WebEnvironment.RANDOM_PORT,
    properties = {"management.server.port=0", "management.endpoints.web.exposure.include=*"})
final class JobActivationsEndpointDisabledByDefaultWebTest {

  @LocalManagementPort private int managementPort;
  @Autowired private JobActivationsEndpoint.Service service;

  @Test
  void shouldNotCancelRequestsUnlessEnabled() throws Exception {
    // when
    final var response = JobActivationsEndpointWebTest.sendDelete(managementPort);

    // then
    assertThat(response.statusCode()).isEqualTo(404);
    verifyNoInteractions(service);
  }
}

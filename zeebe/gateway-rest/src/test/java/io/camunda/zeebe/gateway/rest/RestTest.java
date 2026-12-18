/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.gateway.rest;

import io.camunda.zeebe.gateway.rest.config.JacksonConfig;
import io.camunda.zeebe.gateway.rest.config.OpenApiConfigurer;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webtestclient.autoconfigure.AutoConfigureWebTestClient;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.reactive.server.WebTestClient;
import org.springframework.test.web.reactive.server.WebTestClient.ResponseSpec;

@TestPropertySource(
    properties = {
      "spring.autoconfigure.exclude=org.springframework.boot.security.autoconfigure.SecurityAutoConfiguration"
    })
@Import({JacksonConfig.class})
@AutoConfigureWebTestClient
public abstract class RestTest {

  @Autowired protected WebTestClient webClient;
  @MockitoBean protected OpenApiConfigurer openApiConfigurer;

  protected ResponseSpec postJson(final String uri) {
    return postRequest(uri).exchange();
  }

  protected ResponseSpec postJson(final String uri, final String body) {
    return postRequest(uri).bodyValue(body).exchange();
  }

  protected ResponseSpec patchJson(final String uri) {
    return patchRequest(uri).exchange();
  }

  protected ResponseSpec patchJson(final String uri, final String body) {
    return patchRequest(uri).bodyValue(body).exchange();
  }

  protected ResponseSpec getJson(final String uri) {
    return webClient.get().uri(uri).accept(MediaType.APPLICATION_JSON).exchange();
  }

  private WebTestClient.RequestBodySpec postRequest(final String uri) {
    return webClient
        .post()
        .uri(uri)
        .accept(MediaType.APPLICATION_JSON)
        .contentType(MediaType.APPLICATION_JSON);
  }

  private WebTestClient.RequestBodySpec patchRequest(final String uri) {
    return webClient
        .patch()
        .uri(uri)
        .accept(MediaType.APPLICATION_JSON)
        .contentType(MediaType.APPLICATION_JSON);
  }
}

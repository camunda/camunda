/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.optimize.rest.providers;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.when;

import io.camunda.optimize.dto.optimize.rest.ErrorResponseDto;
import io.camunda.optimize.service.LocalizationService;
import jakarta.ws.rs.core.Response;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

@ExtendWith(MockitoExtension.class)
class GenericExceptionMapperTest {

  @Mock private LocalizationService localizationService;

  @InjectMocks private GenericExceptionMapper mapper;

  @Test
  void shouldNotExposeInternalExceptionMessageToClient() {
    final String internalDetail =
        "io.camunda.optimize.dto.optimize.query.EntityIdResponseDto"
            + " io.camunda.optimize.rest.ImportRestService.importEntities";
    when(localizationService.getDefaultLocaleMessageForApiErrorCode(
            GenericExceptionMapper.GENERIC_ERROR_CODE))
        .thenReturn("An unexpected error occurred");

    final Response result = mapper.toResponse(new IllegalStateException(internalDetail));

    assertThat(result.getStatus()).isEqualTo(Response.Status.INTERNAL_SERVER_ERROR.getStatusCode());
    assertThat(((ErrorResponseDto) result.getEntity()).getDetailedMessage()).isNull();
  }

  @Test
  void shouldSendOnlyFixedPhraseWhenNoInterpreterIsRegistered() {
    // given
    when(localizationService.getDefaultLocaleMessageForApiErrorCode(
            GenericExceptionMapper.GENERIC_ERROR_CODE))
        .thenReturn("An unexpected error occurred");
    final Throwable noInterpreter =
        new UnsupportedOperationException(
            "No interpreter registered for SomeCriterion in io.camunda.optimize.SomeFacade");

    // when
    final Response result = mapper.toResponse(noInterpreter);

    // then
    assertThat(((ErrorResponseDto) result.getEntity()).getDetailedMessage())
        .isEqualTo("No interpreter registered");
  }
}

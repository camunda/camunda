/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.optimize.rest.actuator;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import io.camunda.optimize.dto.optimize.rest.BackupRequestDto;
import io.camunda.optimize.service.BackupService;
import io.camunda.optimize.service.LocalizationService;
import io.camunda.optimize.service.exceptions.OptimizeRuntimeException;
import org.junit.jupiter.api.Test;
import org.springframework.core.MethodParameter;
import org.springframework.validation.BeanPropertyBindingResult;
import org.springframework.web.bind.MethodArgumentNotValidException;

/**
 * Guards that validation errors from the backup endpoint do not leak internals such as exception
 * stack traces or controller signatures to clients.
 */
class BackupRestServiceValidationErrorTest {

  private final LocalizationService localizationService = mock(LocalizationService.class);
  private final BackupRestService underTest =
      new BackupRestService(mock(BackupService.class), localizationService);

  @Test
  void shouldNotExposeSignatureWhenValidationFailsWithoutFieldError() throws Exception {
    // given
    when(localizationService.getDefaultLocaleMessageForApiErrorCode("badRequestError"))
        .thenReturn("localized");
    final BeanPropertyBindingResult bindingResult =
        new BeanPropertyBindingResult(new BackupRequestDto(-1L), "backupRequestDto");
    bindingResult.reject("invalid", "Backup ID must be positive");

    // when
    final var response = underTest.handleValidationException(validationFailure(bindingResult));

    // then
    assertThat(response.getBody().getDetailedMessage()).isEqualTo("Backup ID must be positive");
    assertThat(response.getBody().getDetailedMessage()).doesNotContain("Validation failed");
  }

  @Test
  void shouldReturnNoDetailWhenValidationFailsWithoutAnyError() throws Exception {
    // given
    when(localizationService.getDefaultLocaleMessageForApiErrorCode("badRequestError"))
        .thenReturn("localized");
    final BeanPropertyBindingResult bindingResult =
        new BeanPropertyBindingResult(new BackupRequestDto(-1L), "backupRequestDto");

    // when
    final var response = underTest.handleValidationException(validationFailure(bindingResult));

    // then
    assertThat(response.getBody().getDetailedMessage()).isNull();
  }

  @Test
  void shouldKeepFieldMessageWhenValidationFailsOnAField() throws Exception {
    // given
    when(localizationService.getDefaultLocaleMessageForApiErrorCode("badRequestError"))
        .thenReturn("localized");
    final BeanPropertyBindingResult bindingResult =
        new BeanPropertyBindingResult(new BackupRequestDto(-1L), "backupRequestDto");
    bindingResult.rejectValue("backupId", "Min", "must be greater than or equal to 0");

    // when
    final var response = underTest.handleValidationException(validationFailure(bindingResult));

    // then
    assertThat(response.getBody().getDetailedMessage())
        .isEqualTo("must be greater than or equal to 0");
  }

  @Test
  void shouldNotExposeCauseMessageWhenServerErrorWrapsAnotherException() {
    // given
    final OptimizeRuntimeException exception =
        new OptimizeRuntimeException(new IllegalStateException("internal database detail"));

    // when
    final var response = underTest.handleServerException(exception);

    // then
    assertThat(response.getBody().getDetailedMessage()).isNull();
    assertThat(response.getBody().getErrorCode()).isEqualTo("serverError");
  }

  @Test
  void shouldKeepMessageWhenServerErrorHasNoCause() {
    // given
    final OptimizeRuntimeException exception = new OptimizeRuntimeException("Backup is locked");

    // when
    final var response = underTest.handleServerException(exception);

    // then
    assertThat(response.getBody().getDetailedMessage()).isEqualTo("Backup is locked");
  }

  @Test
  void shouldKeepExplicitMessageWhenServerErrorHasCause() {
    // given
    final OptimizeRuntimeException exception =
        new OptimizeRuntimeException(
            "No repository with name [missing-repo] could be found.",
            new IllegalStateException("internal database detail"));

    // when
    final var response = underTest.handleServerException(exception);

    // then
    assertThat(response.getBody().getDetailedMessage())
        .isEqualTo("No repository with name [missing-repo] could be found.");
  }

  @Test
  void shouldNotExposeMessageWhenServerErrorRepeatsCauseMessage() {
    // given
    final IllegalStateException cause = new IllegalStateException("internal database detail");
    final OptimizeRuntimeException exception =
        new OptimizeRuntimeException(cause.getMessage(), cause);

    // when
    final var response = underTest.handleServerException(exception);

    // then
    assertThat(response.getBody().getDetailedMessage()).isNull();
  }

  private static MethodArgumentNotValidException validationFailure(
      final BeanPropertyBindingResult bindingResult) {
    try {
      return new MethodArgumentNotValidException(
          new MethodParameter(
              BackupRestService.class.getDeclaredMethod("takeBackup", BackupRequestDto.class), 0),
          bindingResult);
    } catch (final NoSuchMethodException e) {
      throw new IllegalStateException(e);
    }
  }
}

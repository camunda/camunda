/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.optimize.rest.providers;

import io.camunda.optimize.ErrorType;
import io.camunda.optimize.OptimizeMetrics;
import io.camunda.optimize.dto.optimize.rest.ErrorResponseDto;
import io.camunda.optimize.service.LocalizationService;
import io.camunda.optimize.service.exceptions.OptimizeRuntimeException;
import io.camunda.optimize.service.security.AuthCookieService;
import jakarta.servlet.http.HttpServletResponse;
import java.util.Map;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.validation.ObjectError;
import org.springframework.web.HttpMediaTypeNotSupportedException;
import org.springframework.web.HttpRequestMethodNotSupportedException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.MissingServletRequestParameterException;
import org.springframework.web.bind.annotation.ControllerAdvice;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.web.server.ResponseStatusException;

@ControllerAdvice
@Order(Ordered.LOWEST_PRECEDENCE)
public class GenericExceptionMapper {

  public static final String GENERIC_ERROR_CODE = "serverError";
  public static final String NOT_FOUND_ERROR_CODE = "notFoundError";
  public static final String BAD_REQUEST_ERROR_CODE = "badRequestError";
  private static final String FORBIDDEN_ERROR_CODE = "forbiddenError";
  private static final String NOT_AUTHORIZED_ERROR_CODE = "notAuthorizedError";
  private static final Logger LOG = LoggerFactory.getLogger(GenericExceptionMapper.class);

  private static final Map<HttpStatus, String> HTTP_STATUS_TO_ERROR_CODE =
      Map.of(
          HttpStatus.NOT_FOUND, NOT_FOUND_ERROR_CODE,
          HttpStatus.BAD_REQUEST, BAD_REQUEST_ERROR_CODE,
          HttpStatus.FORBIDDEN, FORBIDDEN_ERROR_CODE,
          HttpStatus.UNAUTHORIZED, NOT_AUTHORIZED_ERROR_CODE);

  @Autowired private LocalizationService localizationService;
  @Autowired private AuthCookieService cookieService;

  @ExceptionHandler(MethodArgumentNotValidException.class)
  public ResponseEntity<ErrorResponseDto> handleMethodArgumentNotValidException(
      final MethodArgumentNotValidException exception) {
    return ResponseEntity.status(HttpStatus.BAD_REQUEST)
        .contentType(MediaType.APPLICATION_PROBLEM_JSON)
        .body(
            new ErrorResponseDto(
                BAD_REQUEST_ERROR_CODE,
                localizationService.getDefaultLocaleMessageForApiErrorCode(BAD_REQUEST_ERROR_CODE),
                Optional.ofNullable(exception.getFieldError())
                    .map(f -> f.getField() + ": " + f.getDefaultMessage())
                    .orElse(globalErrorMessage(exception))));
  }

  private static String globalErrorMessage(final MethodArgumentNotValidException exception) {
    return Optional.ofNullable(exception.getGlobalError())
        .map(ObjectError::getDefaultMessage)
        .orElse(null);
  }

  @ExceptionHandler(HttpMessageNotReadableException.class)
  public ResponseEntity<ErrorResponseDto> handleHttpMessageNotReadableException(
      final HttpMessageNotReadableException exception) {
    LOG.debug("Rejecting request whose body is missing or not valid JSON", exception);
    return ResponseEntity.status(HttpStatus.BAD_REQUEST)
        .contentType(MediaType.APPLICATION_PROBLEM_JSON)
        .body(
            new ErrorResponseDto(
                BAD_REQUEST_ERROR_CODE,
                localizationService.getDefaultLocaleMessageForApiErrorCode(
                    BAD_REQUEST_ERROR_CODE)));
  }

  @ExceptionHandler(MethodArgumentTypeMismatchException.class)
  public ResponseEntity<ErrorResponseDto> handleMethodArgumentTypeMismatchException(
      final MethodArgumentTypeMismatchException exception) {
    return ResponseEntity.status(HttpStatus.BAD_REQUEST)
        .contentType(MediaType.APPLICATION_PROBLEM_JSON)
        .body(
            new ErrorResponseDto(
                BAD_REQUEST_ERROR_CODE,
                localizationService.getDefaultLocaleMessageForApiErrorCode(BAD_REQUEST_ERROR_CODE),
                "Invalid value '" + exception.getValue() + "' for '" + exception.getName() + "'"));
  }

  @ExceptionHandler(MissingServletRequestParameterException.class)
  public ResponseEntity<ErrorResponseDto> handleMissingServletRequestParameterException(
      final MissingServletRequestParameterException exception) {
    return ResponseEntity.status(HttpStatus.BAD_REQUEST)
        .contentType(MediaType.APPLICATION_PROBLEM_JSON)
        .body(
            new ErrorResponseDto(
                BAD_REQUEST_ERROR_CODE,
                localizationService.getDefaultLocaleMessageForApiErrorCode(BAD_REQUEST_ERROR_CODE),
                "Missing required parameter '" + exception.getParameterName() + "'"));
  }

  @ExceptionHandler(HttpRequestMethodNotSupportedException.class)
  public ResponseEntity<ErrorResponseDto> handleHttpRequestMethodNotSupportedException(
      final HttpRequestMethodNotSupportedException exception) {
    return ResponseEntity.status(HttpStatus.METHOD_NOT_ALLOWED)
        .contentType(MediaType.APPLICATION_PROBLEM_JSON)
        .body(
            new ErrorResponseDto(
                GENERIC_ERROR_CODE,
                localizationService.getDefaultLocaleMessageForApiErrorCode(GENERIC_ERROR_CODE),
                "HTTP method '" + exception.getMethod() + "' is not supported for this endpoint"));
  }

  @ExceptionHandler(HttpMediaTypeNotSupportedException.class)
  public ResponseEntity<ErrorResponseDto> handleHttpMediaTypeNotSupportedException(
      final HttpMediaTypeNotSupportedException exception) {
    return ResponseEntity.status(HttpStatus.UNSUPPORTED_MEDIA_TYPE)
        .contentType(MediaType.APPLICATION_PROBLEM_JSON)
        .body(
            new ErrorResponseDto(
                GENERIC_ERROR_CODE,
                localizationService.getDefaultLocaleMessageForApiErrorCode(GENERIC_ERROR_CODE),
                "Content type '" + exception.getContentType() + "' is not supported"));
  }

  @ExceptionHandler(Throwable.class)
  public ResponseEntity<ErrorResponseDto> handleThrowable(
      final Throwable throwable, final HttpServletResponse response) {
    LOG.error("Mapping generic REST error", throwable);
    HttpStatus status = HttpStatus.INTERNAL_SERVER_ERROR;
    String detailedMessage = null;
    if (throwable instanceof final ResponseStatusException responseStatusException) {
      detailedMessage = responseStatusException.getReason();
      if (responseStatusException.getStatusCode() instanceof final HttpStatus httpStatus) {
        status = httpStatus;
      }
    } else if (throwable instanceof OptimizeRuntimeException && throwable.getCause() == null) {
      // A wrapped cause can carry raw internal text such as stack traces, so only an
      // OptimizeRuntimeException without a cause sends its message to the client
      detailedMessage = throwable.getMessage();
    }

    if (status == HttpStatus.UNAUTHORIZED) {
      cookieService.createDeleteOptimizeAuthNewCookie(true).forEach(response::addCookie);
    }

    final String errorCode = HTTP_STATUS_TO_ERROR_CODE.getOrDefault(status, GENERIC_ERROR_CODE);

    final String localizedMessage =
        localizationService.getDefaultLocaleMessageForApiErrorCode(errorCode);

    OptimizeMetrics.recordError(ErrorType.fromException(throwable));

    final var errorResponseDto = new ErrorResponseDto(errorCode, localizedMessage, detailedMessage);

    return ResponseEntity.status(status)
        .contentType(MediaType.APPLICATION_JSON)
        .body(errorResponseDto);
  }
}

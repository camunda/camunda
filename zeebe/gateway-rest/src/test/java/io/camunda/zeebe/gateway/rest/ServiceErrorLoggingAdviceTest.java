/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.gateway.rest;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import io.camunda.security.api.context.CamundaAuthenticationProvider;
import io.camunda.service.UserTaskServices;
import io.camunda.service.exception.ServiceException;
import io.camunda.service.exception.ServiceException.Status;
import io.camunda.service.registry.ServiceRegistry;
import io.camunda.zeebe.gateway.rest.controller.UserTaskController;
import io.camunda.zeebe.protocol.impl.record.value.usertask.UserTaskRecord;
import io.camunda.zeebe.test.util.logging.RecordingAppender;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import org.apache.logging.log4j.Level;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.core.LogEvent;
import org.apache.logging.log4j.core.Logger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.core.MethodParameter;
import org.springframework.http.MediaType;
import org.springframework.http.ProblemDetail;
import org.springframework.http.converter.StringHttpMessageConverter;
import org.springframework.http.server.ServerHttpResponse;
import org.springframework.http.server.ServletServerHttpRequest;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.annotation.DirtiesContext.ClassMode;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.web.servlet.HandlerMapping;

// a fresh advice per test, so that the throttle of one test does not hide the logs of another
@DirtiesContext(classMode = ClassMode.BEFORE_EACH_TEST_METHOD)
@WebMvcTest(UserTaskController.class)
class ServiceErrorLoggingAdviceTest extends RestControllerTest {

  private static final String ROUTE = "/v2/user-tasks/{userTaskKey}/completion";
  private static final String USER_TASK_KEY = "2251799813685732";

  @MockitoBean private UserTaskServices userTaskServices;
  @MockitoBean private CamundaAuthenticationProvider authenticationProvider;
  @MockitoBean private ServiceRegistry serviceRegistry;

  private final RecordingAppender recorder = new RecordingAppender();
  private final Logger logger = (Logger) LogManager.getLogger(Loggers.REST_LOGGER.getName());

  @BeforeEach
  void setUp() {
    when(serviceRegistry.userTaskServices(any())).thenReturn(userTaskServices);
    when(authenticationProvider.getCamundaAuthentication())
        .thenReturn(AUTHENTICATION_WITH_DEFAULT_TENANT);
    recorder.start();
    logger.addAppender(recorder);
  }

  @AfterEach
  void tearDown() {
    logger.removeAppender(recorder);
    recorder.stop();
  }

  @ParameterizedTest
  @CsvSource({"INTERNAL, 500", "ABORTED, 502", "UNAVAILABLE, 503", "DEADLINE_EXCEEDED, 504"})
  void shouldLogServerErrorFromBackgroundThread(final Status errorCode, final int httpStatus) {
    // given
    when(userTaskServices.completeUserTask(anyLong(), any(), anyString(), any()))
        .thenReturn(failLater(new ServiceException("secret message", errorCode)));

    // when
    completeUserTask(httpStatus);

    // then
    assertSingleServerErrorLog(ROUTE, errorCode, httpStatus);
  }

  @Test
  void shouldLogServerErrorThrownOnRequestThread() {
    // given
    when(serviceRegistry.userTaskServices(any()))
        .thenThrow(new ServiceException("secret message", Status.INTERNAL));

    // when
    completeUserTask(500);

    // then
    assertSingleServerErrorLog(ROUTE, Status.INTERNAL, 500);
  }

  @Test
  void shouldThrottleRepeatedServerErrorsPerErrorCode() {
    // given
    when(userTaskServices.completeUserTask(anyLong(), any(), anyString(), any()))
        .thenReturn(failLater(new ServiceException("timeout", Status.DEADLINE_EXCEEDED)))
        .thenReturn(failLater(new ServiceException("timeout", Status.DEADLINE_EXCEEDED)))
        .thenReturn(failLater(new ServiceException("broken", Status.INTERNAL)));

    // when
    completeUserTask(504);
    completeUserTask(504);
    completeUserTask(500);

    // then
    assertThat(recorder.getAppendedEvents())
        .filteredOn(ServiceErrorLoggingAdviceTest::isWarning)
        .extracting(event -> event.getMessage().getFormattedMessage())
        .satisfiesExactly(
            message -> assertThat(message).contains(Status.DEADLINE_EXCEEDED.name()),
            message -> assertThat(message).contains(Status.INTERNAL.name()));
  }

  @Test
  void shouldNotLogClientError() {
    // given
    when(userTaskServices.completeUserTask(anyLong(), any(), anyString(), any()))
        .thenReturn(failLater(new ServiceException("invalid", Status.INVALID_ARGUMENT)));

    // when
    completeUserTask(400);

    // then
    assertThat(recorder.getAppendedEvents()).noneMatch(ServiceErrorLoggingAdviceTest::isWarning);
  }

  @Test
  void shouldNotLogOverload() {
    // given
    when(userTaskServices.completeUserTask(anyLong(), any(), anyString(), any()))
        .thenReturn(failLater(new ServiceException("overloaded", Status.RESOURCE_EXHAUSTED)));

    // when
    completeUserTask(503);

    // then
    assertThat(recorder.getAppendedEvents()).noneMatch(ServiceErrorLoggingAdviceTest::isWarning);
  }

  @Test
  void shouldNotLogCancelledRequest() {
    // given
    when(userTaskServices.completeUserTask(anyLong(), any(), anyString(), any()))
        .thenReturn(failLater(new ServiceException("cancelled", Status.CANCELLED)));

    // when
    completeUserTask(500);

    // then
    assertThat(recorder.getAppendedEvents()).noneMatch(ServiceErrorLoggingAdviceTest::isWarning);
  }

  @Test
  void shouldLogServerErrorWithoutErrorCode() {
    // given a non-standard status, for which the title has no default
    final var problem = ProblemDetail.forStatus(599);
    final var request = new MockHttpServletRequest("POST", "/v2/user-tasks/" + USER_TASK_KEY);
    request.setAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE, ROUTE);

    // when
    new ServiceErrorLoggingAdvice()
        .beforeBodyWrite(
            problem,
            mock(MethodParameter.class),
            MediaType.APPLICATION_PROBLEM_JSON,
            StringHttpMessageConverter.class,
            new ServletServerHttpRequest(request),
            mock(ServerHttpResponse.class));

    // then
    assertThat(recorder.getAppendedEvents())
        .singleElement()
        .satisfies(
            event -> {
              assertThat(event.getLevel()).isEqualTo(Level.ERROR);
              assertThat(event.getMessage().getFormattedMessage())
                  .contains("POST", ROUTE, "599")
                  .doesNotContain(USER_TASK_KEY);
            });
  }

  private void completeUserTask(final int expectedStatus) {
    postJson("/v2/user-tasks/" + USER_TASK_KEY + "/completion")
        .expectStatus()
        .isEqualTo(expectedStatus);
  }

  private void assertSingleServerErrorLog(
      final String route, final Status errorCode, final int httpStatus) {
    assertThat(recorder.getAppendedEvents())
        .filteredOn(ServiceErrorLoggingAdviceTest::isWarning)
        .singleElement()
        .satisfies(
            event -> {
              assertThat(event.getLevel()).isEqualTo(Level.WARN);
              assertThat(event.getThrown()).isNull();
              assertThat(event.getMessage().getFormattedMessage())
                  .contains("POST", route, String.valueOf(httpStatus), errorCode.name())
                  .doesNotContain("secret", USER_TASK_KEY);
            });
  }

  private static boolean isWarning(final LogEvent event) {
    return event.getLevel().isMoreSpecificThan(Level.WARN);
  }

  private static CompletableFuture<UserTaskRecord> failLater(final ServiceException error) {
    return CompletableFuture.supplyAsync(
        () -> {
          throw error;
        },
        CompletableFuture.delayedExecutor(50, TimeUnit.MILLISECONDS));
  }
}

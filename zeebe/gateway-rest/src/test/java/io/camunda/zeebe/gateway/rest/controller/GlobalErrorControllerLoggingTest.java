/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.gateway.rest.controller;

import static org.assertj.core.api.Assertions.assertThat;

import io.camunda.zeebe.test.util.logging.RecordingAppender;
import jakarta.servlet.RequestDispatcher;
import org.apache.logging.log4j.Level;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.core.Logger;
import org.apache.logging.log4j.core.config.Configurator;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.webmvc.error.DefaultErrorAttributes;
import org.springframework.mock.web.MockHttpServletRequest;

final class GlobalErrorControllerLoggingTest {

  private final RecordingAppender recorder = new RecordingAppender();
  private final Logger logger = (Logger) LogManager.getLogger(GlobalErrorController.class);
  private final GlobalErrorController controller =
      new GlobalErrorController(new DefaultErrorAttributes());

  private Level previousLevel;

  @BeforeEach
  void setUp() {
    // the default level depends on whether a Spring test already ran in the same JVM
    previousLevel = logger.getLevel();
    Configurator.setLevel(logger, Level.TRACE);
    recorder.start();
    logger.addAppender(recorder);
  }

  @AfterEach
  void tearDown() {
    logger.removeAppender(recorder);
    recorder.stop();
    Configurator.setLevel(logger, previousLevel);
  }

  @Test
  void shouldLogServerErrorWithoutPathAndMessage() {
    // given
    final var request = errorRequest(500);

    // when
    final var response = controller.handleError(request);

    // then
    assertThat(response.getStatusCode().value()).isEqualTo(500);
    assertThat(recorder.getAppendedEvents())
        .filteredOn(event -> event.getLevel().isMoreSpecificThan(Level.WARN))
        .singleElement()
        .satisfies(
            event -> {
              assertThat(event.getLevel()).isEqualTo(Level.WARN);
              assertThat(event.getThrown()).isNull();
              assertThat(event.getMessage().getFormattedMessage())
                  .contains("500", IllegalStateException.class.getName())
                  .doesNotContain("secret");
            });
  }

  @Test
  void shouldNotLogClientErrorAsServerError() {
    // given
    final var request = errorRequest(404);

    // when
    controller.handleError(request);

    // then
    assertThat(recorder.getAppendedEvents())
        .noneMatch(event -> event.getLevel().isMoreSpecificThan(Level.DEBUG));
  }

  private static MockHttpServletRequest errorRequest(final int status) {
    final var request = new MockHttpServletRequest();
    request.setAttribute(RequestDispatcher.ERROR_STATUS_CODE, status);
    request.setAttribute(RequestDispatcher.ERROR_REQUEST_URI, "/secret-path");
    request.setAttribute(
        RequestDispatcher.ERROR_EXCEPTION, new IllegalStateException("secret message"));
    return request;
  }
}

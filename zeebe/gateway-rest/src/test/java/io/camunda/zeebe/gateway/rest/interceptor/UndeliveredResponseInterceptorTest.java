/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.gateway.rest.interceptor;

import static org.assertj.core.api.Assertions.assertThat;

import jakarta.servlet.DispatcherType;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpServletResponseWrapper;
import java.io.IOException;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

final class UndeliveredResponseInterceptorTest {

  private final UndeliveredResponseInterceptor interceptor = new UndeliveredResponseInterceptor();
  private final AtomicInteger undelivered = new AtomicInteger();
  private final MockHttpServletRequest request = new MockHttpServletRequest();

  @BeforeEach
  void setUp() {
    // the dispatch that writes the result of an asynchronous request
    request.setDispatcherType(DispatcherType.ASYNC);
  }

  @Test
  void shouldRunTheActionWhenTheResponseCannotBeSent() {
    // given
    UndeliveredResponseInterceptor.onUndelivered(request, undelivered::incrementAndGet);

    // when
    interceptor.afterCompletion(request, brokenConnection(), new Object(), null);

    // then
    assertThat(undelivered).hasValue(1);
  }

  @Test
  void shouldRunTheActionWhenWritingTheResponseFailed() {
    // given
    UndeliveredResponseInterceptor.onUndelivered(request, undelivered::incrementAndGet);

    // when
    interceptor.afterCompletion(
        request, new MockHttpServletResponse(), new Object(), new IOException("reset"));

    // then
    assertThat(undelivered).hasValue(1);
  }

  @Test
  void shouldNotRunTheActionWhenTheResponseWasSent() {
    // given
    UndeliveredResponseInterceptor.onUndelivered(request, undelivered::incrementAndGet);

    // when
    interceptor.afterCompletion(request, new MockHttpServletResponse(), new Object(), null);

    // then
    assertThat(undelivered).hasValue(0);
  }

  @Test
  void shouldNotRunTheActionBeforeTheResultIsWritten() {
    // given - the request that starts waiting for its result
    request.setDispatcherType(DispatcherType.REQUEST);
    UndeliveredResponseInterceptor.onUndelivered(request, undelivered::incrementAndGet);

    // when
    interceptor.afterCompletion(request, brokenConnection(), new Object(), null);

    // then
    assertThat(undelivered).hasValue(0);
  }

  private static HttpServletResponse brokenConnection() {
    return new HttpServletResponseWrapper(new MockHttpServletResponse()) {
      @Override
      public void flushBuffer() throws IOException {
        throw new IOException("Connection reset by peer");
      }
    };
  }
}

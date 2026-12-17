/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.migration.es9.es;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

import co.elastic.clients.elasticsearch.ElasticsearchClient;
import co.elastic.clients.elasticsearch._types.ElasticsearchException;
import co.elastic.clients.elasticsearch._types.ErrorResponse;
import io.camunda.zeebe.util.retry.RetryConfiguration;
import java.time.Duration;
import java.util.function.Function;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.Test;

final class IndexDeleterTest {

  private final ElasticsearchClient client = mock(ElasticsearchClient.class, RETURNS_DEEP_STUBS);
  private final Fence fence = mock(Fence.class);
  private final IndexDeleter deleter = new IndexDeleter(client, new Retrier(fast()), fence);

  private static RetryConfiguration fast() {
    final var configuration = new RetryConfiguration();
    configuration.setMaxRetries(3);
    configuration.setMinRetryDelay(Duration.ofMillis(1));
    configuration.setMaxRetryDelay(Duration.ofMillis(5));
    return configuration;
  }

  private static ElasticsearchException serviceUnavailable() {
    final var response =
        ErrorResponse.of(r -> r.status(503).error(e -> e.type("unavailable").reason("x")));
    return new ElasticsearchException("endpoint", response);
  }

  @Test
  @SuppressWarnings("unchecked")
  void shouldCheckTheFenceAgainBeforeARetriedIndexDelete() throws Exception {
    // given: the first delete fails, and another pod takes the token before the retry
    doThrow(serviceUnavailable()).when(client.indices()).delete(any(Function.class));
    doNothing().doThrow(new SupersededException(false, "taken")).when(fence).check();

    // when
    final var delete = (ThrowingCallable) () -> deleter.deleteIndex("idx");

    // then: the retry stops at the fence instead of deleting
    assertThatThrownBy(delete).isInstanceOf(SupersededException.class);
    verify(client.indices(), times(1)).delete(any(Function.class));
  }

  @Test
  @SuppressWarnings("unchecked")
  void shouldCheckTheFenceAgainBeforeARetriedDataStreamDelete() throws Exception {
    // given
    doThrow(serviceUnavailable()).when(client.indices()).deleteDataStream(any(Function.class));
    doNothing().doThrow(new SupersededException(false, "taken")).when(fence).check();

    // when
    final var delete = (ThrowingCallable) () -> deleter.deleteDataStream("ds");

    // then
    assertThatThrownBy(delete).isInstanceOf(SupersededException.class);
    verify(client.indices(), times(1)).deleteDataStream(any(Function.class));
  }
}

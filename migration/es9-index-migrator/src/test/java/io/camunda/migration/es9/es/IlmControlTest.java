/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.migration.es9.es;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import co.elastic.clients.elasticsearch.ElasticsearchClient;
import co.elastic.clients.elasticsearch._types.ElasticsearchException;
import co.elastic.clients.elasticsearch._types.ErrorResponse;
import co.elastic.clients.elasticsearch._types.LifecycleOperationMode;
import co.elastic.clients.elasticsearch.ilm.ElasticsearchIlmClient;
import co.elastic.clients.elasticsearch.ilm.GetIlmStatusResponse;
import java.io.IOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;

final class IlmControlTest {

  private final ElasticsearchClient client = mock(ElasticsearchClient.class, RETURNS_DEEP_STUBS);
  private final ElasticsearchIlmClient ilmClient = client.ilm();
  private final FakeTime time = new FakeTime();
  private final IlmControl ilm =
      new IlmControl(
          client,
          new Retrier(),
          Duration.ofSeconds(3),
          new Waiter(Duration.ofSeconds(1), time, time));

  private static ElasticsearchException failure(final int status) {
    final var response =
        ErrorResponse.of(r -> r.status(status).error(e -> e.type("some_exception").reason("x")));
    return new ElasticsearchException("endpoint", response);
  }

  /** The modes that consecutive reads of the status return; the last one repeats. */
  private void statuses(final LifecycleOperationMode first, final LifecycleOperationMode... more)
      throws IOException {
    final var responses = new ArrayList<GetIlmStatusResponse>();
    for (final var mode : Stream.concat(Stream.of(first), Stream.of(more)).toList()) {
      final var response = mock(GetIlmStatusResponse.class);
      when(response.operationMode()).thenReturn(mode);
      responses.add(response);
    }
    when(ilmClient.getStatus())
        .thenReturn(
            responses.getFirst(),
            responses.subList(1, responses.size()).toArray(GetIlmStatusResponse[]::new));
  }

  @Test
  void shouldStopIlmAndReturnOnceItIsStopped() throws IOException {
    // given
    statuses(LifecycleOperationMode.Stopped);

    // when
    final var stopped = ilm.stop();

    // then
    assertThat(stopped).isTrue();
    final var order = inOrder(ilmClient);
    order.verify(ilmClient).stop();
    order.verify(ilmClient, times(1)).getStatus();
    order.verifyNoMoreInteractions();
  }

  @Test
  void shouldWaitWhileIlmIsStoppingAndStopPollingOnceItIsStopped() throws IOException {
    // given
    statuses(
        LifecycleOperationMode.Stopping,
        LifecycleOperationMode.Stopping,
        LifecycleOperationMode.Stopped);

    // when
    final var stopped = ilm.stop();

    // then
    assertThat(stopped).isTrue();
    verify(ilmClient, times(3)).getStatus();
  }

  @Test
  void shouldGiveUpWhenIlmStaysStoppingPastTheBound() throws IOException {
    // given
    statuses(LifecycleOperationMode.Stopping);

    // when
    final var stopped = ilm.stop();

    // then: polls at 0 s, 1 s, 2 s and 3 s, when the bound is spent
    assertThat(stopped).isFalse();
    verify(ilmClient, times(4)).getStatus();
  }

  @Test
  void shouldStartIlmAndWaitUntilItIsRunning() throws IOException {
    // given
    statuses(LifecycleOperationMode.Stopped, LifecycleOperationMode.Running);

    // when
    final var started = ilm.start();

    // then
    assertThat(started).isTrue();
    verify(ilmClient).start();
    verify(ilmClient, times(2)).getStatus();
  }

  @Test
  void shouldReportThatIlmDidNotStartOnANonRetryableClientError() throws IOException {
    // given: for example a missing privilege
    when(ilmClient.start()).thenThrow(failure(403));

    // when
    final var started = ilm.start();

    // then: no poll for a status that will not change
    assertThat(started).isFalse();
    verify(ilmClient, never()).getStatus();
  }

  @Test
  void shouldReportThatIlmIsNotStoppedWhenTheStatusCannotBeReadForGood() throws IOException {
    // given: for example a missing privilege
    when(ilmClient.getStatus()).thenThrow(failure(403));

    // when
    final var stopped = ilm.stop();

    // then: no poll for a status that will not change
    assertThat(stopped).isFalse();
    verify(ilmClient).getStatus();
  }

  @Test
  void shouldNotHideAnUnexpectedFailureOfTheStatusRead() throws IOException {
    // given
    when(ilmClient.getStatus()).thenThrow(failure(500));

    // when / then
    assertThatThrownBy(ilm::stop).isInstanceOf(ElasticsearchException.class);
  }

  @Test
  void shouldReportThatIlmDidNotStopOnANonRetryableClientError() throws IOException {
    // given: for example a missing privilege
    when(ilmClient.stop()).thenThrow(failure(403));

    // when
    final var stopped = ilm.stop();

    // then: no poll for a status that will not change
    assertThat(stopped).isFalse();
    verify(ilmClient, never()).getStatus();
  }

  @Test
  void shouldNotHideAnUnexpectedFailureOfTheStartRequest() throws IOException {
    // given
    when(ilmClient.start()).thenThrow(failure(500));

    // when / then
    assertThatThrownBy(ilm::start).isInstanceOf(ElasticsearchException.class);
  }

  @Test
  void shouldReportThatIlmDidNotStartWithinTheBound() throws IOException {
    // given
    statuses(LifecycleOperationMode.Stopped);

    // when
    final var started = ilm.start();

    // then
    assertThat(started).isFalse();
  }
}

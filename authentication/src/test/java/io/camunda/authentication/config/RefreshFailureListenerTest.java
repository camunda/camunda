/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.authentication.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

import com.nimbusds.jose.jwk.source.CachingJWKSetSource;
import com.nimbusds.jose.jwk.source.RefreshAheadCachingJWKSetSource.ScheduledRefreshFailed;
import com.nimbusds.jose.jwk.source.RefreshAheadCachingJWKSetSource.UnableToRefreshAheadOfExpirationEvent;
import com.nimbusds.jose.proc.SecurityContext;
import com.nimbusds.jose.util.events.Event;
import java.net.URI;
import java.util.UUID;
import java.util.concurrent.RejectedExecutionException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

/**
 * The background refresh failures Nimbus reports only through its event listener. {@code
 * ScheduledRefreshFailed} is the only signal that a refresh was never scheduled, and nothing in the
 * WireMock-based tests can make Nimbus fail to schedule, so the events are passed to the listener
 * directly.
 */
@ExtendWith(OutputCaptureExtension.class)
final class RefreshFailureListenerTest {

  private final CachingJWKSetSource<SecurityContext> source = mock(CachingJWKSetSource.class);

  @Test
  void shouldWarnOnceWhenSchedulingTheRefreshFailsWithTheRedactedEndpointAndTheFailureType(
      final CapturedOutput output) throws Exception {
    // given
    final var path = UUID.randomUUID().toString();
    final var listener =
        JWSKeySelectorFactory.refreshFailureListener(
            URI.create("http://user:s3cret@idp.example.com/" + path + "?token=s3cret").toURL());
    final var failure =
        new ScheduledRefreshFailed<>(source, new RejectedExecutionException("s3cret"), null);

    // when
    listener.notify(failure);
    listener.notify(failure);

    // then
    final var warnings = output.getOut().lines().filter(line -> line.contains(path)).toList();
    assertThat(warnings).hasSize(1);
    assertThat(warnings.getFirst())
        .contains("WARN", "Scheduling the background refresh of the JWK Set at")
        .contains("idp.example.com/" + path)
        .contains("RejectedExecutionException")
        .doesNotContain("s3cret");
  }

  @Test
  void shouldWarnOnceWhenTheRefreshAheadOfExpirationFails(final CapturedOutput output)
      throws Exception {
    // given
    final var path = UUID.randomUUID().toString();
    final var listener =
        JWSKeySelectorFactory.refreshFailureListener(
            URI.create("http://idp.example.com/" + path).toURL());
    final var failure = new UnableToRefreshAheadOfExpirationEvent<SecurityContext>(source, null);

    // when
    listener.notify(failure);
    listener.notify(failure);

    // then
    assertThat(output.getOut().lines().filter(line -> line.contains(path)))
        .singleElement()
        .asString()
        .contains("WARN", "Background refresh of the JWK Set at");
  }

  @Test
  void shouldIgnoreOtherEvents(final CapturedOutput output) throws Exception {
    // given
    final var path = UUID.randomUUID().toString();
    final var listener =
        JWSKeySelectorFactory.refreshFailureListener(
            URI.create("http://idp.example.com/" + path).toURL());

    // when an event that is not a refresh failure arrives
    listener.notify(mock(Event.class));

    // then nothing is logged
    assertThat(output.getOut()).doesNotContain(path);
  }
}

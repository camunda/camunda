/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.authentication.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.nimbusds.jose.KeySourceException;
import com.nimbusds.jose.jwk.JWK;
import com.nimbusds.jose.jwk.JWKSelector;
import com.nimbusds.jose.jwk.source.JWKSetParseException;
import com.nimbusds.jose.jwk.source.JWKSetRetrievalException;
import com.nimbusds.jose.jwk.source.JWKSource;
import com.nimbusds.jose.proc.SecurityContext;
import java.net.SocketTimeoutException;
import java.util.List;
import java.util.concurrent.Callable;
import org.apache.logging.log4j.Level;
import org.apache.logging.log4j.core.config.Configurator;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

@ExtendWith(OutputCaptureExtension.class)
final class CompositeJWKSourceTest {

  private final JWKSelector selector = mock(JWKSelector.class);
  private final JWK jwk = mock(JWK.class);

  @Test
  void shouldReturnKeysFromFirstSourceWhenNonEmpty() throws KeySourceException {
    // given
    @SuppressWarnings("unchecked")
    final JWKSource<SecurityContext> sourceA = mock(JWKSource.class);
    @SuppressWarnings("unchecked")
    final JWKSource<SecurityContext> sourceB = mock(JWKSource.class);
    when(sourceA.get(any(), any())).thenReturn(List.of(jwk));

    final var composite = new CompositeJWKSource<>(List.of(sourceA, sourceB));

    // when
    final var result = composite.get(selector, null);

    // then
    assertThat(result).containsExactly(jwk);
    verify(sourceB, never()).get(any(), any());
  }

  @Test
  void shouldFallToSecondSourceWhenFirstReturnsEmpty() throws KeySourceException {
    // given
    @SuppressWarnings("unchecked")
    final JWKSource<SecurityContext> sourceA = mock(JWKSource.class);
    @SuppressWarnings("unchecked")
    final JWKSource<SecurityContext> sourceB = mock(JWKSource.class);
    when(sourceA.get(any(), any())).thenReturn(List.of());
    when(sourceB.get(any(), any())).thenReturn(List.of(jwk));

    final var composite = new CompositeJWKSource<>(List.of(sourceA, sourceB));

    // when
    final var result = composite.get(selector, null);

    // then
    assertThat(result).containsExactly(jwk);
  }

  @Test
  void shouldFallToSecondSourceWhenFirstThrowsKeySourceException() throws KeySourceException {
    // given
    @SuppressWarnings("unchecked")
    final JWKSource<SecurityContext> sourceA = mock(JWKSource.class);
    @SuppressWarnings("unchecked")
    final JWKSource<SecurityContext> sourceB = mock(JWKSource.class);
    when(sourceA.get(any(), any())).thenThrow(new KeySourceException("source A failed"));
    when(sourceB.get(any(), any())).thenReturn(List.of(jwk));

    final var composite = new CompositeJWKSource<>(List.of(sourceA, sourceB));

    // when
    final var result = composite.get(selector, null);

    // then
    assertThat(result).containsExactly(jwk);
  }

  @Test
  void shouldRethrowLastExceptionWhenAllSourcesFail() throws KeySourceException {
    // given
    @SuppressWarnings("unchecked")
    final JWKSource<SecurityContext> sourceA = mock(JWKSource.class);
    @SuppressWarnings("unchecked")
    final JWKSource<SecurityContext> sourceB = mock(JWKSource.class);
    when(sourceA.get(any(), any())).thenThrow(new KeySourceException("source A failed"));
    when(sourceB.get(any(), any())).thenThrow(new KeySourceException("source B failed"));

    final var composite = new CompositeJWKSource<>(List.of(sourceA, sourceB));

    // when // then
    assertThatThrownBy(() -> composite.get(selector, null))
        .isInstanceOf(KeySourceException.class)
        .hasMessage("source B failed");
  }

  @ParameterizedTest(name = "unreachable source first: {0}")
  @ValueSource(booleans = {true, false})
  void shouldThrowTheRetrievalFailureWhenASourceIsUnreachableAndNoneHasTheKey(
      final boolean unreachableFirst) throws KeySourceException {
    // given
    final var unreachable = new JWKSetRetrievalException("unreachable", null);
    final var composite =
        compositeInOrder(failingWith(unreachable), answeringEmpty(), unreachableFirst);

    // when / then
    assertThatThrownBy(() -> composite.get(selector, null)).isSameAs(unreachable);
  }

  @ParameterizedTest(name = "unreachable source first: {0}")
  @ValueSource(booleans = {true, false})
  void shouldThrowTheRetrievalFailureOverAParseFailureInEitherOrder(final boolean unreachableFirst)
      throws KeySourceException {
    // given
    final var unreachable = new JWKSetRetrievalException("unreachable", null);
    final var unparsable = new JWKSetParseException("unparsable", null);
    final var composite =
        compositeInOrder(failingWith(unreachable), failingWith(unparsable), unreachableFirst);

    // when / then
    assertThatThrownBy(() -> composite.get(selector, null)).isSameAs(unreachable);
  }

  @ParameterizedTest(name = "unreachable source first: {0}")
  @ValueSource(booleans = {true, false})
  void shouldThrowTheRetrievalFailureOverAnyOtherKeySourceFailureInEitherOrder(
      final boolean unreachableFirst) throws KeySourceException {
    // given
    final var unreachable = new JWKSetRetrievalException("unreachable", null);
    final var other = new KeySourceException("not a JWK Set failure");
    final var composite =
        compositeInOrder(failingWith(unreachable), failingWith(other), unreachableFirst);

    // when / then
    assertThatThrownBy(() -> composite.get(selector, null)).isSameAs(unreachable);
  }

  @Test
  void shouldReturnEmptyWhenEverySourceAnsweredWithoutTheKey() throws KeySourceException {
    // given
    @SuppressWarnings("unchecked")
    final JWKSource<SecurityContext> sourceA = mock(JWKSource.class);
    @SuppressWarnings("unchecked")
    final JWKSource<SecurityContext> sourceB = mock(JWKSource.class);
    when(sourceA.get(any(), any())).thenReturn(List.of());
    when(sourceB.get(any(), any())).thenReturn(List.of());

    final var composite = new CompositeJWKSource<>(List.of(sourceA, sourceB));

    // when
    final var result = composite.get(selector, null);

    // then
    assertThat(result).isEmpty();
  }

  @Test
  void shouldWorkWithSingleSource() throws KeySourceException {
    // given
    @SuppressWarnings("unchecked")
    final JWKSource<SecurityContext> source = mock(JWKSource.class);
    when(source.get(any(), any())).thenReturn(List.of(jwk));

    final var composite = new CompositeJWKSource<>(List.of(source));

    // when
    final var result = composite.get(selector, null);

    // then
    assertThat(result).containsExactly(jwk);
  }

  @Test
  void shouldHandleNullReturnFromSourceAsEmpty() throws KeySourceException {
    // given
    @SuppressWarnings("unchecked")
    final JWKSource<SecurityContext> sourceA = mock(JWKSource.class);
    @SuppressWarnings("unchecked")
    final JWKSource<SecurityContext> sourceB = mock(JWKSource.class);
    when(sourceA.get(any(), any())).thenReturn(null);
    when(sourceB.get(any(), any())).thenReturn(List.of(jwk));

    final var composite = new CompositeJWKSource<>(List.of(sourceA, sourceB));

    // when
    final var result = composite.get(selector, null);

    // then
    assertThat(result).containsExactly(jwk);
  }

  @Test
  void shouldPreserveImmutabilityOfSourceList() throws KeySourceException {
    // given
    @SuppressWarnings("unchecked")
    final JWKSource<SecurityContext> source = mock(JWKSource.class);
    when(source.get(any(), any())).thenReturn(List.of(jwk));

    final var mutableList = new java.util.ArrayList<JWKSource<SecurityContext>>();
    mutableList.add(source);
    final var composite = new CompositeJWKSource<>(mutableList);

    // when - modify the original list after construction
    mutableList.clear();

    // then - composite should still work with the original source
    final var result = composite.get(selector, null);
    assertThat(result).containsExactly(jwk);
  }

  @Test
  @DisplayName("Empty sources list should return empty on get()")
  void shouldReturnEmptyWhenConstructedWithNoSources() throws KeySourceException {
    // given
    final var composite = new CompositeJWKSource<SecurityContext>(List.of());

    // when
    final var result = composite.get(selector, null);

    // then
    assertThat(result).isEmpty();
  }

  @Test
  @DisplayName("Three sources: key found at third after first two return empty")
  void shouldFallThroughMultipleSourcesToFindKey() throws KeySourceException {
    // given
    @SuppressWarnings("unchecked")
    final JWKSource<SecurityContext> sourceA = mock(JWKSource.class);
    @SuppressWarnings("unchecked")
    final JWKSource<SecurityContext> sourceB = mock(JWKSource.class);
    @SuppressWarnings("unchecked")
    final JWKSource<SecurityContext> sourceC = mock(JWKSource.class);
    when(sourceA.get(any(), any())).thenReturn(List.of());
    when(sourceB.get(any(), any())).thenReturn(List.of());
    when(sourceC.get(any(), any())).thenReturn(List.of(jwk));

    final var composite = new CompositeJWKSource<>(List.of(sourceA, sourceB, sourceC));

    // when
    final var result = composite.get(selector, null);

    // then
    assertThat(result).containsExactly(jwk);
  }

  @Test
  @DisplayName("Three sources: first throws, second empty, third returns keys")
  void shouldHandleMixedFailureModesAcrossMultipleSources() throws KeySourceException {
    // given
    @SuppressWarnings("unchecked")
    final JWKSource<SecurityContext> sourceA = mock(JWKSource.class);
    @SuppressWarnings("unchecked")
    final JWKSource<SecurityContext> sourceB = mock(JWKSource.class);
    @SuppressWarnings("unchecked")
    final JWKSource<SecurityContext> sourceC = mock(JWKSource.class);
    when(sourceA.get(any(), any())).thenThrow(new KeySourceException("source A network error"));
    when(sourceB.get(any(), any())).thenReturn(List.of());
    when(sourceC.get(any(), any())).thenReturn(List.of(jwk));

    final var composite = new CompositeJWKSource<>(List.of(sourceA, sourceB, sourceC));

    // when
    final var result = composite.get(selector, null);

    // then
    assertThat(result).containsExactly(jwk);
  }

  @Test
  @DisplayName("RuntimeException from source propagates immediately without trying next sources")
  void shouldPropagateRuntimeExceptionWithoutCatching() throws KeySourceException {
    // given
    @SuppressWarnings("unchecked")
    final JWKSource<SecurityContext> sourceA = mock(JWKSource.class);
    @SuppressWarnings("unchecked")
    final JWKSource<SecurityContext> sourceB = mock(JWKSource.class);
    when(sourceA.get(any(), any())).thenThrow(new NullPointerException("unexpected NPE"));

    final var composite = new CompositeJWKSource<>(List.of(sourceA, sourceB));

    // when // then — RuntimeException is NOT caught, propagates immediately
    assertThatThrownBy(() -> composite.get(selector, null))
        .isInstanceOf(NullPointerException.class)
        .hasMessage("unexpected NPE");
    verify(sourceB, never()).get(any(), any());
  }

  @Test
  @DisplayName("Short-circuit: when first source has keys, second and third are never called")
  void shouldShortCircuitAndNotCallRemainingSourcesAfterMatch() throws KeySourceException {
    // given
    @SuppressWarnings("unchecked")
    final JWKSource<SecurityContext> sourceA = mock(JWKSource.class);
    @SuppressWarnings("unchecked")
    final JWKSource<SecurityContext> sourceB = mock(JWKSource.class);
    @SuppressWarnings("unchecked")
    final JWKSource<SecurityContext> sourceC = mock(JWKSource.class);
    when(sourceA.get(any(), any())).thenReturn(List.of(jwk));

    final var composite = new CompositeJWKSource<>(List.of(sourceA, sourceB, sourceC));

    // when
    final var result = composite.get(selector, null);

    // then
    assertThat(result).containsExactly(jwk);
    verify(sourceB, never()).get(any(), any());
    verify(sourceC, never()).get(any(), any());
  }

  @Test
  void shouldLogAFailingSourceAtDebugWithItsExceptionTypesButNeitherMessageNorStackTrace(
      final CapturedOutput output) throws Exception {
    // given a failing source whose message quotes the endpoint with credentials
    @SuppressWarnings("unchecked")
    final JWKSource<SecurityContext> failing = mock(JWKSource.class);
    @SuppressWarnings("unchecked")
    final JWKSource<SecurityContext> working = mock(JWKSource.class);
    when(failing.get(any(), any()))
        .thenThrow(
            new KeySourceException(
                "failed for http://user:s3cret@idp.example.com/certs",
                new SocketTimeoutException("s3cret")));
    when(working.get(any(), any())).thenReturn(List.of(jwk));
    final var composite = new CompositeJWKSource<>(List.of(failing, working));

    // when
    atDebug(() -> composite.get(selector, null));

    // then
    assertThat(sourceFailureLines(output))
        .singleElement()
        .satisfies(
            line ->
                assertThat(line)
                    .contains(" DEBUG ")
                    .contains(
                        "(KeySourceException <- SocketTimeoutException), trying next source"));
    assertThat(output.getAll()).doesNotContain("s3cret").doesNotContain("\tat ");
  }

  @Test
  void shouldLogTheLastFailingSourceAtDebugAndNotAtWarn(final CapturedOutput output)
      throws Exception {
    // given
    @SuppressWarnings("unchecked")
    final JWKSource<SecurityContext> failing = mock(JWKSource.class);
    when(failing.get(any(), any())).thenThrow(new KeySourceException("down"));
    final var composite = new CompositeJWKSource<>(List.of(failing));

    // when
    atDebug(
        () ->
            assertThatThrownBy(() -> composite.get(selector, null))
                .isInstanceOf(KeySourceException.class));

    // then
    assertThat(sourceFailureLines(output))
        .singleElement()
        .satisfies(
            line ->
                assertThat(line)
                    .contains(" DEBUG ")
                    .contains("(KeySourceException); no further sources to try"));
  }

  /**
   * Runs the call with this class's logger at DEBUG, then clears the level so the logger inherits
   * again, whatever level other tests configure for the package.
   */
  private static void atDebug(final Callable<?> call) throws Exception {
    final var loggerName = CompositeJWKSource.class.getName();
    Configurator.setLevel(loggerName, Level.DEBUG);
    try {
      call.call();
    } finally {
      Configurator.setLevel(loggerName, (Level) null);
    }
  }

  private static CompositeJWKSource<SecurityContext> compositeInOrder(
      final JWKSource<SecurityContext> unreachable,
      final JWKSource<SecurityContext> other,
      final boolean unreachableFirst) {
    return new CompositeJWKSource<>(
        unreachableFirst ? List.of(unreachable, other) : List.of(other, unreachable));
  }

  private static JWKSource<SecurityContext> failingWith(final KeySourceException failure) {
    return (jwkSelector, context) -> {
      throw failure;
    };
  }

  private static JWKSource<SecurityContext> answeringEmpty() {
    return (jwkSelector, context) -> List.of();
  }

  private static List<String> sourceFailureLines(final CapturedOutput output) {
    return output.getAll().lines().filter(line -> line.contains("JWK source [")).toList();
  }
}

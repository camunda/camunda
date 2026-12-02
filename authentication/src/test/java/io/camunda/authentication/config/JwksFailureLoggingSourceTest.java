/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.authentication.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

import com.nimbusds.jose.KeySourceException;
import com.nimbusds.jose.jwk.JWK;
import com.nimbusds.jose.jwk.JWKMatcher;
import com.nimbusds.jose.jwk.JWKSelector;
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator;
import com.nimbusds.jose.jwk.source.JWKSetParseException;
import com.nimbusds.jose.jwk.source.JWKSetRetrievalException;
import com.nimbusds.jose.jwk.source.JWKSource;
import com.nimbusds.jose.proc.SecurityContext;
import java.io.IOException;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

@ExtendWith(OutputCaptureExtension.class)
final class JwksFailureLoggingSourceTest {

  private static final JWKSelector SELECTOR = new JWKSelector(new JWKMatcher.Builder().build());

  private static final String WARNING = "could not be retrieved";

  @Test
  void shouldWarnOnceWithTheRedactedEndpointAndTheFailureTypesAndRethrowUnchanged(
      final CapturedOutput output) throws Exception {
    // given
    final var failure =
        new JWKSetRetrievalException(
            "Retrieval of JWK set failed: http://user:s3cret@idp.example.com/certs",
            new SocketTimeoutException("Read timed out s3cret"));
    final var path = UUID.randomUUID().toString();
    final var source = sourceFailingWith(failure, "http://user:s3cret@idp.example.com/" + path);

    // when
    final var first = catchThrown(source);
    final var second = catchThrown(source);

    // then
    assertThat(first).isSameAs(failure);
    assertThat(second).isSameAs(failure);
    final var warnings = warningsFor(output, path);
    assertThat(warnings).hasSize(1);
    assertThat(warnings.getFirst())
        .contains("WARN")
        .contains("'http://…@idp.example.com/" + path + "'")
        .contains("JWKSetRetrievalException <- SocketTimeoutException")
        .doesNotContain("s3cret");
    assertThat(output.getAll()).doesNotContain("s3cret").doesNotContain("\tat ");
  }

  @Test
  void shouldWarnForEachEndpointSeparately(final CapturedOutput output) throws Exception {
    // given
    final var failure = new JWKSetRetrievalException("down", new IOException());
    final var path = UUID.randomUUID().toString();
    final var first = sourceFailingWith(failure, "http://one.example.com/" + path);
    final var second = sourceFailingWith(failure, "http://two.example.com/" + path);

    // when
    catchThrown(first);
    catchThrown(second);

    // then
    assertThat(warningsFor(output, path))
        .hasSize(2)
        .anyMatch(line -> line.contains("one.example.com"))
        .anyMatch(line -> line.contains("two.example.com"));
  }

  @Test
  void shouldNotWarnAboutAnEndpointThatAnsweredWithAnUnparsableJwkSet(final CapturedOutput output)
      throws Exception {
    // given
    final var failure = new JWKSetParseException("not a JWK Set", new IOException());
    final var path = UUID.randomUUID().toString();
    final var source = sourceFailingWith(failure, "http://idp.example.com/" + path);

    // when
    final var thrown = catchThrown(source);

    // then
    assertThat(thrown).isSameAs(failure);
    assertThat(warningsFor(output, path)).isEmpty();
  }

  @Test
  void shouldReturnTheKeysOfTheDelegateWithoutLogging(final CapturedOutput output)
      throws Exception {
    // given
    final List<JWK> delegateKeys = List.of(new RSAKeyGenerator(2048).keyID("kid").generate());
    final JWKSource<SecurityContext> delegate = (selector, context) -> delegateKeys;
    final var path = UUID.randomUUID().toString();
    final var source =
        new JwksFailureLoggingSource<>(
            delegate, URI.create("http://idp.example.com/" + path).toURL());

    // when
    final var keys = source.get(SELECTOR, null);

    // then
    assertThat(keys).isSameAs(delegateKeys);
    assertThat(warningsFor(output, path)).isEmpty();
  }

  private static JwksFailureLoggingSource<SecurityContext> sourceFailingWith(
      final KeySourceException failure, final String url) throws Exception {
    final JWKSource<SecurityContext> delegate =
        (selector, context) -> {
          throw failure;
        };
    return new JwksFailureLoggingSource<>(delegate, URI.create(url).toURL());
  }

  /** The WARN lines about this test's own endpoint, so output from elsewhere cannot count. */
  private static List<String> warningsFor(final CapturedOutput output, final String path) {
    return output
        .getAll()
        .lines()
        .filter(line -> line.contains(WARNING) && line.contains(path))
        .toList();
  }

  private static Throwable catchThrown(final JwksFailureLoggingSource<SecurityContext> source) {
    return catchThrowable(() -> source.get(SELECTOR, null));
  }
}

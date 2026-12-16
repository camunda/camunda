/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.configuration;

import static org.assertj.core.api.Assertions.assertThat;

import net.jqwik.api.Arbitraries;
import net.jqwik.api.Arbitrary;
import net.jqwik.api.Combinators;
import net.jqwik.api.ForAll;
import net.jqwik.api.Property;
import net.jqwik.api.Provide;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

final class ConfigurationSecretReferenceTest {

  @Test
  void shouldParseAReference() {
    // when
    final var reference = ConfigurationSecretReference.parse("secret:es-password_2");

    // then
    assertThat(reference).contains(new ConfigurationSecretReference("es-password_2"));
  }

  @ParameterizedTest
  @ValueSource(strings = {"secret:", "secret:es password", "secret:es.password", "secret:es/a"})
  void shouldNotParseAMalformedReference(final String value) {
    // when
    final var reference = ConfigurationSecretReference.parse(value);

    // then
    assertThat(ConfigurationSecretReference.isReference(value)).isTrue();
    assertThat(reference).isEmpty();
  }

  @ParameterizedTest
  @ValueSource(strings = {"password", "my-secret:value", " secret:es-password", "SECRET:x"})
  void shouldNotTakeALiteralForAReference(final String value) {
    // when
    final var isReference = ConfigurationSecretReference.isReference(value);

    // then
    assertThat(isReference).isFalse();
  }

  @Property
  void shouldParseEveryWellFormedReference(@ForAll("names") final String name) {
    // when
    final var reference = ConfigurationSecretReference.parse("secret:" + name);

    // then
    assertThat(reference).contains(new ConfigurationSecretReference(name));
    assertThat(reference.orElseThrow()).hasToString("secret:" + name);
  }

  @Property
  void shouldNotParseANameWithAnyOtherCharacter(@ForAll("malformedNames") final String name) {
    // when
    final var value = "secret:" + name;

    // then
    assertThat(ConfigurationSecretReference.isReference(value)).isTrue();
    assertThat(ConfigurationSecretReference.parse(value)).isEmpty();
  }

  @Property
  void shouldTakeAValueWithAReferenceFurtherInForALiteral(
      @ForAll("prefixes") final String prefix, @ForAll("names") final String name) {
    // when
    final var value = prefix + "secret:" + name;

    // then
    assertThat(ConfigurationSecretReference.isReference(value)).isFalse();
    assertThat(ConfigurationSecretReference.parse(value)).isEmpty();
  }

  @Provide
  Arbitrary<String> names() {
    return Arbitraries.strings().alpha().numeric().withChars('_', '-').ofMinLength(1);
  }

  @Provide
  Arbitrary<String> malformedNames() {
    final var otherCharacter =
        Arbitraries.chars()
            .filter(c -> !(isAsciiLetterOrDigit(c) || c == '_' || c == '-'))
            .map(String::valueOf);
    final var partOfName =
        Arbitraries.strings().alpha().numeric().withChars('_', '-').ofMinLength(0);
    return Combinators.combine(partOfName, otherCharacter, partOfName)
        .as((before, other, after) -> before + other + after);
  }

  @Provide
  Arbitrary<String> prefixes() {
    return Arbitraries.strings().ofMinLength(1);
  }

  private static boolean isAsciiLetterOrDigit(final char c) {
    return (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9');
  }
}

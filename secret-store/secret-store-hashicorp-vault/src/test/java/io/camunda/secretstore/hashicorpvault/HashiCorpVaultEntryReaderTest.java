/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.secretstore.hashicorpvault;

import static org.assertj.core.api.Assertions.assertThat;

import io.camunda.secretstore.SecretErrorCode;
import io.camunda.secretstore.SecretResolutionResult.Failed;
import io.camunda.secretstore.SecretResolutionResult.Resolved;
import io.camunda.secretstore.hashicorpvault.HashiCorpVaultEntryReader.Found;
import io.github.jopenlibs.vault.json.Json;
import io.github.jopenlibs.vault.json.JsonArray;
import io.github.jopenlibs.vault.json.JsonObject;
import java.util.stream.Stream;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestFactory;

final class HashiCorpVaultEntryReaderTest {

  @Test
  void shouldNotPrintTheValuesOfAFoundEntry() {
    // given
    final var found = new Found(new JsonObject().add("key", "a-secret-value"));

    // when
    final var text = found.toString();

    // then: a log line or an assertion message that prints the entry must not leak it
    assertThat(text).doesNotContain("a-secret-value").doesNotContain("key");
  }

  // The texts below are what both resolvers report, so #71207 changes them in one place.

  @Test
  void shouldReturnTheTextOfTheFieldAsItIs() {
    // given
    final var data = new JsonObject().add("key", " a\nb ");

    // when
    final var result = HashiCorpVaultEntryReader.fieldResult("n", data, "key", "m", "t");

    // then
    assertThat(result).isEqualTo(new Resolved(" a\nb "));
  }

  @TestFactory
  Stream<DynamicTest> shouldReportAMissingOrNullFieldAsNotFoundWithTheGivenWords() {
    return Cases.each(
        Stream.of("absent", "nothing"),
        field -> {
          // given
          final var data = new JsonObject().add("nothing", Json.NULL).add("other", "x");

          // when
          final var result =
              HashiCorpVaultEntryReader.fieldResult("n", data, field, "no field", "t");

          // then
          assertThat(result)
              .isEqualTo(
                  new Failed(SecretErrorCode.NOT_FOUND, "Secret not found: n (no field)", null));
        });
  }

  @Test
  void shouldReportAnEmptyValueAsNotFound() {
    // given
    final var data = new JsonObject().add("key", "");

    // when
    final var result = HashiCorpVaultEntryReader.fieldResult("n", data, "key", "m", "t");

    // then
    assertThat(result)
        .isEqualTo(
            new Failed(
                SecretErrorCode.NOT_FOUND, "Secret not found: n (its value is empty)", null));
  }

  @TestFactory
  Stream<DynamicTest> shouldReportAValueThatIsNotTextAsInvalidWithoutPrintingIt() {
    return Cases.each(
        Stream.of("number", "bool", "array", "object"),
        field -> {
          // given
          final var data =
              new JsonObject()
                  .add("number", 42)
                  .add("bool", true)
                  .add("array", new JsonArray().add("a-secret-value"))
                  .add("object", new JsonObject().add("x", "a-secret-value"));

          // when
          final var result =
              HashiCorpVaultEntryReader.fieldResult("n", data, field, "m", "not text");

          // then
          assertThat(result)
              .isEqualTo(
                  new Failed(
                      SecretErrorCode.INVALID_REF, "Invalid secret reference: n (not text)", null));
        });
  }

  @Test
  void shouldNameTheSecretWhenNotFoundOrDenied() {
    // when, then
    assertThat(HashiCorpVaultEntryReader.notFound("n"))
        .isEqualTo(new Failed(SecretErrorCode.NOT_FOUND, "Secret not found: n", null));
    assertThat(HashiCorpVaultEntryReader.denied("n"))
        .isEqualTo(
            new Failed(
                SecretErrorCode.ACCESS_DENIED,
                "Access denied for secret: n (check the policy of the store's role)",
                null));
  }
}

/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.secretstore.hashicorpvault;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

import io.camunda.secretstore.SecretErrorCode;
import io.camunda.secretstore.SecretResolutionResult.Failed;
import io.camunda.secretstore.SecretResolutionResult.Resolved;
import io.camunda.secretstore.SecretStoreUnavailableException;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.stream.Stream;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestFactory;

/**
 * {@link ContainerSecretResolver} through the store, against a {@link StubVault}. As for the
 * one-by-one resolver, every read route is an exact path and every test that matters for the path
 * asserts the raw path of each request.
 *
 * <p>What Vault answers for the entry (rows) decides first, the field of a name second:
 *
 * <pre>
 * entry answer       | name with a field    | name without one / empty | name not text | empty name
 * 200 with data      | Resolved             | NOT_FOUND, that name     | INVALID_REF   | INVALID_REF, no read
 * 404                | NOT_FOUND, every name (one read)                                | INVALID_REF, no read
 * 403 (token valid)  | ACCESS_DENIED, every name (one read, one token check)           | INVALID_REF, no read
 * 503, no data       | throws for the whole call                                       | -
 * no names or only "" | no read at all
 * </pre>
 */
final class HashiCorpVaultContainerResolverTest {

  private static final Duration PATIENCE = Duration.ofSeconds(10);
  private static final String MARKER = "MARKER-FROM-VAULTS-BODY";
  private static final String DENIED = "{\"errors\":[\"permission denied " + MARKER + "\"]}";
  private static final String LOOKUP = "/v1/auth/token/lookup-self";
  private static final Failed EMPTY_NAME_REFUSED =
      new Failed(
          SecretErrorCode.INVALID_REF,
          "Invalid secret reference: a reference must not be empty",
          null);

  // one entry for the field cases; the array and the object hold a marker that no message may carry
  private static final String FIELDS =
      "{\"ok\":\"fine\",\"API_KEY\":\"upper\",\"api_key\":\"lower\",\"gone\":null,\"empty\":\"\","
          + "\"blank\":\"  \",\"multi\":\"a\\nb\\n\",\"number\":42,\"bool\":true,"
          + "\"array\":[\""
          + MARKER
          + "\"],\"object\":{\"x\":\""
          + MARKER
          + "\"}}";

  private static final Function<String, @Nullable String> ENVIRONMENT =
      name -> "TOKEN".equals(name) ? "t1" : "s";

  /**
   * KV version, prefix, container path, and the path Vault must see. The field setting is set to a
   * field that is in the entry but not requested: it must not be read.
   */
  @TestFactory
  Stream<DynamicTest> shouldReadTheEntryOnceForAllNamesAndTakeEachNameAsItsField() {
    return Cases.each(
        Stream.of(
            new Layout(1, null, "app", "/v1/secret/app"),
            new Layout(2, null, "app", "/v1/secret/data/app"),
            new Layout(2, "camunda/", "app/ERP", "/v1/secret/data/camunda/app/ERP"),
            new Layout(2, "camunda", "app/ERP", "/v1/secret/data/camundaapp/ERP"),
            new Layout(2, null, "my app/100%", "/v1/secret/data/my%20app/100%25"),
            new Layout(1, "camunda/", "app", "/v1/secret/camunda/app")),
        layout -> {
          // given
          try (final var running =
              running(
                  config -> {
                    config.kvVersion = layout.kvVersion();
                    config.pathPrefix = layout.pathPrefix();
                    config.containerPath = layout.containerPath();
                    config.field = "password";
                  })) {
            final var data = "{\"user\":\"u\",\"token\":\"t\",\"password\":\"not requested\"}";
            running.vault.answeringExactly(
                layout.rawPath(), 200, layout.kvVersion() == 1 ? kv1(data) : kv2(data));

            // when
            final var results = running.store.resolve(Set.of("user", "token"));

            // then
            assertThat(results).containsOnlyKeys("user", "token");
            assertThat(results.get("user")).isEqualTo(new Resolved("u"));
            assertThat(results.get("token")).isEqualTo(new Resolved("t"));
            assertThat(paths(running.vault)).containsExactly(layout.rawPath());
          }
        });
  }

  @Test
  void shouldRefuseOnlyTheEmptyNameAndReadTheEntryOnceForTheOthers() throws Exception {
    // given: a field name is no path segment, so what one-by-one mode refuses is a field here
    try (final var running = running(config -> config.containerPath = "app")) {
      running.vault.answeringExactly(
          "/v1/secret/data/app",
          200,
          kv2("{\"my key\":\"a\",\"a/b\":\"b\",\"..\":\"c\",\"ü\":\"d\",\"\":\"e\"}"));

      // when
      final var results = running.store.resolve(Set.of("", "my key", "a/b", "..", "ü"));

      // then: the empty name is refused although the entry holds a field of that name
      assertThat(results)
          .isEqualTo(
              Map.of(
                  "",
                  EMPTY_NAME_REFUSED,
                  "my key",
                  new Resolved("a"),
                  "a/b",
                  new Resolved("b"),
                  "..",
                  new Resolved("c"),
                  "ü",
                  new Resolved("d")));
      assertThat(paths(running.vault)).containsExactly("/v1/secret/data/app");
    }
  }

  @TestFactory
  Stream<DynamicTest> shouldReportAMissingOrNullFieldAsNotFoundForThatNameOnly() {
    return Cases.each(
        Stream.of("missing", "gone", "Api_Key"),
        name -> {
          // given
          try (final var running = running(config -> config.containerPath = "app")) {
            running.vault.answeringExactly("/v1/secret/data/app", 200, kv2(FIELDS));

            // when
            final var results = running.store.resolve(Set.of(name, "ok"));

            // then: the case of a name counts, and one name does not decide another
            assertThat(results.get(name))
                .isEqualTo(
                    new Failed(
                        SecretErrorCode.NOT_FOUND,
                        "Secret not found: "
                            + name
                            + " (the container entry has no field of that name)",
                        null));
            assertThat(results.get("ok")).isEqualTo(new Resolved("fine"));
            assertThat(paths(running.vault)).containsExactly("/v1/secret/data/app");
          }
        });
  }

  @Test
  void shouldReportAnEmptyValueAsNotFoundForThatNameOnly() throws Exception {
    // given
    try (final var running = running(config -> config.containerPath = "app")) {
      running.vault.answeringExactly("/v1/secret/data/app", 200, kv2(FIELDS));

      // when
      final var results = running.store.resolve(Set.of("empty", "ok"));

      // then
      assertThat(results.get("empty"))
          .isEqualTo(
              new Failed(
                  SecretErrorCode.NOT_FOUND, "Secret not found: empty (its value is empty)", null));
      assertThat(results.get("ok")).isEqualTo(new Resolved("fine"));
    }
  }

  @TestFactory
  Stream<DynamicTest> shouldReportAValueThatIsNotTextAsInvalidForThatNameOnly() {
    return Cases.each(
        Stream.of("number", "bool", "array", "object"),
        name -> {
          // given
          try (final var running = running(config -> config.containerPath = "app")) {
            running.vault.answeringExactly("/v1/secret/data/app", 200, kv2(FIELDS));

            // when
            final var results = running.store.resolve(Set.of(name, "ok"));

            // then: the exact message holds no marker of the array or the object
            assertThat(results.get(name))
                .isEqualTo(
                    new Failed(
                        SecretErrorCode.INVALID_REF,
                        "Invalid secret reference: " + name + " (the field is not text)",
                        null));
            assertThat(results.get("ok")).isEqualTo(new Resolved("fine"));
          }
        });
  }

  @Test
  void shouldReturnTextAsVaultHoldsItAndTakeTheCaseOfTheName() throws Exception {
    // given
    try (final var running = running(config -> config.containerPath = "app")) {
      running.vault.answeringExactly("/v1/secret/data/app", 200, kv2(FIELDS));

      // when
      final var results = running.store.resolve(Set.of("API_KEY", "api_key", "blank", "multi"));

      // then
      assertThat(results)
          .isEqualTo(
              Map.of(
                  "API_KEY",
                  new Resolved("upper"),
                  "api_key",
                  new Resolved("lower"),
                  "blank",
                  new Resolved("  "),
                  "multi",
                  new Resolved("a\nb\n")));
    }
  }

  @Test
  void shouldReportAMissingEntryAsNotFoundForEveryNameAfterOneRead() throws Exception {
    // given
    try (final var running = running(config -> config.containerPath = "app")) {
      running.vault.answeringExactly("/v1/secret/data/app", 404, "{\"errors\":[]}");

      // when
      final var results = running.store.resolve(Set.of("a", "b"));

      // then
      for (final var name : List.of("a", "b")) {
        assertThat(results.get(name))
            .isEqualTo(new Failed(SecretErrorCode.NOT_FOUND, "Secret not found: " + name, null));
      }
      assertThat(paths(running.vault)).containsExactly("/v1/secret/data/app");
    }
  }

  @Test
  void shouldReportADeniedEntryAsAccessDeniedForEveryNameAfterOneRead() throws Exception {
    // given: a token Vault accepts (lookup-self answers 200) and an entry its policy denies
    try (final var running = running(config -> config.containerPath = "app")) {
      running.vault.answeringExactly("/v1/secret/data/app", 403, DENIED);

      // when
      final var results = running.store.resolve(Set.of("a", "b", ""));

      // then: one read and one check of the token, no sign-in, no second read. The empty name is
      // still refused, not reported as denied
      for (final var name : List.of("a", "b")) {
        assertThat(results.get(name))
            .isEqualTo(
                new Failed(
                    SecretErrorCode.ACCESS_DENIED,
                    "Access denied for secret: " + name + " (check the policy of the store's role)",
                    null));
      }
      assertThat(results.get("")).isEqualTo(EMPTY_NAME_REFUSED);
      assertThat(paths(running.vault)).containsExactly("/v1/secret/data/app", LOOKUP);
    }
  }

  @Test
  void shouldNotReadTheEntryWhenThereIsNoNameToResolve() throws Exception {
    // given
    try (final var running = running(config -> config.containerPath = "app")) {
      running.vault.answeringExactly("/v1/secret/data/app", 200, kv2("{\"a\":\"x\"}"));

      // when
      final var none = running.store.resolve(Set.of());
      final var onlyEmpty = running.store.resolve(Set.of(""));

      // then
      assertThat(none).isEmpty();
      assertThat(onlyEmpty).isEqualTo(Map.of("", EMPTY_NAME_REFUSED));
      assertThat(paths(running.vault)).isEmpty();

      // and the same entry is read as soon as one name is to be resolved
      assertThat(running.store.resolve(Set.of("a")).get("a")).isEqualTo(new Resolved("x"));
      assertThat(paths(running.vault)).containsExactly("/v1/secret/data/app");
    }
  }

  @Test
  void shouldThrowForTheWholeCallWhenTheEntryCannotBeRead() throws Exception {
    // given: Vault is sealed, with its own words in the body
    try (final var running = running(config -> config.containerPath = "app")) {
      running.vault.answeringExactly(
          "/v1/secret/data/app", 503, "{\"errors\":[\"" + MARKER + "\"]}");

      // when, then: no partial map, and nothing from Vault's body in the message
      assertThatThrownBy(() -> running.store.resolve(Set.of("a", "b")))
          .isInstanceOf(SecretStoreUnavailableException.class)
          .hasNoCause()
          .hasMessage("HashiCorp Vault is unavailable: cannot read a secret: HTTP 503");
    }
  }

  /** What a proxy or a mismatched kv-version gives, all with status 200. */
  @TestFactory
  Stream<DynamicTest> shouldThrowForAnAnswerThatHoldsNoSecretData() {
    return Cases.each(
        Stream.of(
            "<html><body>login</body></html>", "", "{}", "{\"data\":null}", kv1("{\"a\":\"x\"}")),
        body -> {
          // given
          try (final var running = running(config -> config.containerPath = "app")) {
            running.vault.answeringExactly("/v1/secret/data/app", 200, body);

            // when, then: not "not found", which the engine would not retry
            assertThatThrownBy(() -> running.store.resolve(Set.of("a")))
                .isInstanceOf(SecretStoreUnavailableException.class)
                .hasMessage(
                    "HashiCorp Vault is unavailable: the answer to reading a secret holds no"
                        + " secret data");
          }
        });
  }

  // --- helpers ---

  /** A signed-in store on a new stub, using the token method. */
  private static Running running(final Consumer<TestConfig> tweak) throws Exception {
    final var vault = StubVault.http();
    try {
      final var config = TestConfig.at(vault.address("http"));
      config.tokenFile = null;
      config.tokenEnv = "TOKEN";
      tweak.accept(config);
      final var store =
          HashiCorpVaultSecretStore.fromConfig(
              StoreIdentity.DEFAULT,
              config.build(),
              ENVIRONMENT,
              new SimpleMeterRegistry(),
              StartupCheck.NONE);
      try {
        await()
            .atMost(PATIENCE)
            .pollDelay(Duration.ZERO)
            .ignoreException(SecretStoreUnavailableException.class)
            .untilAsserted(() -> store.resolve(Set.of()));
      } catch (final Throwable e) {
        store.close();
        throw e;
      }
      return new Running(vault, store);
    } catch (final Throwable e) {
      vault.close();
      throw e;
    }
  }

  private static String kv1(final String data) {
    return "{\"data\":" + data + "}";
  }

  private static String kv2(final String data) {
    return "{\"data\":{\"data\":" + data + ",\"metadata\":{\"version\":1}}}";
  }

  private static List<String> paths(final StubVault vault) {
    return vault.requests().stream().map(StubVault.Request::rawPath).toList();
  }

  private record Layout(
      int kvVersion, @Nullable String pathPrefix, String containerPath, String rawPath) {}

  private record Running(StubVault vault, HashiCorpVaultSecretStore store)
      implements AutoCloseable {

    @Override
    public void close() {
      store.close();
      vault.close();
    }
  }
}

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
import io.camunda.secretstore.SecretResolutionResult;
import io.camunda.secretstore.SecretResolutionResult.Failed;
import io.camunda.secretstore.SecretResolutionResult.Resolved;
import io.camunda.secretstore.SecretStoreUnavailableException;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.function.Function;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;

/**
 * {@link OneByOneSecretResolver} through the store, against a {@link StubVault}. Every read route
 * is an exact path ({@link StubVault#answeringExactly}), and every test that matters for the path
 * asserts the raw path of each request, so a route cannot answer another entry by accident.
 */
final class HashiCorpVaultOneByOneResolverTest {

  private static final Duration PATIENCE = Duration.ofSeconds(10);
  private static final Duration MIN_DELAY = Duration.ofMillis(10);
  private static final Duration MAX_DELAY = Duration.ofMillis(100);
  private static final String MARKER = "MARKER-FROM-VAULTS-BODY";
  private static final String DENIED = "{\"errors\":[\"permission denied " + MARKER + "\"]}";
  private static final String LOGIN = "/v1/auth/approle/login";
  private static final String LOOKUP = "/v1/auth/token/lookup-self";
  private static final Function<String, @Nullable String> ENVIRONMENT =
      name -> "TOKEN".equals(name) ? "t1" : "s";

  // --- the value, KV version, path ---

  @Test
  void shouldReturnTheFieldOfTheEntryOnKvVersionOneAndTwo() throws Exception {
    // given
    try (final var v1 = running(config -> config.kvVersion = 1);
        final var v2 = running(config -> config.kvVersion = 2)) {
      v1.vault.answeringExactly("/v1/secret/API_KEY", 200, kv1("{\"value\":\"one\"}"));
      v2.vault.answeringExactly("/v1/secret/data/API_KEY", 200, kv2("{\"value\":\"two\"}"));

      // when
      final var onV1 = v1.store.resolve(Set.of("API_KEY"));
      final var onV2 = v2.store.resolve(Set.of("API_KEY"));

      // then
      assertThat(onV1.get("API_KEY")).isEqualTo(new Resolved("one"));
      assertThat(onV2.get("API_KEY")).isEqualTo(new Resolved("two"));
      assertThat(paths(v1.vault)).containsExactly("/v1/secret/API_KEY");
      assertThat(paths(v2.vault)).containsExactly("/v1/secret/data/API_KEY");
    }
  }

  @Test
  void shouldPutDataAfterTheWholeMountOnKvVersionTwoOnly() throws Exception {
    // given: a mount of two segments
    try (final var v1 = running(config -> config.kvVersion = 1, "kv/team-a");
        final var v2 = running(config -> config.kvVersion = 2, "kv/team-a")) {
      v1.vault.answeringExactly("/v1/kv/team-a/NAME", 200, kv1("{\"value\":\"one\"}"));
      v2.vault.answeringExactly("/v1/kv/team-a/data/NAME", 200, kv2("{\"value\":\"two\"}"));

      // when
      final var onV1 = v1.store.resolve(Set.of("NAME"));
      final var onV2 = v2.store.resolve(Set.of("NAME"));

      // then
      assertThat(onV1.get("NAME")).isEqualTo(new Resolved("one"));
      assertThat(onV2.get("NAME")).isEqualTo(new Resolved("two"));
      assertThat(paths(v1.vault)).containsExactly("/v1/kv/team-a/NAME");
      assertThat(paths(v2.vault)).containsExactly("/v1/kv/team-a/data/NAME");
    }
  }

  @Test
  void shouldJoinThePathPrefixToTheNameAsWrittenAndEncodeIt() throws Exception {
    // given: prefix, name, and the path Vault must see on KV version 2
    final var cases =
        List.of(
            new String[] {"camunda/", "X", "/v1/secret/data/camunda/X"},
            new String[] {"camunda", "X", "/v1/secret/data/camundaX"},
            new String[] {"app-", "X", "/v1/secret/data/app-X"},
            new String[] {null, "X", "/v1/secret/data/X"},
            new String[] {"my team/", "X", "/v1/secret/data/my%20team/X"},
            new String[] {"100%/", "X", "/v1/secret/data/100%25/X"},
            new String[] {null, "data", "/v1/secret/data/data"});
    for (final var testCase : cases) {
      try (final var running = running(config -> config.pathPrefix = testCase[0])) {
        running.vault.answeringExactly(testCase[2], 200, kv2("{\"value\":\"found\"}"));

        // when
        final var results = running.store.resolve(Set.of(testCase[1]));

        // then
        assertThat(results.get(testCase[1])).as(testCase[2]).isEqualTo(new Resolved("found"));
        assertThat(paths(running.vault)).containsExactly(testCase[2]);
      }
    }
  }

  @Test
  void shouldSendTheNamespaceWithTheReadOnlyWhenOneIsSet() throws Exception {
    // given
    try (final var with = running(config -> config.namespace = "team-a");
        final var without = running(config -> {})) {
      with.vault.answeringExactly("/v1/secret/data/NAME", 200, kv2("{\"value\":\"x\"}"));
      without.vault.answeringExactly("/v1/secret/data/NAME", 200, kv2("{\"value\":\"x\"}"));

      // when
      with.store.resolve(Set.of("NAME"));
      without.store.resolve(Set.of("NAME"));

      // then
      assertThat(with.vault.requests().getFirst().header("X-vault-namespace"))
          .containsExactly("team-a");
      assertThat(without.vault.requests().getFirst().hasHeader("X-vault-namespace")).isFalse();
    }
  }

  @Test
  void shouldReadTheConfiguredFieldAndNotTheDefaultOne() throws Exception {
    // given
    try (final var running = running(config -> config.field = "password")) {
      running.vault.answeringExactly(
          "/v1/secret/data/a", 200, kv2("{\"password\":\"p\",\"value\":\"v\"}"));
      running.vault.answeringExactly("/v1/secret/data/b", 200, kv2("{\"value\":\"v\"}"));
      running.vault.answeringExactly("/v1/secret/data/c", 200, kv2("{\"password\":\"\"}"));
      running.vault.answeringExactly("/v1/secret/data/d", 200, kv2("{\"password\":5}"));
      running.vault.answeringExactly("/v1/secret/data/e", 200, "<html>");

      // when
      final var results = running.store.resolve(Set.of("a", "b", "c", "d"));

      // then
      assertThat(results.get("a")).isEqualTo(new Resolved("p"));
      assertThat(code(results.get("b"))).isEqualTo(SecretErrorCode.NOT_FOUND);
      assertThat(message(results.get("b")))
          .isEqualTo("Secret not found: b (the entry has no field 'password')");
      assertThat(code(results.get("c"))).isEqualTo(SecretErrorCode.NOT_FOUND);
      assertThat(message(results.get("c"))).isEqualTo("Secret not found: c (its value is empty)");
      assertThat(code(results.get("d"))).isEqualTo(SecretErrorCode.INVALID_REF);
      assertThat(message(results.get("d")))
          .isEqualTo("Invalid secret reference: d (the field 'password' is not text)");
      assertThatThrownBy(() -> running.store.resolve(Set.of("e")))
          .isInstanceOf(SecretStoreUnavailableException.class);
    }
  }

  // --- names ---

  @Test
  void shouldRefuseNamesThatAreNotOnePlainSegmentWithoutCallingVault() throws Exception {
    // given
    final var invalid =
        List.of(
            "a/b",
            "/a",
            "a/",
            "../x",
            "a\\b",
            ".",
            "..",
            "a%2fb",
            "%2e%2e",
            "a%20b",
            "%",
            "a b",
            " ",
            "",
            "a\tb",
            "a\nb",
            "a\n",
            "a\rb",
            "a\u0000b",
            "a?b",
            "a#b",
            "ä",
            "a\u2024b",
            "\uFF0E\uFF0E",
            "a\uD83D\uDE00");
    try (final var running = running(config -> {})) {

      // when
      final var results = running.store.resolve(new LinkedHashSet<>(invalid));

      // then
      assertThat(results).containsOnlyKeys(invalid);
      for (final var name : invalid) {
        assertThat(results.get(name)).as(name).isInstanceOf(Failed.class);
        final var failed = (Failed) results.get(name);
        assertThat(failed.code()).as(name).isEqualTo(SecretErrorCode.INVALID_REF);
        assertThat(failed.message())
            .as(name)
            .isEqualTo(
                "Invalid secret reference: a reference may only hold letters, digits, '.', '_'"
                    + " and '-', and must not be '.' or '..'");
      }
      assertThat(running.vault.requests()).isEmpty();
    }
  }

  @Test
  void shouldReadNamesThatLookLikeButAreNotTraversal() throws Exception {
    // given: the twin of the refusals, each one plain segment, sent unchanged
    final var valid =
        List.of("API_KEY", "a.b", "...", "a..b", ".hidden", "-x", "A1", "a", "x".repeat(200));
    try (final var running = running(config -> {})) {
      for (final var name : valid) {
        running.vault.answeringExactly(
            "/v1/secret/data/" + name, 200, kv2("{\"value\":\"v-" + name.length() + "\"}"));
      }

      // when
      final var results = running.store.resolve(new LinkedHashSet<>(valid));

      // then
      for (final var name : valid) {
        assertThat(results.get(name)).as(name).isEqualTo(new Resolved("v-" + name.length()));
      }
      assertThat(paths(running.vault))
          .containsExactlyInAnyOrderElementsOf(
              valid.stream().map(n -> "/v1/secret/data/" + n).toList());
    }
  }

  @Test
  void shouldGiveEveryNameItsOwnResultWhenSomeAreRefused() throws Exception {
    // given
    try (final var running = running(config -> {})) {
      running.vault.answeringExactly("/v1/secret/data/ok", 200, kv2("{\"value\":\"x\"}"));

      // when
      final var results = running.store.resolve(Set.of("ok", "a/b"));

      // then: Vault is asked for the valid one only
      assertThat(results.get("ok")).isEqualTo(new Resolved("x"));
      assertThat(code(results.get("a/b"))).isEqualTo(SecretErrorCode.INVALID_REF);
      assertThat(paths(running.vault)).containsExactly("/v1/secret/data/ok");
    }
  }

  @Test
  void shouldKeepCaseAndReadTwoEntriesForTwoNames() throws Exception {
    // given
    try (final var running = running(config -> {})) {
      running.vault.answeringExactly("/v1/secret/data/API_KEY", 200, kv2("{\"value\":\"upper\"}"));
      running.vault.answeringExactly("/v1/secret/data/api_key", 200, kv2("{\"value\":\"lower\"}"));
      running.vault.answeringExactly("/v1/secret/data/gone", 404, "{\"errors\":[]}");
      running.vault.answeringExactly("/v1/secret/data/nofield", 200, kv2("{\"other\":\"x\"}"));
      running.vault.answeringExactly("/v1/secret/data/denied", 403, DENIED);

      // when
      final var results =
          running.store.resolve(Set.of("API_KEY", "api_key", "gone", "nofield", "denied"));

      // then
      assertThat(results.get("API_KEY")).isEqualTo(new Resolved("upper"));
      assertThat(results.get("api_key")).isEqualTo(new Resolved("lower"));
      assertThat(code(results.get("gone"))).isEqualTo(SecretErrorCode.NOT_FOUND);
      assertThat(message(results.get("gone"))).isEqualTo("Secret not found: gone");
      assertThat(code(results.get("nofield"))).isEqualTo(SecretErrorCode.NOT_FOUND);
      assertThat(message(results.get("nofield")))
          .isEqualTo("Secret not found: nofield (the entry has no field 'value')");
      assertThat(code(results.get("denied"))).isEqualTo(SecretErrorCode.ACCESS_DENIED);
      assertThat(message(results.get("denied")))
          .isEqualTo("Access denied for secret: denied (check the policy of the store's role)");
      // one read per name, and one check of the token for the 403
      assertThat(paths(running.vault))
          .containsExactlyInAnyOrder(
              "/v1/secret/data/API_KEY",
              "/v1/secret/data/api_key",
              "/v1/secret/data/gone",
              "/v1/secret/data/nofield",
              "/v1/secret/data/denied",
              LOOKUP);
    }
  }

  @Test
  void shouldThrowForTheWholeCallWhenOneNameCannotBeRead() throws Exception {
    // given
    try (final var running = running(config -> {})) {
      running.vault.answeringExactly("/v1/secret/data/ok", 200, kv2("{\"value\":\"x\"}"));
      running.vault.answeringExactly("/v1/secret/data/sealed", 503, "{\"errors\":[]}");

      // when, then: no partial map
      assertThatThrownBy(() -> running.store.resolve(new LinkedHashSet<>(List.of("ok", "sealed"))))
          .isInstanceOf(SecretStoreUnavailableException.class)
          .hasMessage("HashiCorp Vault is unavailable: cannot read a secret: HTTP 503");
    }
  }

  @Test
  void shouldReturnNothingAndAskNothingForNoNames() throws Exception {
    // given
    try (final var running = running(config -> {})) {

      // when, then
      assertThat(running.store.resolve(Set.of())).isEmpty();
      assertThat(running.vault.requests()).isEmpty();
    }
  }

  // --- what a 200 holds ---

  @Test
  void shouldReportAMissingFieldAndANullFieldAsNotFoundForThatNameOnly() throws Exception {
    // given
    try (final var running = running(config -> {})) {
      running.vault.answeringExactly("/v1/secret/data/missing", 200, kv2("{\"other\":\"x\"}"));
      running.vault.answeringExactly("/v1/secret/data/null", 200, kv2("{\"value\":null}"));
      running.vault.answeringExactly("/v1/secret/data/empty-data", 200, kv2("{}"));
      running.vault.answeringExactly("/v1/secret/data/fine", 200, kv2("{\"value\":\"x\"}"));

      // when
      final var results = running.store.resolve(Set.of("missing", "null", "empty-data", "fine"));

      // then
      for (final var name : List.of("missing", "null", "empty-data")) {
        assertThat(results.get(name))
            .as(name)
            .isEqualTo(
                new Failed(
                    SecretErrorCode.NOT_FOUND,
                    "Secret not found: " + name + " (the entry has no field 'value')",
                    null));
      }
      assertThat(results.get("fine")).isEqualTo(new Resolved("x"));
    }
  }

  @Test
  void shouldThrowForAnAnswerThatHoldsNoSecretData() throws Exception {
    // given: what a proxy or a mismatched kv-version gives, all with status 200
    final var bodies =
        List.of(
            "<html><body>login</body></html>",
            "",
            "{}",
            "{\"data\":null}",
            kv1("{\"value\":\"x\"}"));
    try (final var running = running(config -> config.kvVersion = 2)) {
      for (final var body : bodies) {
        running.vault.answeringExactly("/v1/secret/data/name", 200, body);

        // when, then: not "not found", which the engine would not retry
        assertThatThrownBy(() -> running.store.resolve(Set.of("name")))
            .as(body)
            .isInstanceOf(SecretStoreUnavailableException.class)
            .hasMessage(
                "HashiCorp Vault is unavailable: the answer to reading a secret holds no secret"
                    + " data");
      }
    }
  }

  @Test
  void shouldReportAnEmptyValueAsNotFoundAndKeepOtherValuesAsTheyAre() throws Exception {
    // given
    final var kept = Map.of("blank", "  ", "multi", "a\nb\n", "unicode", "ü€", "padded", " x ");
    try (final var running = running(config -> {})) {
      running.vault.answeringExactly("/v1/secret/data/empty", 200, kv2("{\"value\":\"\"}"));
      kept.forEach(
          (name, value) ->
              running.vault.answeringExactly(
                  "/v1/secret/data/" + name,
                  200,
                  kv2("{\"value\":\"" + value.replace("\n", "\\n") + "\"}")));

      // when
      final var results =
          running.store.resolve(Set.of("empty", "blank", "multi", "unicode", "padded"));

      // then
      assertThat(results.get("empty"))
          .isEqualTo(
              new Failed(
                  SecretErrorCode.NOT_FOUND, "Secret not found: empty (its value is empty)", null));
      kept.forEach((name, value) -> assertThat(results.get(name)).isEqualTo(new Resolved(value)));
    }
  }

  @Test
  void shouldRefuseAValueThatIsNotTextWithoutRepeatingIt() throws Exception {
    // given
    final var values = List.of("1234567", "true", "{\"k\":\"7654321\"}", "[\"7654321\"]");
    try (final var running = running(config -> {})) {
      for (final var value : values) {
        running.vault.answeringExactly("/v1/secret/data/n", 200, kv2("{\"value\":" + value + "}"));

        // when
        final var result = running.store.resolve(Set.of("n")).get("n");

        // then: refused, and neither the value nor its JSON is in the message
        assertThat(result).as(value).isInstanceOf(Failed.class);
        final var failed = (Failed) result;
        assertThat(failed.code()).as(value).isEqualTo(SecretErrorCode.INVALID_REF);
        assertThat(failed.message())
            .as(value)
            .isEqualTo("Invalid secret reference: n (the field 'value' is not text)");
      }
    }
  }

  @Test
  void shouldReportAnUnknownEntryAsNotFoundWithoutFallingBackToAnOlderVersion() throws Exception {
    // given: a KV version 2 entry whose latest version is deleted answers 404 with its metadata
    try (final var running = running(config -> {})) {
      running.vault.answeringExactly(
          "/v1/secret/data/old",
          404,
          "{\"data\":{\"data\":null,\"metadata\":{\"deletion_time\":\"2026-01-01T00:00:00Z\","
              + "\"version\":3}}}");

      // when
      final var result = running.store.resolve(Set.of("old")).get("old");

      // then
      assertThat(result)
          .isEqualTo(new Failed(SecretErrorCode.NOT_FOUND, "Secret not found: old", null));
      assertThat(paths(running.vault)).containsExactly("/v1/secret/data/old");
    }
  }

  // --- statuses and failures ---

  @Test
  void shouldThrowUnavailableWithOnlyTheStatusForEveryOtherStatus() throws Exception {
    // given
    try (final var running = running(config -> {})) {
      for (final var status : List.of(400, 401, 405, 414, 429, 500, 503)) {
        running.vault.answeringExactly(
            "/v1/secret/data/n", status, "{\"errors\":[\"" + MARKER + "\"]}");

        // when, then
        assertThatThrownBy(() -> running.store.resolve(Set.of("n")))
            .as("status " + status)
            .isInstanceOfSatisfying(
                SecretStoreUnavailableException.class,
                e -> {
                  assertThat(e)
                      .hasMessage(
                          "HashiCorp Vault is unavailable: cannot read a secret: HTTP " + status)
                      .hasNoCause();
                  assertThat(e.getMessage()).doesNotContain(MARKER);
                });
      }
    }
  }

  @Test
  void shouldTreatA204AndARedirectAsUnavailableAndNotFollowTheRedirect() throws Exception {
    // given
    try (final var running = running(config -> {})) {
      running.vault.answeringExactly("/v1/secret/data/empty", 204, "");

      // when, then
      assertThatThrownBy(() -> running.store.resolve(Set.of("empty")))
          .isInstanceOf(SecretStoreUnavailableException.class)
          .hasMessage("HashiCorp Vault is unavailable: cannot read a secret: HTTP 204");
    }
    try (final var running = running(config -> {})) {
      running.vault.redirectingTo(302, "http://localhost:1/elsewhere");

      // when, then
      assertThatThrownBy(() -> running.store.resolve(Set.of("moved")))
          .isInstanceOf(SecretStoreUnavailableException.class)
          .hasMessage("HashiCorp Vault is unavailable: cannot read a secret: HTTP 302");
      assertThat(paths(running.vault)).containsExactly("/v1/secret/data/moved");
    }
  }

  @Test
  void shouldThrowUnavailableWhenVaultDoesNotAnswerInTime() throws Exception {
    // given
    try (final var running = running(config -> config.callTimeout = Duration.ofSeconds(1))) {
      running.vault.hanging();

      // when, then: the driver's read timeout and the call timeout are both 1 second and either
      // may end the call first, so the message is not pinned
      assertThatThrownBy(() -> running.store.resolve(Set.of("slow")))
          .isInstanceOf(SecretStoreUnavailableException.class)
          .hasMessageStartingWith("HashiCorp Vault is unavailable: ")
          .message()
          .doesNotContain("localhost", "MARKER");
      assertThat(running.vault.awaitRequest(PATIENCE)).isTrue();
      assertThat(paths(running.vault)).containsExactly("/v1/secret/data/slow");
    }
  }

  @Test
  void shouldThrowUnavailableWithoutTheAddressWhenVaultCannotBeReached() throws Exception {
    // given
    final var running = running(config -> {});
    running.vault.close();

    // when, then
    try (running) {
      assertThatThrownBy(() -> running.store.resolve(Set.of("name")))
          .isInstanceOf(SecretStoreUnavailableException.class)
          .hasMessageStartingWith(
              "HashiCorp Vault is unavailable: cannot read a secret: no usable answer (")
          .message()
          .doesNotContain("localhost");
    }
  }

  // --- 403 ---

  @Test
  void shouldReportA403OfAFreshClientAsAccessDeniedAfterOneRead() throws Exception {
    // given: a token Vault accepts (lookup-self answers 200) and a path its policy denies
    try (final var running = running(config -> {})) {
      running.vault.answeringExactly("/v1/secret/data/secret-one", 403, DENIED);

      // when
      final var result = running.store.resolve(Set.of("secret-one")).get("secret-one");

      // then: one read and one check of the token, no sign-in, no second read
      assertThat(result)
          .isEqualTo(
              new Failed(
                  SecretErrorCode.ACCESS_DENIED,
                  "Access denied for secret: secret-one (check the policy of the store's role)",
                  null));
      assertThat(paths(running.vault)).containsExactly("/v1/secret/data/secret-one", LOOKUP);
    }
  }

  @Test
  void shouldThrowUnavailableForA403WhenTheTokenIsNoLongerAcceptedAndHasNotChanged()
      throws Exception {
    // given: the token method, so no sign-in can help
    try (final var running = running(config -> {})) {
      running
          .vault
          .answeringExactly("/v1/secret/data/n", 403, DENIED)
          .answeringLookupFor("t1", 403);

      // when, then: not ACCESS_DENIED, which would be a permanent answer for a dead token
      assertThatThrownBy(() -> running.store.resolve(Set.of("n")))
          .isInstanceOf(SecretStoreUnavailableException.class)
          .hasMessageContaining("no longer accepted");
    }
  }

  @Test
  void shouldPassOnA403OfAFreshAppRoleClientWhateverTheCheckSays() throws Exception {
    // given: signed in just now, so the 403 is not a reason to sign in again
    try (final var vault = StubVault.http()) {
      vault
          .answering(LOGIN, 200, auth("t1"))
          .answeringExactly("/v1/secret/data/n", 403, DENIED)
          .answeringLookupFor("t1", 403);
      try (final var running =
          running(
              vault,
              config -> {
                config.appRole("r", null, "SECRET");
                config.tokenEnv = null;
              })) {

        // when
        final var result = running.store.resolve(Set.of("n")).get("n");

        // then
        assertThat(code(result)).isEqualTo(SecretErrorCode.ACCESS_DENIED);
        assertThat(paths(vault)).containsExactly(LOGIN, "/v1/secret/data/n", LOOKUP);
      }
    }
  }

  @Test
  void shouldThrowUnavailableWhenTheTokenCannotBeChecked() throws Exception {
    // given
    try (final var running = running(config -> {})) {
      running.vault.answeringExactly("/v1/secret/data/n", 403, DENIED);

      // when, then: lookup-self answers 503, then 200 without a token id
      running.vault.answering(LOOKUP, 503, "{}");
      assertThatThrownBy(() -> running.store.resolve(Set.of("n")))
          .isInstanceOf(SecretStoreUnavailableException.class)
          .hasMessageContaining("could not check the token");
      running.vault.answeringLookupFor("t1", "{\"data\":{}}");
      assertThatThrownBy(() -> running.store.resolve(Set.of("n")))
          .isInstanceOf(SecretStoreUnavailableException.class)
          .hasMessageContaining("could not check the token");
    }
  }

  @Test
  void shouldReadAgainWithTheNewTokenWhenTheOldOneWasRevoked() throws Exception {
    // given: t1 is revoked, t2 is what signing in again gives
    try (final var vault = revokedFirstToken()) {
      vault.answeringExactly("/v1/secret/data/n", 200, kv2("{\"value\":\"x\"}"));
      try (final var running = aged(vault)) {

        // when
        final var result = running.store.resolve(Set.of("n")).get("n");

        // then: t1 was refused, t2 was served; the mutation is a resolver that reads with the
        // client it got without call()
        assertThat(result).isEqualTo(new Resolved("x"));
        assertThat(count(vault, LOGIN)).isEqualTo(2);
        assertThat(count(vault, LOOKUP)).isEqualTo(1);
        assertThat(count(vault, "/v1/secret/data/n")).isEqualTo(2);
      }
    }
  }

  @Test
  void shouldReportASecond403AsAccessDeniedAfterSigningInOnce() throws Exception {
    // given: t2 is denied the path too
    try (final var vault = revokedFirstToken().answeringForToken("t2", 403, DENIED)) {
      try (final var running = aged(vault)) {

        // when
        final var result = running.store.resolve(Set.of("n")).get("n");

        // then
        assertThat(code(result)).isEqualTo(SecretErrorCode.ACCESS_DENIED);
        assertThat(count(vault, LOGIN)).isEqualTo(2);
        assertThat(count(vault, LOOKUP)).isEqualTo(1);
        assertThat(count(vault, "/v1/secret/data/n")).isEqualTo(2);
      }
    }
  }

  @Test
  void shouldThrowUnavailableWhenTheTokenIsDeadAndSigningInAgainIsRefused() throws Exception {
    // given: t1 is revoked, and Vault refuses the next sign-in
    try (final var vault =
        StubVault.http()
            .answeringNextWith(200, auth("t1"))
            .answering(LOGIN, 403, DENIED)
            .answeringForToken("t1", 403, DENIED)
            .answeringLookupFor("t1", 403)) {
      try (final var running = aged(vault)) {

        // when, then: a dead token is not a denial of the path
        assertThatThrownBy(() -> running.store.resolve(Set.of("n")))
            .isInstanceOf(SecretStoreUnavailableException.class)
            .hasMessageContaining("could not sign in again");
      }
    }
  }

  @Test
  void shouldReportA403AsAccessDeniedWithoutSigningInWhenVaultStillAcceptsTheToken()
      throws Exception {
    // given: an old client, a 403, and lookup-self says the token is fine
    try (final var vault =
        StubVault.http().answering(LOGIN, 200, auth("t1")).answeringForToken("t1", 403, DENIED)) {
      try (final var running = aged(vault)) {

        // when
        final var result = running.store.resolve(Set.of("n")).get("n");

        // then
        assertThat(code(result)).isEqualTo(SecretErrorCode.ACCESS_DENIED);
        assertThat(count(vault, LOGIN)).isEqualTo(1);
        assertThat(count(vault, "/v1/secret/data/n")).isEqualTo(1);
      }
    }
  }

  // --- before and after the store is usable ---

  @Test
  void shouldReportUnavailableBeforeSigningInWhateverTheName() throws Exception {
    // given: a Vault that refuses the sign-in
    try (final var vault = StubVault.http().answering(503, "{}")) {
      final var config = TestConfig.at(vault.address("http")).appRole("r", null, "SECRET");
      try (final var store =
          HashiCorpVaultSecretStore.fromConfig(
              StoreIdentity.DEFAULT,
              config.build(),
              ENVIRONMENT,
              new SimpleMeterRegistry(),
              StartupCheck.NONE)) {

        // when, then: the check that the store is signed in comes before the name check
        assertThatThrownBy(() -> store.resolve(Set.of("name")))
            .isInstanceOf(SecretStoreUnavailableException.class);
        assertThatThrownBy(() -> store.resolve(Set.of("a/b")))
            .isInstanceOf(SecretStoreUnavailableException.class);
        assertThat(vault.requests()).noneMatch(r -> r.rawPath().startsWith("/v1/secret"));
      }
    }
  }

  @Test
  void shouldReportTheStoreAsClosedAndAskVaultNothingOnceClosed() throws Exception {
    // given
    try (final var running = running(config -> {})) {
      running.store.close();

      // when, then
      assertThatThrownBy(() -> running.store.resolve(Set.of("name")))
          .isInstanceOf(SecretStoreUnavailableException.class)
          .hasMessage("HashiCorp Vault store is closed");
      assertThatThrownBy(() -> running.store.resolve(Set.of("a/b")))
          .isInstanceOf(SecretStoreUnavailableException.class)
          .hasMessage("HashiCorp Vault store is closed");
      assertThat(running.vault.requests()).isEmpty();
    }
  }

  @Test
  void shouldReleaseACallerWaitingForAReadWhenTheStoreIsClosed() throws Exception {
    // given: a read that Vault never answers
    try (final var running = running(config -> config.callTimeout = Duration.ofSeconds(30))) {
      running.vault.hanging();
      final var executor = Executors.newSingleThreadExecutor();
      try {
        final var call = executor.submit(() -> running.store.resolve(Set.of("name")));
        assertThat(running.vault.awaitRequest(PATIENCE)).isTrue();

        // when
        running.store.close();

        // then: the caller is released with unavailable, not left until the timeout
        await().atMost(PATIENCE).untilAsserted(() -> assertThat(call).isDone());
        assertThatThrownBy(() -> call.get(1, TimeUnit.SECONDS))
            .hasCauseInstanceOf(SecretStoreUnavailableException.class);
      } finally {
        executor.shutdownNow();
      }
    }
  }

  // --- helpers ---

  private static Running running(final Consumer<TestConfig> tweak) throws Exception {
    final var vault = StubVault.http();
    try {
      return running(vault, tweak);
    } catch (final Throwable e) {
      vault.close();
      throw e;
    }
  }

  private static Running running(final Consumer<TestConfig> tweak, final String mount)
      throws Exception {
    return running(
        config -> {
          tweak.accept(config);
          config.mount = mount;
        });
  }

  /** A store on {@code vault}, using the token method unless {@code tweak} says otherwise. */
  private static Running running(final StubVault vault, final Consumer<TestConfig> tweak)
      throws Exception {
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
          .ignoreException(SecretStoreUnavailableException.class)
          .untilAsserted(() -> store.resolve(Set.of()));
    } catch (final Throwable e) {
      store.close();
      throw e;
    }
    return new Running(vault, store);
  }

  /**
   * An AppRole store over a session with short waits and a client old enough to be replaced because
   * of a 403, as {@link HashiCorpVaultSessionCallTest} builds one: a store from {@code fromConfig}
   * keeps its client for 30 seconds before it may be replaced.
   */
  private static Running aged(final StubVault vault) throws Exception {
    final var config = TestConfig.at(vault.address("http")).appRole("r", null, "SECRET");
    final var built = config.build();
    final var clients = new HashiCorpVaultClients(built);
    final var session =
        new HashiCorpVaultSession(built, clients, ENVIRONMENT, MIN_DELAY, MAX_DELAY);
    session.start();
    final var store =
        new HashiCorpVaultSecretStore(
            new OneByOneSecretResolver(built, clients, session), clients, session);
    try {
      await()
          .atMost(PATIENCE)
          .ignoreException(SecretStoreUnavailableException.class)
          .untilAsserted(session::client);
      // the client is old once it is older than MAX_DELAY, counted from after its sign-in
      final var signedInBefore = System.nanoTime();
      await()
          .atMost(PATIENCE)
          .until(() -> System.nanoTime() - signedInBefore > MAX_DELAY.toNanos());
    } catch (final Throwable e) {
      store.close();
      throw e;
    }
    return new Running(vault, store);
  }

  private static StubVault revokedFirstToken() throws Exception {
    return StubVault.http()
        .answeringNextWith(200, auth("t1"))
        .answering(LOGIN, 200, auth("t2"))
        .answeringForToken("t1", 403, DENIED)
        .answeringLookupFor("t1", 403);
  }

  private static String auth(final String token) {
    return "{\"auth\":{\"client_token\":\""
        + token
        + "\",\"lease_duration\":3600,\"renewable\":true}}";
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

  private static long count(final StubVault vault, final String path) {
    return paths(vault).stream().filter(path::equals).count();
  }

  private static SecretErrorCode code(final SecretResolutionResult result) {
    assertThat(result).isInstanceOf(Failed.class);
    return ((Failed) result).code();
  }

  private static String message(final SecretResolutionResult result) {
    assertThat(result).isInstanceOf(Failed.class);
    return ((Failed) result).message();
  }

  private record Running(StubVault vault, HashiCorpVaultSecretStore store)
      implements AutoCloseable {

    @Override
    public void close() {
      store.close();
      vault.close();
    }
  }
}

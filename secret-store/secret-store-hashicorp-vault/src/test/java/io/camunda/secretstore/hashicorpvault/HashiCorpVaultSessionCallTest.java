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

import io.camunda.secretstore.SecretStoreUnavailableException;
import io.github.jopenlibs.vault.Vault;
import io.github.jopenlibs.vault.VaultException;
import io.github.jopenlibs.vault.response.LogicalResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.DoubleSupplier;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * {@link HashiCorpVaultSession#call}: a read that gets 403 signs in again and is retried once. The
 * longest retry wait of a session, {@link #MAX_DELAY} unless a test says otherwise, is also the
 * time after which a client may be replaced because of a 403, see {@link #ageTheClient}.
 */
final class HashiCorpVaultSessionCallTest {

  private static final String LOGIN = "/v1/auth/approle/login";
  private static final String RENEW = "/v1/auth/token/renew-self";
  private static final String TOKEN_HEADER = "X-vault-token";
  private static final String DENIED = "{\"errors\":[\"permission denied\"]}";
  private static final Duration MIN_DELAY = Duration.ofMillis(10);
  private static final Duration MAX_DELAY = Duration.ofMillis(100);
  private static final Duration PATIENCE = Duration.ofSeconds(10);

  @TempDir private Path tempDir;

  @Test
  void shouldSignInAgainAndReadOnceMoreWhenAReadGetsA403() throws Exception {
    // given: t1 was revoked, so every read with it gets 403
    try (final var vault = revokedFirstToken()) {
      try (final var session = started(appRole(vault), MAX_DELAY)) {
        awaitSignedIn(session);
        ageTheClient();

        // when
        final var response = session.call("read a secret", read());

        // then: one more sign-in, and the read that worked was the one with the new token
        assertThat(response.getRestResponse().getStatus()).isEqualTo(200);
        assertThat(requestsTo(vault, LOGIN)).hasSize(2);
        assertThat(reads(vault))
            .extracting(request -> request.header(TOKEN_HEADER).getFirst())
            .containsExactly("t1", "t2");
      }
    }
  }

  @Test
  void shouldPassOnTheSecond403AsADenialAndSignInOnlyOnceForADeniedRead() throws Exception {
    // given: a path the policy denies, whatever the token: 403 for t1 and for t2
    try (final var vault = revokedFirstToken().answeringForToken("t2", 403, DENIED)) {
      try (final var session = started(appRole(vault), MAX_DELAY)) {
        awaitSignedIn(session);
        ageTheClient();

        // when
        assertThat(statusOf(session)).isEqualTo(403);

        // then: signed in again once, and the retry was not retried
        assertThat(requestsTo(vault, LOGIN)).hasSize(2);
        assertThat(reads(vault)).hasSize(2);
      }
    }
  }

  @Test
  void shouldNotSignInAgainForA403WhileTheClientIsNew() throws Exception {
    // given: a client that signed in just now, and a long wait that it takes to be old
    try (final var vault = revokedFirstToken()) {
      try (final var session = started(appRole(vault), Duration.ofMinutes(1))) {
        awaitSignedIn(session);

        // when
        assertThat(statusOf(session)).isEqualTo(403);

        // then: no sign-in, no retry (the twin of the first test, with an old client)
        assertThat(requestsTo(vault, LOGIN)).hasSize(1);
        assertThat(reads(vault)).hasSize(1);
      }
    }
  }

  @Test
  void shouldSignInOnceWhenManyReadsGet403AtTheSameTime() throws Exception {
    // given: t1 revoked, and a sign-in that takes long enough for every read to be waiting for it
    try (final var vault = revokedFirstToken().delayingAnswers(LOGIN, Duration.ofMillis(300))) {
      try (final var session = started(appRole(vault), MAX_DELAY)) {
        awaitSignedIn(session);
        ageTheClient();

        // when
        final var results = callTogether(session, 8);

        // then: one more sign-in, and every read was retried with its token
        assertThat(results).containsOnly(200);
        assertThat(requestsTo(vault, LOGIN)).hasSize(2);
        assertThat(reads(vault).stream().filter(r -> r.header(TOKEN_HEADER).contains("t2")))
            .hasSize(8);
      }
    }
  }

  @Test
  void shouldSignInOnceAndPassOnEvery403WhenVaultRefusesTheNewSignIn() throws Exception {
    // given: t1 revoked and the secret_id refused from now on
    try (final var vault =
        StubVault.http()
            .answeringNextWith(200, auth("t1", 3600, true))
            .answering(LOGIN, 403, DENIED)
            .answeringForToken("t1", 403, DENIED)
            .delayingAnswers(LOGIN, Duration.ofMillis(300))) {
      try (final var session = started(appRole(vault), MAX_DELAY)) {
        awaitSignedIn(session);
        ageTheClient();

        // when
        final var results = callTogether(session, 8);

        // then: the old client may be fine, so every caller gets the 403, and the secret_id Vault
        // refused is not sent again
        assertThat(results).containsOnly(403);
        await()
            .during(Duration.ofMillis(500))
            .atMost(PATIENCE)
            .untilAsserted(() -> assertThat(requestsTo(vault, LOGIN)).hasSize(2));
      }
    }
  }

  @Test
  void shouldKeepRenewingTheOldTokenWhenTheSignInAfterA403IsRefused() throws Exception {
    // given: a token that lives 3 s, renewed after about 2 s, that a read finds revoked, whose
    // replacement Vault refuses
    try (final var vault =
        StubVault.http()
            .answeringNextWith(200, auth("t1", 3, true))
            .answering(LOGIN, 403, DENIED)
            .answering(RENEW, 200, auth("t1", 3, true))
            .answeringForToken("t1", 403, DENIED)) {
      try (final var session = started(appRole(vault), MIN_DELAY, MAX_DELAY, () -> 0.5)) {
        awaitSignedIn(session);
        ageTheClient();

        // when
        assertThat(statusOf(session)).isEqualTo(403);

        // then: the refused sign-in did not cost the token its renewal
        await()
            .atMost(PATIENCE)
            .untilAsserted(
                () -> assertThat(requestsTo(vault, RENEW)).hasSizeGreaterThanOrEqualTo(2));
        assertThat(requestsTo(vault, RENEW))
            .allSatisfy(r -> assertThat(r.header(TOKEN_HEADER)).containsExactly("t1"));
        assertThat(requestsTo(vault, LOGIN)).hasSize(2);
      }
    }
  }

  @Test
  void shouldNotHoldBackAKubernetesTokenVaultRefusedAfterA403ButKeepTrying() throws Exception {
    // given: as above, but Kubernetes, which Vault's lockout does not cover
    final var jwt = Files.writeString(tempDir.resolve("jwt"), "the-jwt");
    try (final var vault =
        StubVault.http()
            .answeringNextWith(200, auth("t1", 3600, true))
            .answering("/v1/auth/kubernetes/login", 403, DENIED)
            .answeringForToken("t1", 403, DENIED)) {
      final var config = TestConfig.at(vault.address("http")).kubernetes("r");
      config.jwtPath = jwt.toString();
      try (final var session = started(config, MAX_DELAY)) {
        awaitSignedIn(session);
        ageTheClient();

        // when
        assertThat(statusOf(session)).isEqualTo(403);

        // then: it is tried again on the retry wait, unlike an AppRole secret_id
        await()
            .atMost(PATIENCE)
            .until(() -> requestsTo(vault, "/v1/auth/kubernetes/login").size() >= 4);
      }
    }
  }

  @Test
  void shouldSignInAgainWithKubernetesAndReadOnceMoreWhenAReadGetsA403() throws Exception {
    // given: t1 revoked (the twin of the refused case above, and of the AppRole case before it)
    final var jwt = Files.writeString(tempDir.resolve("jwt"), "the-jwt");
    try (final var vault =
        StubVault.http()
            .answeringNextWith(200, auth("t1", 3600, true))
            .answering("/v1/auth/kubernetes/login", 200, auth("t2", 3600, true))
            .answeringForToken("t1", 403, DENIED)) {
      final var config = TestConfig.at(vault.address("http")).kubernetes("r");
      config.jwtPath = jwt.toString();
      try (final var session = started(config, MAX_DELAY)) {
        awaitSignedIn(session);
        ageTheClient();

        // when
        assertThat(statusOf(session)).isEqualTo(200);

        // then
        assertThat(requestsTo(vault, "/v1/auth/kubernetes/login")).hasSize(2);
        assertThat(reads(vault).getLast().header(TOKEN_HEADER)).containsExactly("t2");
      }
    }
  }

  @Test
  void shouldReportUnavailableNotA403WhenTheSignInAfterA403FailsOtherwiseAndNotHurryTheRetry()
      throws Exception {
    // given: t1 revoked, and Vault failing every sign-in with 503 from now on
    try (final var vault =
        StubVault.http()
            .answeringNextWith(200, auth("t1", 3600, true))
            .answering(LOGIN, 503, "{}")
            .answeringForToken("t1", 403, DENIED)) {
      try (final var session = started(appRole(vault), MAX_DELAY)) {
        awaitSignedIn(session);
        ageTheClient();

        // when
        assertThatThrownBy(() -> session.call("read a secret", read()))
            .isInstanceOf(SecretStoreUnavailableException.class)
            .hasMessage(
                "HashiCorp Vault is unavailable: the store could not sign in again, see the log");

        // then: the next 403 does not start a sign-in of its own while one is backing off: with
        // one, the answer would be "unavailable" again
        assertThat(statusOf(session)).isEqualTo(403);
      }
    }
  }

  @Test
  void shouldSignInAgainForALaterRevocationOnceTheRetryAfterAFailureWorked() throws Exception {
    // given: t1 revoked; the sign-in after it fails once with 503, the retry gives t2, which is
    // revoked later; then t3
    try (final var vault =
        StubVault.http()
            .answeringNextWith(200, auth("t1", 3600, true))
            .answering(LOGIN, 503, "{}")
            .answeringForToken("t1", 403, DENIED)) {
      try (final var session = started(appRole(vault), MAX_DELAY)) {
        awaitSignedIn(session);
        final var first = session.client();
        ageTheClient();
        assertThatThrownBy(() -> session.call("read a secret", read()))
            .isInstanceOf(SecretStoreUnavailableException.class);
        vault.answering(LOGIN, 200, auth("t2", 3600, true));
        await().atMost(PATIENCE).until(() -> session.client() != first);
        vault.answeringForToken("t2", 403, DENIED).answering(LOGIN, 200, auth("t3", 3600, true));
        ageTheClient();

        // when
        final var response = session.call("read a secret", read());

        // then: not stuck behind the failure that is over
        assertThat(response.getRestResponse().getStatus()).isEqualTo(200);
        assertThat(reads(vault).getLast().header(TOKEN_HEADER)).containsExactly("t3");
      }
    }
  }

  @Test
  void shouldNotSignInAgainWhenTheClientWasReplacedWhileTheReadWasOnItsWay() throws Exception {
    // given: a token of 4 s, renewed after 2.7 s, whose renewal Vault refuses, so that the session
    // signs in again by
    // itself while a read with the old client is on its way and gets 403
    try (final var vault =
        StubVault.http()
            .answeringNextWith(200, auth("t1", 4, true))
            .answering(RENEW, 403, DENIED)
            .answering(LOGIN, 200, auth("t2", 3600, true))) {
      try (final var session = started(appRole(vault), MIN_DELAY, MAX_DELAY, () -> 0.5)) {
        awaitSignedIn(session);
        final var first = session.client();
        final var attempts = new AtomicReference<Integer>(0);

        // when
        final var response =
            session.call(
                "read a secret",
                client -> {
                  if (attempts.updateAndGet(n -> n + 1) == 1) {
                    await().atMost(PATIENCE).until(() -> session.client() != first);
                    throw new VaultException("permission denied", 403);
                  }
                  return client.logical().read("secret/a");
                });

        // then: the read went on with the client the session had signed in, with no sign-in of its
        // own
        assertThat(response.getRestResponse().getStatus()).isEqualTo(200);
        assertThat(requestsTo(vault, LOGIN)).hasSize(2);
      }
    }
  }

  @Test
  void shouldReadTheTokenAgainWhenAReadWithItGets403() throws Exception {
    // given: a token from a file that Vault revoked, and the file replaced by a new one
    final var tokenFile = Files.writeString(tempDir.resolve("token"), "old");
    try (final var vault = StubVault.http().answeringForToken("old", 403, DENIED)) {
      final var config = TestConfig.at(vault.address("http"));
      config.tokenFile = tokenFile.toString();
      try (final var session = started(config, MAX_DELAY)) {
        awaitSignedIn(session);
        ageTheClient();
        Files.writeString(tokenFile, "new");

        // when
        final var response = session.call("read a secret", read());

        // then: no sign-in, one read with each token
        assertThat(response.getRestResponse().getStatus()).isEqualTo(200);
        assertThat(vault.requests())
            .extracting(request -> request.header(TOKEN_HEADER).getFirst())
            .containsExactly("old", "new");
      }
    }
  }

  @Test
  void shouldPassOnTheDenialWhenTheTokenFileStillHoldsTheSameToken() throws Exception {
    // given: a token Vault revoked, in a file that was not replaced (the twin of the one above)
    final var tokenFile = Files.writeString(tempDir.resolve("token"), "old");
    try (final var vault = StubVault.http().answeringForToken("old", 403, DENIED)) {
      final var config = TestConfig.at(vault.address("http"));
      config.tokenFile = tokenFile.toString();
      try (final var session = started(config, MAX_DELAY)) {
        awaitSignedIn(session);
        ageTheClient();

        // when
        assertThat(statusOf(session)).isEqualTo(403);

        // then: read again, and denied again; the second 403 is not retried
        assertThat(vault.requests()).hasSize(2);
      }
    }
  }

  @Test
  void shouldReportUnavailableWhenTheTokenFileCannotBeReadAfterA403() throws Exception {
    // given: a revoked token, and the file gone when it is read again
    final var tokenFile = Files.writeString(tempDir.resolve("token"), "old");
    try (final var vault = StubVault.http().answeringForToken("old", 403, DENIED)) {
      final var config = TestConfig.at(vault.address("http"));
      config.tokenFile = tokenFile.toString();
      try (final var session = started(config, MAX_DELAY)) {
        awaitSignedIn(session);
        ageTheClient();
        Files.delete(tokenFile);

        // when
        assertThatThrownBy(() -> session.call("read a secret", read()))
            .isInstanceOf(SecretStoreUnavailableException.class)
            .hasMessageContaining("could not sign in again");

        // then: the token that was read before is still served
        assertThat(session.client()).isNotNull();
      }
    }
  }

  @Test
  void shouldNotLeaveTheRenewalOfTheOldTokenRunningOnceASignInAfterA403Worked() throws Exception {
    // given: a token of 4 s, renewed after exactly 2.7 s, that a read finds revoked at once; its
    // replacement lives an hour, so nothing is due for it
    try (final var vault =
        StubVault.http()
            .answeringNextWith(200, auth("t1", 4, true))
            .answering(LOGIN, 200, auth("t2", 3600, true))
            .answering(RENEW, 403, DENIED)
            .answeringForToken("t1", 403, DENIED)) {
      try (final var session = started(appRole(vault), MIN_DELAY, MAX_DELAY, () -> 0.5)) {
        awaitSignedIn(session);
        ageTheClient();

        // when
        assertThat(statusOf(session)).isEqualTo(200);

        // then: the old token is not renewed after all (a renewal of it would fail, and sign in
        // again past the quiet time), for longer than it would have been due
        await()
            .during(Duration.ofMillis(3000))
            .atMost(PATIENCE)
            .untilAsserted(() -> assertThat(requestsTo(vault, RENEW)).isEmpty());
        assertThat(requestsTo(vault, LOGIN)).hasSize(2);
      }
    }
  }

  @Test
  void shouldNotLetARetryOfAFailedSignInSurviveOneThatWorkedThroughAFailedRenewal()
      throws Exception {
    // given: every wait exact, and a quiet time of 4 s. A token of 8 s is renewed at 5.3 s. A read
    // at 4.1 s finds it revoked, and its new sign-in is refused, so another is due at 8.1 s; the
    // renewal fails at 5.3 s and signs in again, which must drop that retry. Queued, as the order
    // of the requests is what is of interest: the read, the refused sign-in, the renewal, and the
    // sign-in that works
    final var jwt = Files.writeString(tempDir.resolve("jwt"), "the-jwt");
    try (final var vault =
        StubVault.http()
            .answeringNextWith(200, auth("t1", 8, true))
            .answeringNextWith(403, DENIED)
            .answeringNextWith(403, DENIED)
            .answeringNextWith(403, DENIED)
            .answeringNextWith(200, auth("t2", 3600, true))) {
      final var config = TestConfig.at(vault.address("http")).kubernetes("r");
      config.jwtPath = jwt.toString();
      final var login = "/v1/auth/kubernetes/login";
      try (final var session = started(config, MIN_DELAY, Duration.ofSeconds(4), () -> 0.5)) {
        awaitSignedIn(session);
        final var first = session.client();
        await().pollDelay(Duration.ofMillis(4100)).atMost(PATIENCE).until(() -> true);

        // when
        assertThat(statusOf(session)).isEqualTo(403);
        await().atMost(PATIENCE).until(() -> session.client() != first);

        // then: the retry of the refused sign-in, due at 8.1 s, was dropped with that
        assertThat(requestsTo(vault, login)).hasSize(3);
        await()
            .during(Duration.ofSeconds(4))
            .atMost(PATIENCE)
            .untilAsserted(() -> assertThat(requestsTo(vault, login)).hasSize(3));
      }
    }
  }

  @Test
  void shouldWaitForASignInTwoCallTimeoutsAndASecondAndNeverOverflow() {
    assertThat(HashiCorpVaultSession.waitForSignIn(Duration.ofSeconds(5)))
        .isEqualTo(Duration.ofSeconds(11).toNanos());
    assertThat(HashiCorpVaultSession.waitForSignIn(Duration.ofSeconds(Long.MAX_VALUE)))
        .isEqualTo(Long.MAX_VALUE);
    assertThat(HashiCorpVaultSession.waitForSignIn(Duration.ofSeconds(4_611_686_018L)))
        .isEqualTo(Long.MAX_VALUE);
  }

  @Test
  void shouldRetryAThrown403AndPassOnTheSecondOneAsItIs() throws Exception {
    // given: reads that throw 403, as the driver does not for a read but may for other calls
    try (final var vault = StubVault.http().answering(LOGIN, 200, auth("t2", 3600, true))) {
      try (final var session = started(appRole(vault), MAX_DELAY)) {
        awaitSignedIn(session);
        ageTheClient();
        final var reads = new AtomicInteger();

        // when
        assertThatThrownBy(
                () ->
                    session.call(
                        "read a secret",
                        client -> {
                          reads.incrementAndGet();
                          throw new VaultException("permission denied", 403);
                        }))
            .isInstanceOfSatisfying(
                VaultException.class, e -> assertThat(e.getHttpStatusCode()).isEqualTo(403));

        // then: read, signed in again, read once more, and not a third time
        assertThat(reads).hasValue(2);
        assertThat(requestsTo(vault, LOGIN)).hasSize(2);
      }
    }
  }

  @Test
  void shouldNotReadTheTokenFileAgainWhileTheClientIsNew() throws Exception {
    // given: a token Vault revoked, a file that was replaced, and a client that is new
    final var tokenFile = Files.writeString(tempDir.resolve("token"), "old");
    try (final var vault = StubVault.http().answeringForToken("old", 403, DENIED)) {
      final var config = TestConfig.at(vault.address("http"));
      config.tokenFile = tokenFile.toString();
      try (final var session = started(config, Duration.ofMinutes(1))) {
        awaitSignedIn(session);
        Files.writeString(tokenFile, "new");

        // when, then: the denial is passed on at once, with one read
        assertThat(statusOf(session)).isEqualTo(403);
        assertThat(vault.requests()).hasSize(1);
      }
    }
  }

  @Test
  void shouldPassOnTheDenialWhenTheTokenComesFromTheEnvironment() throws Exception {
    // given: a token from a variable, which cannot be replaced while the process runs
    try (final var vault = StubVault.http().answeringForToken("old", 403, DENIED)) {
      final var config = TestConfig.at(vault.address("http"));
      config.tokenFile = null;
      config.tokenEnv = "TOKEN";
      try (final var session = started(config, MAX_DELAY)) {
        awaitSignedIn(session);
        ageTheClient();

        // when, then: read again with the same token, and denied again
        assertThat(statusOf(session)).isEqualTo(403);
        assertThat(vault.requests()).hasSize(2);
      }
    }
  }

  @Test
  void shouldNotSignInAgainForAnythingButA403() throws Exception {
    // given: reads that fail with 500, 503 and 404, with a client old enough to be replaced
    for (final var status : List.of(500, 503, 404)) {
      try (final var vault =
          StubVault.http()
              .answeringNextWith(200, auth("t1", 3600, true))
              .answeringForToken("t1", status, "{}")) {
        try (final var session = started(appRole(vault), MAX_DELAY)) {
          awaitSignedIn(session);
          ageTheClient();

          // when, then: the status is passed on, thrown by the driver or not
          assertThat(statusOf(session)).isEqualTo(status);

          // then
          assertThat(requestsTo(vault, LOGIN)).hasSize(1);
        }
      }
    }
  }

  @Test
  void shouldBeUnavailableAndRequestNothingBeforeTheStoreHasSignedIn() throws Exception {
    // given: a Vault that has not answered the sign-in yet
    try (final var vault = StubVault.http().hanging()) {
      try (final var session = started(appRole(vault), MAX_DELAY)) {

        // when, then
        assertThatThrownBy(() -> session.call("read a secret", read()))
            .isInstanceOf(SecretStoreUnavailableException.class)
            .hasMessageContaining("has not signed in yet");
        assertThat(reads(vault)).isEmpty();
      }
    }
  }

  @Test
  void shouldBeUnavailableAndReadNothingWhenTheCallerIsInterrupted() throws Exception {
    // given
    try (final var vault = StubVault.http()) {
      try (final var session = started(appRole(vault), MAX_DELAY)) {
        awaitSignedIn(session);
        Thread.currentThread().interrupt();

        // when
        try {
          assertThatThrownBy(() -> session.call("read a secret", read()))
              .isInstanceOf(SecretStoreUnavailableException.class);
        } finally {
          assertThat(Thread.interrupted()).isTrue();
        }

        // then
        assertThat(reads(vault)).isEmpty();
      }
    }
  }

  @Test
  void shouldNotKeepTheCancelledRenewalOfEveryReplacedTokenQueued() throws Exception {
    // given: every token denied, so that each read signs in again; each token lives an hour, so the
    // renewal of the one before would stay queued for most of that
    try (final var vault = revokedFirstToken().answeringForToken("t2", 403, DENIED)) {
      try (final var session = started(appRole(vault), MAX_DELAY)) {
        awaitSignedIn(session);
        awaitQueuedTasks(session, 1);

        // when
        for (int i = 0; i < 3; i++) {
          ageTheClient();
          assertThat(statusOf(session)).isEqualTo(403);
        }

        // then: three more sign-ins, and still only the renewal of the last token is queued
        assertThat(requestsTo(vault, LOGIN)).hasSize(4);
        awaitQueuedTasks(session, 1);
      }
    }
  }

  @Test
  void shouldBeUnavailableAndKeepTheInterruptWhenTheCallerIsInterruptedWaitingForASignIn()
      throws Exception {
    // given: t1 revoked and a sign-in that takes 1.5 s, which a caller is waiting for
    try (final var vault = revokedFirstToken().delayingAnswers(LOGIN, Duration.ofMillis(1500))) {
      try (final var session = started(appRole(vault), MAX_DELAY)) {
        awaitSignedIn(session);
        ageTheClient();
        final var thrown = new AtomicReference<@Nullable Throwable>();
        final var stillInterrupted = new AtomicBoolean();
        final var caller =
            new Thread(
                () -> {
                  try {
                    session.call("read a secret", read());
                  } catch (final Throwable e) {
                    thrown.set(e);
                  } finally {
                    stillInterrupted.set(Thread.currentThread().isInterrupted());
                  }
                });
        caller.start();
        await().atMost(PATIENCE).until(() -> requestsTo(vault, LOGIN).size() == 2);

        // when
        caller.interrupt();
        caller.join(PATIENCE.toMillis());

        // then: it gave up and kept its interrupt; the sign-in it asked for still ends, and the
        // next caller reads with the new client
        assertThat(thrown.get())
            .isInstanceOf(SecretStoreUnavailableException.class)
            .hasMessageContaining("Interrupted while waiting");
        assertThat(stillInterrupted).isTrue();
        assertThat(statusOf(session)).isEqualTo(200);
        assertThat(requestsTo(vault, LOGIN)).hasSize(2);
      }
    }
  }

  @Test
  void shouldReleaseEveryCallerWaitingForASignInWhenTheStoreIsClosed() throws Exception {
    // given: t1 revoked and a sign-in that takes 8 s, so that the first caller's request is being
    // answered and the others are queued behind it on the session thread
    try (final var vault = revokedFirstToken();
        final var callers = Executors.newFixedThreadPool(4)) {
      final var session = started(appRole(vault), MAX_DELAY);
      try {
        awaitSignedIn(session);
        ageTheClient();
        vault.delayingAnswers(LOGIN, Duration.ofSeconds(8));
        final var waiting = new ArrayList<Future<?>>();
        for (int i = 0; i < 4; i++) {
          waiting.add(callers.submit(() -> session.call("read a secret", read())));
        }
        await().atMost(PATIENCE).until(() -> reads(vault).size() >= 4);
        // the sign-in the first request started is under way
        await().atMost(PATIENCE).until(() -> requestsTo(vault, LOGIN).size() == 2);

        // when
        final var closing = System.nanoTime();
        session.close();

        // then: all are released at once, not after the call timeout
        for (final var caller : waiting) {
          assertThatThrownBy(() -> caller.get(5, TimeUnit.SECONDS))
              .isInstanceOf(ExecutionException.class)
              .hasCauseInstanceOf(SecretStoreUnavailableException.class);
        }
        assertThat(Duration.ofNanos(System.nanoTime() - closing)).isLessThan(Duration.ofSeconds(6));
        assertThatThrownBy(() -> session.call("read a secret", read()))
            .isInstanceOf(SecretStoreUnavailableException.class)
            .hasMessage("HashiCorp Vault store is closed");
      } finally {
        session.close();
      }
    }
  }

  private StubVault revokedFirstToken() throws Exception {
    return StubVault.http()
        .answeringNextWith(200, auth("t1", 3600, true))
        .answering(LOGIN, 200, auth("t2", 3600, true))
        .answeringForToken("t1", 403, DENIED);
  }

  /** The status of a read, whether the driver returns it or throws it. */
  private static int statusOf(final Running session) throws Exception {
    try {
      return session.call("read a secret", read()).getRestResponse().getStatus();
    } catch (final VaultException e) {
      return e.getHttpStatusCode();
    }
  }

  /**
   * {@code count} callers read at once, once the client is old enough to be replaced.
   *
   * @return for each caller the status of its read, or what the store threw
   */
  private List<Object> callTogether(final Running session, final int count) throws Exception {
    final var start = new CountDownLatch(1);
    try (final var callers = Executors.newFixedThreadPool(count)) {
      final var futures = new ArrayList<Future<Object>>();
      for (int i = 0; i < count; i++) {
        final Callable<Object> call =
            () -> {
              start.await();
              try {
                return statusOf(session);
              } catch (final Throwable e) {
                return e;
              }
            };
        futures.add(callers.submit(call));
      }
      start.countDown();
      final var results = new ArrayList<Object>();
      for (final var future : futures) {
        results.add(future.get(PATIENCE.toSeconds(), TimeUnit.SECONDS));
      }
      return results;
    }
  }

  private static HashiCorpVaultSession.VaultRead read() {
    return vault -> vault.logical().read("secret/a");
  }

  private static List<StubVault.Request> reads(final StubVault vault) {
    return vault.requests().stream()
        .filter(request -> request.rawPath().startsWith("/v1/secret"))
        .toList();
  }

  private static List<StubVault.Request> requestsTo(final StubVault vault, final String path) {
    return vault.requests().stream().filter(request -> request.rawPath().equals(path)).toList();
  }

  /** Waits for longer than {@link #MAX_DELAY}, the time before a 403 may replace a client. */
  private static void ageTheClient() {
    await().pollDelay(Duration.ofMillis(250)).atMost(PATIENCE).until(() -> true);
  }

  /** A sign-in publishes its client before it queues the renewal, so the queue is awaited. */
  private static void awaitQueuedTasks(final Running session, final int expected) {
    await()
        .atMost(Duration.ofSeconds(3))
        .untilAsserted(() -> assertThat(session.session().scheduledTasks()).isEqualTo(expected));
  }

  private static String auth(final String token, final int lease, final boolean renewable) {
    return "{\"auth\":{\"client_token\":\""
        + token
        + "\",\"lease_duration\":"
        + lease
        + ",\"renewable\":"
        + renewable
        + "}}";
  }

  private static TestConfig appRole(final StubVault vault) {
    return TestConfig.at(vault.address("http")).appRole("r", null, "SECRET");
  }

  private static void awaitSignedIn(final Running session) {
    await()
        .atMost(PATIENCE)
        .ignoreException(SecretStoreUnavailableException.class)
        .untilAsserted(session::client);
  }

  private static Running started(final TestConfig config, final Duration maxDelay) {
    return started(config, MIN_DELAY, maxDelay);
  }

  private static Running started(
      final TestConfig config, final Duration minDelay, final Duration maxDelay) {
    return started(config, minDelay, maxDelay, () -> ThreadLocalRandom.current().nextDouble());
  }

  /**
   * @param jitter see {@link HashiCorpVaultSession}; {@code () -> 0.5} makes every wait exact
   */
  private static Running started(
      final TestConfig config,
      final Duration minDelay,
      final Duration maxDelay,
      final DoubleSupplier jitter) {
    final var built = config.build();
    final var clients = new HashiCorpVaultClients(built);
    final var session =
        new HashiCorpVaultSession(
            built,
            clients,
            Map.of("SECRET", "s", "TOKEN", "old")::get,
            minDelay,
            maxDelay,
            HashiCorpVaultSession.REFUSED_RETRY_DELAY,
            jitter);
    session.start();
    return new Running(session, clients);
  }

  /** A started session, closed together with the clients it signs in through. */
  private record Running(HashiCorpVaultSession session, HashiCorpVaultClients clients)
      implements AutoCloseable {

    Vault client() {
      return session.client();
    }

    LogicalResponse call(final String what, final HashiCorpVaultSession.VaultRead read)
        throws VaultException {
      return session.call(what, read);
    }

    @Override
    public void close() {
      session.close();
      clients.close();
    }
  }
}

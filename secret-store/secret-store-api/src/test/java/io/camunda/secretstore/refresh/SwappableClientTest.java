/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.secretstore.refresh;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

import io.camunda.secretstore.refresh.ClientCheckException.Outcome;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

final class SwappableClientTest {

  private static final Duration TIMEOUT = Duration.ofSeconds(10);

  private final FakeClient initial = new FakeClient("initial");
  private final TestClient client = new TestClient(initial, TIMEOUT, TIMEOUT);

  @AfterEach
  void close() {
    client.close();
  }

  @Test
  void shouldSendNewWorkToTheNewClient() {
    // when
    client.refresh(Map.of("password", "new"));

    // then
    try (var lease = client.lease()) {
      assertThat(lease.client().password).isEqualTo("new");
    }
  }

  @Test
  void shouldCloseTheOldClientOnceItsWorkHasFinished() throws Exception {
    // given
    final var old = new FakeClient("old");
    try (var draining = new TestClient(old, TIMEOUT, Duration.ofHours(1))) {
      final var lease = draining.lease();
      draining.refresh(Map.of("password", "new"));

      // when
      lease.close();

      // then
      old.closed.get(TIMEOUT.toSeconds(), TimeUnit.SECONDS);
    }
  }

  @Test
  void shouldKeepTheOldClientOpenWhileItsWorkRuns() {
    // given
    final var lease = client.lease();

    // when
    client.refresh(Map.of("password", "new"));

    // then
    assertThat(initial.closed).isNotDone();
    lease.close();
  }

  @Test
  void shouldCloseTheOldClientAfterTheDrainTimeout() throws Exception {
    // given
    final var old = new FakeClient("old");
    try (var draining = new TestClient(old, TIMEOUT, Duration.ofMillis(100));
        var lease = draining.lease()) {
      // when
      draining.refresh(Map.of("password", "new"));

      // then
      old.closed.get(TIMEOUT.toSeconds(), TimeUnit.SECONDS);
    }
  }

  @Test
  void shouldBuildAndCheckTheNewClientOnTheGivenThreads() {
    // given
    final var threads = new RecordingThreadFactory();
    try (var withThreads = new TestClient(new FakeClient("old"), TIMEOUT, TIMEOUT, threads)) {
      // when
      withThreads.refresh(Map.of("password", "new"));

      // then
      assertThat(threads.made).contains(withThreads.buildThread, withThreads.checkThread);
    }
  }

  @Test
  void shouldCloseTheOldClientOnTheGivenThreads() throws Exception {
    // given
    final var threads = new RecordingThreadFactory();
    final var old = new FakeClient("old");
    try (var withThreads = new TestClient(old, TIMEOUT, TIMEOUT, threads)) {
      // when
      withThreads.refresh(Map.of("password", "new"));

      // then
      old.closed.get(TIMEOUT.toSeconds(), TimeUnit.SECONDS);
      assertThat(threads.made).contains(old.closedOn);
    }
  }

  @Test
  void shouldReportWhyTheNewClientFailedItsCheck() {
    // when
    final var thrown = catchThrowable(() -> client.refresh(Map.of("password", "wrong")));

    // then
    assertThat(thrown).isInstanceOf(ClientRefreshException.class).hasRootCauseMessage("rejected");
  }

  @Test
  void shouldSayWhenTheServiceRejectedTheNewCredentials() {
    // when
    final var thrown = catchRefreshFailure("rejected-credentials");

    // then
    assertThat(thrown.outcome()).isEqualTo(Outcome.AUTHENTICATION_FAILED);
  }

  @Test
  void shouldSayWhenTheServiceCouldntBeReached() {
    // when
    final var thrown = catchRefreshFailure("unreachable");

    // then
    assertThat(thrown.outcome()).isEqualTo(Outcome.UNREACHABLE);
  }

  @Test
  void shouldSayWhenTheServiceCouldntBeReachedToBuildTheNewClient() {
    // when
    final var thrown = catchRefreshFailure("unreachable-on-build");

    // then
    assertThat(thrown.outcome()).isEqualTo(Outcome.UNREACHABLE);
  }

  @Test
  void shouldSayNeitherWhenTheCheckDoesntTellWhy() {
    // when
    final var thrown = catchRefreshFailure("wrong");

    // then
    assertThat(thrown.outcome()).isEqualTo(Outcome.FAILED);
  }

  @Test
  void shouldKeepTheCurrentClientWhenTheCheckFails() {
    // when
    catchThrowable(() -> client.refresh(Map.of("password", "wrong")));

    // then
    assertThat(initial.closed).isNotDone();
    try (var lease = client.lease()) {
      assertThat(lease.client()).isSameAs(initial);
    }
  }

  @Test
  void shouldCloseTheNewClientWhenItsCheckFails() throws Exception {
    // when
    catchThrowable(() -> client.refresh(Map.of("password", "wrong")));

    // then
    client.built.getFirst().closed.get(TIMEOUT.toSeconds(), TimeUnit.SECONDS);
  }

  @Test
  void shouldThrowAnErrorFromTheBuildAsItIs() {
    // given
    client.buildError = new LinkageError("missing driver");

    // when
    final var thrown = catchThrowable(() -> client.refresh(Map.of("password", "new")));

    // then
    assertThat(thrown).isInstanceOf(LinkageError.class).hasMessage("missing driver");
  }

  @Test
  void shouldRejectATimeoutThatIsNotPositive() {
    // when
    final var thrown = catchThrowable(() -> new TestClient(initial, Duration.ZERO, TIMEOUT));

    // then
    assertThat(thrown).isInstanceOf(IllegalArgumentException.class).hasMessageContaining("build");
  }

  @Test
  void shouldKeepTheCurrentClientWhenTheBuildTimesOut() {
    final var current = new FakeClient("current");
    try (var slow = new TestClient(current, Duration.ofMillis(100), TIMEOUT)) {
      // given
      slow.blockBuild = new CountDownLatch(1);

      // when
      assertThatThrownBy(() -> slow.refresh(Map.of("password", "new")))
          .isInstanceOf(ClientRefreshException.class)
          .hasMessageContaining("within");

      // then
      try (var lease = slow.lease()) {
        assertThat(lease.client()).isSameAs(current);
      }
    }
  }

  @Test
  void shouldInterruptTheBuildWhenTheRefreshIsInterrupted() throws Exception {
    // given
    client.blockBuild = new CountDownLatch(1);
    final var refresh = Refresh.start(client, "new");
    awaitStarted(client.buildStarted);

    // when
    refresh.thread.interrupt();

    // then
    client.buildInterrupted.get(TIMEOUT.toSeconds(), TimeUnit.SECONDS);
  }

  @Test
  void shouldCloseAClientBuiltAfterTheRefreshIsInterrupted() throws Exception {
    // given
    client.blockBuild = new CountDownLatch(1);
    final var refresh = Refresh.start(client, "new");
    awaitStarted(client.buildStarted);
    refresh.thread.interrupt();
    assertThatThrownBy(() -> refresh.done.get(TIMEOUT.toSeconds(), TimeUnit.SECONDS))
        .hasCauseInstanceOf(ClientRefreshException.class);

    // when
    client.blockBuild.countDown();

    // then
    client
        .lateBuild
        .get(TIMEOUT.toSeconds(), TimeUnit.SECONDS)
        .closed
        .get(TIMEOUT.toSeconds(), TimeUnit.SECONDS);
  }

  @Test
  void shouldCloseALateClientWithoutTheInterruptOfItsBuild() throws Exception {
    // given
    client.blockBuild = new CountDownLatch(1);
    final var refresh = Refresh.start(client, "new");
    awaitStarted(client.buildStarted);
    refresh.thread.interrupt();
    client.buildInterrupted.get(TIMEOUT.toSeconds(), TimeUnit.SECONDS);

    // when
    client.blockBuild.countDown();

    // then
    final var late = client.lateBuild.get(TIMEOUT.toSeconds(), TimeUnit.SECONDS);
    late.closed.get(TIMEOUT.toSeconds(), TimeUnit.SECONDS);
    assertThat(late.closedWhileInterrupted).isFalse();
  }

  @Test
  void shouldCloseTheNewClientWhenTheRefreshIsInterruptedDuringItsCheck() throws Exception {
    // given
    client.blockCheck = new CountDownLatch(1);
    final var refresh = Refresh.start(client, "new");
    awaitStarted(client.checkStarted);

    // when
    refresh.thread.interrupt();

    // then
    client.built.getFirst().closed.get(TIMEOUT.toSeconds(), TimeUnit.SECONDS);
  }

  @Test
  void shouldNotWaitForTheNewClientToCloseWhenTheRefreshIsInterrupted() throws Exception {
    final var blockClose = new CountDownLatch(1);
    try {
      // given
      client.blockCheck = new CountDownLatch(1);
      client.blockClose = blockClose;
      final var refresh = Refresh.start(client, "new");
      awaitStarted(client.checkStarted);

      // when
      refresh.thread.interrupt();

      // then
      assertThatThrownBy(() -> refresh.done.get(TIMEOUT.toSeconds(), TimeUnit.SECONDS))
          .hasCauseInstanceOf(ClientRefreshException.class);
    } finally {
      blockClose.countDown();
    }
  }

  @Test
  void shouldCloseANewClientWhoseCheckIsRunningWhenClosed() throws Exception {
    final var holdCheck = new CountDownLatch(1);
    try {
      // given
      client.holdCheck = holdCheck;
      Refresh.start(client, "new");
      awaitStarted(client.checkStarted);

      // when
      client.close();

      // then
      client.built.getFirst().closed.get(TIMEOUT.toSeconds(), TimeUnit.SECONDS);
    } finally {
      holdCheck.countDown();
    }
  }

  @Test
  void shouldReportThatTheClientIsClosedWhenClosedDuringARefresh() throws Exception {
    // given
    client.blockBuild = new CountDownLatch(1);
    final var refresh = Refresh.start(client, "new");
    awaitStarted(client.buildStarted);

    // when
    client.close();

    // then
    assertThatThrownBy(() -> refresh.done.get(TIMEOUT.toSeconds(), TimeUnit.SECONDS))
        .cause()
        .isInstanceOf(ClientRefreshException.class)
        .hasMessage("The test client is closed");
  }

  @Test
  void shouldInterruptTheBuildWhenClosed() throws Exception {
    // given
    client.blockBuild = new CountDownLatch(1);
    Refresh.start(client, "new");
    awaitStarted(client.buildStarted);

    // when
    client.closeWithoutReleasing();

    // then
    client.buildInterrupted.get(TIMEOUT.toSeconds(), TimeUnit.SECONDS);
  }

  @Test
  void shouldInterruptTheCheckWhenClosed() throws Exception {
    // given
    client.blockCheck = new CountDownLatch(1);
    Refresh.start(client, "new");
    awaitStarted(client.checkStarted);

    // when
    client.closeWithoutReleasing();

    // then
    client.checkInterrupted.get(TIMEOUT.toSeconds(), TimeUnit.SECONDS);
  }

  @Test
  void shouldCloseAClientBuiltWhileClosing() throws Exception {
    // given
    client.blockBuild = new CountDownLatch(1);
    Refresh.start(client, "new");
    awaitStarted(client.buildStarted);

    // when
    client.close();

    // then
    client
        .lateBuild
        .get(TIMEOUT.toSeconds(), TimeUnit.SECONDS)
        .closed
        .get(TIMEOUT.toSeconds(), TimeUnit.SECONDS);
  }

  @Test
  void shouldCloseAnOldClientThatIsStillDrainingWhenClosed() {
    // given
    final var lease = client.lease();
    client.refresh(Map.of("password", "new"));

    // when
    client.close();

    // then
    assertThat(initial.closed).isDone();
    lease.close();
  }

  @Test
  void shouldCloseTheCurrentClientWhenAnOldClientFailsToClose() {
    // given
    final var failing = new FakeClient("failing", new AssertionError("failed to close"));
    try (var withFailing = new TestClient(failing, TIMEOUT, TIMEOUT);
        var lease = withFailing.lease()) {
      withFailing.refresh(Map.of("password", "new"));

      // when
      withFailing.close();

      // then
      assertThat(withFailing.built.getFirst().closed).isDone();
    }
  }

  @Test
  void shouldCloseTheCurrentClientWhenClosed() {
    // when
    client.close();

    // then
    assertThat(initial.closed).isDone();
  }

  @Test
  void shouldRejectLeasesOnceClosed() {
    // given
    client.close();

    // when
    final var thrown = catchThrowable(client::lease);

    // then
    assertThat(thrown).isInstanceOf(IllegalStateException.class);
  }

  private static void awaitStarted(final CountDownLatch started) throws InterruptedException {
    assertThat(started.await(TIMEOUT.toSeconds(), TimeUnit.SECONDS)).isTrue();
  }

  private ClientRefreshException catchRefreshFailure(final String password) {
    return catchThrowableOfType(
        ClientRefreshException.class, () -> client.refresh(Map.of("password", password)));
  }

  /**
   * Waits for the latch like code that doesn't respond to interruption: it carries on waiting, and
   * keeps the thread's interrupt status.
   */
  private static void awaitIgnoringInterrupts(
      final CountDownLatch latch, final CompletableFuture<Void> interrupted) {
    var wasInterrupted = false;
    while (true) {
      try {
        latch.await();
        break;
      } catch (final InterruptedException e) {
        wasInterrupted = true;
        interrupted.complete(null);
      }
    }
    if (wasInterrupted) {
      Thread.currentThread().interrupt();
    }
  }

  private record Refresh(Thread thread, CompletableFuture<Void> done) {

    private static Refresh start(final TestClient client, final String password) {
      final var done = new CompletableFuture<Void>();
      final var thread =
          Thread.ofVirtual()
              .start(
                  () -> {
                    try {
                      client.refresh(Map.of("password", password));
                      done.complete(null);
                    } catch (final Throwable e) {
                      done.completeExceptionally(e);
                    }
                  });
      return new Refresh(thread, done);
    }
  }

  private static final class RecordingThreadFactory implements ThreadFactory {

    private final List<Thread> made = new CopyOnWriteArrayList<>();

    @Override
    public Thread newThread(final Runnable task) {
      final var thread = Thread.ofPlatform().daemon().unstarted(task);
      made.add(thread);
      return thread;
    }
  }

  private static final class FakeClient implements AutoCloseable {

    private final String password;
    private final CountDownLatch blockClose;
    private final @Nullable Error closeError;
    private final CompletableFuture<Void> closed = new CompletableFuture<>();
    private volatile boolean closedWhileInterrupted;
    private volatile @Nullable Thread closedOn;

    private FakeClient(final String password) {
      this(password, new CountDownLatch(0), null);
    }

    private FakeClient(final String password, final Error closeError) {
      this(password, new CountDownLatch(0), closeError);
    }

    private FakeClient(
        final String password, final CountDownLatch blockClose, final @Nullable Error closeError) {
      this.password = password;
      this.blockClose = blockClose;
      this.closeError = closeError;
    }

    @Override
    public void close() {
      closedWhileInterrupted = Thread.currentThread().isInterrupted();
      closedOn = Thread.currentThread();
      awaitIgnoringInterrupts(blockClose, new CompletableFuture<>());
      if (closeError != null) {
        throw closeError;
      }
      closed.complete(null);
    }
  }

  private static final class TestClient extends SwappableClient<FakeClient> {

    private final List<FakeClient> built = new CopyOnWriteArrayList<>();
    private final CompletableFuture<FakeClient> lateBuild = new CompletableFuture<>();
    private final CompletableFuture<Void> buildInterrupted = new CompletableFuture<>();
    private final CompletableFuture<Void> checkInterrupted = new CompletableFuture<>();
    private final CountDownLatch buildStarted = new CountDownLatch(1);
    private final CountDownLatch checkStarted = new CountDownLatch(1);
    private volatile CountDownLatch blockBuild = new CountDownLatch(0);
    private volatile CountDownLatch blockCheck = new CountDownLatch(0);
    private volatile CountDownLatch holdCheck = new CountDownLatch(0);
    private volatile CountDownLatch blockClose = new CountDownLatch(0);
    private volatile @Nullable Error buildError;
    private volatile @Nullable Thread buildThread;
    private volatile @Nullable Thread checkThread;

    private TestClient(
        final FakeClient initial, final Duration buildTimeout, final Duration drainTimeout) {
      this(initial, buildTimeout, drainTimeout, Thread.ofPlatform().daemon().factory());
    }

    private TestClient(
        final FakeClient initial,
        final Duration buildTimeout,
        final Duration drainTimeout,
        final ThreadFactory threads) {
      super("test", Set.of("password"), initial, buildTimeout, drainTimeout, threads);
    }

    @Override
    protected FakeClient build(final Map<String, String> values) throws ClientCheckException {
      buildThread = Thread.currentThread();
      buildStarted.countDown();
      awaitIgnoringInterrupts(blockBuild, buildInterrupted);
      final var error = buildError;
      if (error != null) {
        throw error;
      }
      if ("unreachable-on-build".equals(values.get("password"))) {
        throw ClientCheckException.unreachable("unreachable", null);
      }
      final var client = new FakeClient(values.get("password"), blockClose, null);
      built.add(client);
      lateBuild.complete(client);
      return client;
    }

    @Override
    protected void check(final FakeClient client) throws ClientCheckException {
      checkThread = Thread.currentThread();
      checkStarted.countDown();
      awaitIgnoringInterrupts(blockCheck, checkInterrupted);
      awaitIgnoringInterrupts(holdCheck, new CompletableFuture<>());
      switch (client.password) {
        case "wrong" -> throw new IllegalStateException("rejected");
        case "rejected-credentials" ->
            throw ClientCheckException.authenticationFailed("rejected", null);
        case "unreachable" -> throw ClientCheckException.unreachable("unreachable", null);
        default -> {}
      }
    }

    @Override
    public void close() {
      closeWithoutReleasing();
      blockBuild.countDown();
      blockCheck.countDown();
    }

    private void closeWithoutReleasing() {
      super.close();
    }
  }
}

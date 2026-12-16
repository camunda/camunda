/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.clusterbehavior.localview;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.assertj.core.api.InstanceOfAssertFactories.STRING;

import io.camunda.zeebe.clusterbehavior.ClusterBehavior;
import io.camunda.zeebe.clusterbehavior.tracker.EnabledBehaviorListener;
import io.camunda.zeebe.scheduler.ActorThread;
import io.camunda.zeebe.scheduler.testing.ControlledActorSchedulerExtension;
import io.camunda.zeebe.test.util.logging.LogCapturer;
import io.camunda.zeebe.util.Loggers;
import io.camunda.zeebe.util.SemanticVersion;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import org.apache.logging.log4j.Level;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.Isolated;

// the captured logs would otherwise also hold errors logged by tests of other classes
@Isolated
final class LocalViewTrackerTest {

  private static final SemanticVersion VERSION = new SemanticVersion(8, 12, 3, null, null);
  private static final SemanticVersion NEWER_VERSION = new SemanticVersion(8, 13, 0, null, null);
  private static final ClusterBehavior SUPPORTED = ClusterBehavior.ofOrdinals(VERSION, 0, 1, 2);

  @RegisterExtension
  private final ControlledActorSchedulerExtension scheduler =
      new ControlledActorSchedulerExtension();

  @TempDir private Path directory;

  private final LogCapturer logs = LogCapturer.capturing(LocalViewTracker.class, Level.TRACE);
  // the tracker calls the listeners on its actor thread, not on the thread of the test
  private final List<ClusterBehavior> calls = new CopyOnWriteArrayList<>();

  @AfterEach
  void stopCapturingLogs() {
    logs.close();
  }

  @Test
  void shouldReturnTheSupportedSetItWasGiven() {
    // given
    final var tracker = new LocalViewTracker(SUPPORTED, new LocalViewFile(directory));

    // when
    final var supported = tracker.supported();

    // then
    assertThat(supported).isSameAs(SUPPORTED);
  }

  @Test
  void shouldStartWithTheViewInTheFile() throws IOException {
    // given ordinals this binary does not support
    writeFile(ClusterBehavior.ofOrdinals(VERSION, 0, 64, 1000));

    // when
    final var tracker = startTracker();

    // then
    final var enabled = tracker.enabled();
    assertThat(enabled).isEqualTo(ClusterBehavior.ofOrdinals(VERSION, 0, 64, 1000));
  }

  @Test
  void shouldReadTheFileWhenItStarts() throws IOException {
    // given a file written after the tracker was created
    final var tracker = new LocalViewTracker(SUPPORTED, new LocalViewFile(directory));
    writeFile(ClusterBehavior.ofOrdinals(VERSION, 0, 1));

    // when
    scheduler.submitActor(tracker);
    scheduler.workUntilDone();

    // then
    assertThat(tracker.enabled()).isEqualTo(ClusterBehavior.ofOrdinals(VERSION, 0, 1));
  }

  @Test
  void shouldCompleteStartedOnceTheViewIsRead() throws IOException {
    // given
    final var tracker = new LocalViewTracker(SUPPORTED, new LocalViewFile(directory));
    writeFile(ClusterBehavior.ofOrdinals(VERSION, 0, 1));
    assertThat(tracker.started()).isNotDone();

    // when
    scheduler.submitActor(tracker);
    scheduler.workUntilDone();

    // then
    assertThat(tracker.started()).isDone();
    assertThat(tracker.enabled()).isEqualTo(ClusterBehavior.ofOrdinals(VERSION, 0, 1));
  }

  @Test
  void shouldStartWithAnEmptyViewWhenThereIsNoFile() {
    // when
    final var tracker = startTracker();

    // then
    final var enabled = tracker.enabled();
    assertThat(enabled).isEqualTo(ClusterBehavior.empty());
    assertThat(directory).isEmptyDirectory();
  }

  @Test
  void shouldNotWriteTheEmptyViewOverAnUnreadableFile() throws IOException {
    // given a file that a newer binary could still read, or that an operator could repair
    final var content = "not a view".getBytes(StandardCharsets.UTF_8);
    Files.write(file(), content);

    // when
    final var tracker = startTracker();

    // then
    assertThat(tracker.enabled()).isEqualTo(ClusterBehavior.empty());
    assertThat(file()).hasBinaryContent(content);
  }

  @Test
  void shouldNotCallAListenerWhenItIsAdded() throws IOException {
    // given
    writeFile(ClusterBehavior.ofOrdinals(VERSION, 0));
    final var tracker = startTracker();

    // when
    tracker.addListener(calls::add);

    // then
    assertThat(calls).isEmpty();
  }

  @Test
  void shouldTakeAGreaterSet() throws IOException {
    // given
    writeFile(ClusterBehavior.ofOrdinals(VERSION, 0));
    final var tracker = startTracker();
    tracker.addListener(calls::add);

    // when
    updateAndWait(tracker, ClusterBehavior.ofOrdinals(NEWER_VERSION, 0, 1));

    // then
    final var grown = ClusterBehavior.ofOrdinals(NEWER_VERSION, 0, 1);
    assertThat(tracker.enabled()).isEqualTo(grown);
    assertThat(readFile()).isEqualTo(grown);
    assertThat(calls).containsExactly(grown);
    assertThat(logs.messages()).isEmpty();
  }

  @Test
  void shouldWriteAndShowAGreaterSetBeforeCallingTheListeners() {
    // given
    final var tracker = startTracker();
    final var onDisk = new CopyOnWriteArrayList<ClusterBehavior>();
    final var shown = new CopyOnWriteArrayList<ClusterBehavior>();
    tracker.addListener(
        enabled -> {
          onDisk.add(readFile());
          shown.add(tracker.enabled());
        });

    // when
    updateAndWait(tracker, ClusterBehavior.ofOrdinals(VERSION, 0));

    // then
    assertThat(onDisk).containsExactly(ClusterBehavior.ofOrdinals(VERSION, 0));
    assertThat(shown).containsExactly(ClusterBehavior.ofOrdinals(VERSION, 0));
  }

  @Test
  void shouldKeepAGrownViewAfterARestart() {
    // given
    final var tracker = startTracker();
    updateAndWait(tracker, ClusterBehavior.ofOrdinals(VERSION, 0, 1));
    tracker.closeAsync();
    scheduler.workUntilDone();

    // when
    final var restarted = startTracker();

    // then
    assertThat(restarted.enabled()).isEqualTo(ClusterBehavior.ofOrdinals(VERSION, 0, 1));
  }

  @Test
  void shouldReplaceAnUnreadableFileWithAGreaterSet() throws IOException {
    // given
    Files.write(file(), "not a view".getBytes(StandardCharsets.UTF_8));
    final var tracker = startTracker();

    // when
    updateAndWait(tracker, ClusterBehavior.ofOrdinals(VERSION, 0));

    // then
    assertThat(readFile()).isEqualTo(ClusterBehavior.ofOrdinals(VERSION, 0));
  }

  @Test
  void shouldIgnoreALowerSet() throws IOException {
    // given
    final var view = ClusterBehavior.ofOrdinals(VERSION, 0, 1);
    writeFile(view);
    final var content = Files.readAllBytes(file());
    final var tracker = startTracker();
    tracker.addListener(calls::add);

    // when a set with fewer capabilities, even with a newer behavior version
    updateAndWait(tracker, ClusterBehavior.ofOrdinals(NEWER_VERSION, 0));

    // then
    assertNothingChanged(tracker, view, content);
    assertThat(logs.messages()).isEmpty();
  }

  @Test
  void shouldIgnoreAnEqualSet() throws IOException {
    // given
    final var view = ClusterBehavior.ofOrdinals(VERSION, 0, 1);
    writeFile(view);
    final var content = Files.readAllBytes(file());
    final var tracker = startTracker();
    tracker.addListener(calls::add);

    // when
    updateAndWait(tracker, ClusterBehavior.ofOrdinals(VERSION, 1, 0));

    // then
    assertNothingChanged(tracker, view, content);
    assertThat(logs.messages()).isEmpty();
  }

  @Test
  void shouldTakeTheSameSetWithANewerBehaviorVersion() throws IOException {
    // given
    writeFile(ClusterBehavior.ofOrdinals(VERSION, 0, 1));
    final var tracker = startTracker();
    tracker.addListener(calls::add);

    // when
    updateAndWait(tracker, ClusterBehavior.ofOrdinals(NEWER_VERSION, 0, 1));

    // then
    final var newer = ClusterBehavior.ofOrdinals(NEWER_VERSION, 0, 1);
    assertThat(tracker.enabled()).isEqualTo(newer);
    assertThat(readFile()).isEqualTo(newer);
    assertThat(calls).containsExactly(newer);
    assertThat(logs.messages()).isEmpty();
  }

  @Test
  void shouldIgnoreTheSameSetWithAnOlderBehaviorVersion() throws IOException {
    // given
    final var view = ClusterBehavior.ofOrdinals(NEWER_VERSION, 0, 1);
    writeFile(view);
    final var content = Files.readAllBytes(file());
    final var tracker = startTracker();
    tracker.addListener(calls::add);

    // when
    updateAndWait(tracker, ClusterBehavior.ofOrdinals(VERSION, 0, 1));

    // then
    assertNothingChanged(tracker, view, content);
    assertThat(logs.messages()).isEmpty();
  }

  @Test
  void shouldLogAnErrorForAnIncomparableSet() throws IOException {
    // given
    final var view = ClusterBehavior.ofOrdinals(VERSION, 0, 1);
    writeFile(view);
    final var content = Files.readAllBytes(file());
    final var tracker = startTracker();
    tracker.addListener(calls::add);

    // when
    updateAndWait(tracker, ClusterBehavior.ofOrdinals(VERSION, 0, 2));

    // then
    assertNothingChanged(tracker, view, content);
    assertThat(logs.messagesAt(Level.ERROR))
        .singleElement(STRING)
        .contains("each has a capability that the other lacks");
  }

  @Test
  void shouldKeepTheViewWhenWritingFails() throws IOException {
    // given
    final var view = ClusterBehavior.ofOrdinals(VERSION, 0);
    writeFile(view);
    final var content = Files.readAllBytes(file());
    final var tracker = startTracker();
    tracker.addListener(calls::add);
    // the temp file cannot be written if a directory is in its place
    Files.createDirectory(tempFile());

    // when
    updateAndWait(tracker, ClusterBehavior.ofOrdinals(VERSION, 0, 1));

    // then
    assertNothingChanged(tracker, view, content);
    assertThat(logs.messagesAt(Level.ERROR)).singleElement(STRING).contains("writing failed");
  }

  @Test
  void shouldKeepTheViewWhenTheSetIsTooLargeForTheFile() {
    // given
    final var tracker = startTracker();
    tracker.addListener(calls::add);
    // each word of the bitmask takes at least one byte in the file
    final var tooLarge =
        ClusterBehavior.ofOrdinals(VERSION, LocalViewFile.MAX_FILE_LENGTH * Long.SIZE);

    // when
    updateAndWait(tracker, tooLarge);

    // then
    assertThat(tracker.enabled()).isEqualTo(ClusterBehavior.empty());
    assertThat(file()).doesNotExist();
    assertThat(calls).isEmpty();
    assertThat(logs.messagesAt(Level.ERROR)).singleElement(STRING).contains("writing failed");
  }

  @Test
  void shouldTakeAGreaterSetAfterAWriteFailed() throws IOException {
    // given
    final var tracker = startTracker();
    tracker.addListener(calls::add);
    Files.createDirectory(tempFile());
    updateAndWait(tracker, ClusterBehavior.ofOrdinals(VERSION, 0));
    Files.delete(tempFile());

    // when
    updateAndWait(tracker, ClusterBehavior.ofOrdinals(VERSION, 0));

    // then
    assertThat(tracker.enabled()).isEqualTo(ClusterBehavior.ofOrdinals(VERSION, 0));
    assertThat(readFile()).isEqualTo(ClusterBehavior.ofOrdinals(VERSION, 0));
    assertThat(calls).containsExactly(ClusterBehavior.ofOrdinals(VERSION, 0));
  }

  @Test
  void shouldWriteTheSetLaterWhenWritingFails() throws IOException {
    // given
    final var tracker = startTracker();
    tracker.addListener(calls::add);
    Files.createDirectory(tempFile());
    updateAndWait(tracker, ClusterBehavior.ofOrdinals(VERSION, 0));
    Files.delete(tempFile());

    // when
    waitForRetry();

    // then
    assertThat(tracker.enabled()).isEqualTo(ClusterBehavior.ofOrdinals(VERSION, 0));
    assertThat(readFile()).isEqualTo(ClusterBehavior.ofOrdinals(VERSION, 0));
    assertThat(calls).containsExactly(ClusterBehavior.ofOrdinals(VERSION, 0));
  }

  @Test
  void shouldKeepTryingWhileWritingFails() throws IOException {
    // given
    final var tracker = startTracker();
    tracker.addListener(calls::add);
    Files.createDirectory(tempFile());
    updateAndWait(tracker, ClusterBehavior.ofOrdinals(VERSION, 0));
    waitForRetry();
    Files.delete(tempFile());

    // when
    waitForRetry();

    // then
    assertThat(tracker.enabled()).isEqualTo(ClusterBehavior.ofOrdinals(VERSION, 0));
    assertThat(readFile()).isEqualTo(ClusterBehavior.ofOrdinals(VERSION, 0));
    assertThat(calls).containsExactly(ClusterBehavior.ofOrdinals(VERSION, 0));
    assertThat(logs.messagesAt(Level.ERROR))
        .hasSize(2)
        .allSatisfy(message -> assertThat(message).contains("trying again later"));
  }

  @Test
  void shouldTryAgainWithTheGreatestSetThatFailed() throws IOException {
    // given a lower set that fails after a greater one
    final var tracker = startTracker();
    tracker.addListener(calls::add);
    Files.createDirectory(tempFile());
    updateAndWait(tracker, ClusterBehavior.ofOrdinals(VERSION, 0));
    updateAndWait(tracker, ClusterBehavior.ofOrdinals(VERSION, 0, 1));
    updateAndWait(tracker, ClusterBehavior.ofOrdinals(VERSION, 0));
    Files.delete(tempFile());

    // when
    waitForRetry();

    // then
    assertThat(tracker.enabled()).isEqualTo(ClusterBehavior.ofOrdinals(VERSION, 0, 1));
    assertThat(readFile()).isEqualTo(ClusterBehavior.ofOrdinals(VERSION, 0, 1));
    assertThat(calls).containsExactly(ClusterBehavior.ofOrdinals(VERSION, 0, 1));
  }

  @Test
  void shouldLogAnErrorForAFailedSetIncomparableWithTheWaitingOne() throws IOException {
    // given
    final var tracker = startTracker();
    Files.createDirectory(tempFile());
    updateAndWait(tracker, ClusterBehavior.ofOrdinals(VERSION, 0, 1));

    // when
    updateAndWait(tracker, ClusterBehavior.ofOrdinals(VERSION, 0, 2));

    // then it keeps the set that waits
    assertThat(logs.messagesAt(Level.ERROR))
        .filteredOn(message -> message.contains("each has a capability that the other lacks"))
        .singleElement(STRING)
        .contains("Trying again only with");
    Files.delete(tempFile());
    waitForRetry();
    assertThat(tracker.enabled()).isEqualTo(ClusterBehavior.ofOrdinals(VERSION, 0, 1));
    assertThat(readFile()).isEqualTo(ClusterBehavior.ofOrdinals(VERSION, 0, 1));
  }

  @Test
  void shouldNotTryAgainWithASetTooLargeForTheFile() {
    // given
    final var tracker = startTracker();
    tracker.addListener(calls::add);
    final var tooLarge =
        ClusterBehavior.ofOrdinals(VERSION, LocalViewFile.MAX_FILE_LENGTH * Long.SIZE);
    updateAndWait(tracker, tooLarge);

    // when
    waitForRetry();

    // then
    assertThat(tracker.enabled()).isEqualTo(ClusterBehavior.empty());
    assertThat(file()).doesNotExist();
    assertThat(calls).isEmpty();
    assertThat(logs.messagesAt(Level.ERROR)).singleElement(STRING).contains("writing failed");
  }

  @Test
  void shouldWaitTheShortestDelayAgainAfterAWriteSucceeded() throws IOException {
    // given a write that failed and then succeeded, followed by another write that failed
    final var tracker = startTracker();
    Files.createDirectory(tempFile());
    updateAndWait(tracker, ClusterBehavior.ofOrdinals(VERSION, 0));
    Files.delete(tempFile());
    waitForRetry();
    Files.createDirectory(tempFile());
    updateAndWait(tracker, ClusterBehavior.ofOrdinals(VERSION, 0, 1));
    Files.delete(tempFile());

    // when the shortest delay passed, even with its jitter of 10%, but not the second delay
    scheduler.updateClock(LocalViewTracker.MIN_RETRY_DELAY.multipliedBy(6).dividedBy(5));
    scheduler.workUntilDone();

    // then
    assertThat(tracker.enabled()).isEqualTo(ClusterBehavior.ofOrdinals(VERSION, 0, 1));
  }

  @Test
  void shouldWriteAWaitingSetOnceWritingAnotherSetSucceeds() throws IOException {
    // given a set that failed and waits to be tried again
    final var tracker = startTracker();
    tracker.addListener(calls::add);
    Files.createDirectory(tempFile());
    updateAndWait(tracker, ClusterBehavior.ofOrdinals(VERSION, 0, 1));
    Files.delete(tempFile());

    // when a lower set is written before the retry is due
    updateAndWait(tracker, ClusterBehavior.ofOrdinals(VERSION, 0));

    // then
    assertThat(tracker.enabled()).isEqualTo(ClusterBehavior.ofOrdinals(VERSION, 0, 1));
    assertThat(readFile()).isEqualTo(ClusterBehavior.ofOrdinals(VERSION, 0, 1));
    assertThat(calls)
        .containsExactly(
            ClusterBehavior.ofOrdinals(VERSION, 0), ClusterBehavior.ofOrdinals(VERSION, 0, 1));
  }

  @Test
  void shouldTryAgainWithASetThatFailedAfterAnotherSetWasWritten() throws IOException {
    // given a set that failed, an incomparable set that was written, and a greater set that failed
    final var tracker = startTracker();
    Files.createDirectory(tempFile());
    updateAndWait(tracker, ClusterBehavior.ofOrdinals(VERSION, 0, 1));
    Files.delete(tempFile());
    updateAndWait(tracker, ClusterBehavior.ofOrdinals(VERSION, 0, 2));
    Files.createDirectory(tempFile());
    updateAndWait(tracker, ClusterBehavior.ofOrdinals(VERSION, 0, 2, 3));
    Files.delete(tempFile());

    // when
    waitForRetry();

    // then
    assertThat(tracker.enabled()).isEqualTo(ClusterBehavior.ofOrdinals(VERSION, 0, 2, 3));
    assertThat(readFile()).isEqualTo(ClusterBehavior.ofOrdinals(VERSION, 0, 2, 3));
  }

  @Test
  void shouldWaitTheShortestDelayAgainAfterAnotherSetWasWritten() throws IOException {
    // given a set that failed three times, so that its next retry waits longer than the shortest
    // delay, even with its jitter of 10%
    final var tracker = startTracker();
    Files.createDirectory(tempFile());
    updateAndWait(tracker, ClusterBehavior.ofOrdinals(VERSION, 0));
    waitForRetry();
    waitForRetry();
    Files.delete(tempFile());
    // and a greater set that was written before that retry was due, followed by one that failed
    updateAndWait(tracker, ClusterBehavior.ofOrdinals(VERSION, 0, 1));
    Files.createDirectory(tempFile());
    updateAndWait(tracker, ClusterBehavior.ofOrdinals(VERSION, 0, 1, 2));
    Files.delete(tempFile());

    // when the shortest delay passed, even with its jitter of 10%
    scheduler.updateClock(LocalViewTracker.MIN_RETRY_DELAY.multipliedBy(6).dividedBy(5));
    scheduler.workUntilDone();

    // then
    assertThat(tracker.enabled()).isEqualTo(ClusterBehavior.ofOrdinals(VERSION, 0, 1, 2));
  }

  @Test
  void shouldNotTryAgainEarlyAfterAnotherSetWasWritten() throws IOException {
    // given a set that failed, and another set that was written before the shortest delay passed,
    // even with its jitter of 10%
    final var tracker = startTracker();
    Files.createDirectory(tempFile());
    updateAndWait(tracker, ClusterBehavior.ofOrdinals(VERSION, 0, 1));
    scheduler.updateClock(LocalViewTracker.MIN_RETRY_DELAY.multipliedBy(4).dividedBy(5));
    scheduler.workUntilDone();
    Files.delete(tempFile());
    updateAndWait(tracker, ClusterBehavior.ofOrdinals(VERSION, 0));
    // and a greater set that failed after that
    Files.createDirectory(tempFile());
    updateAndWait(tracker, ClusterBehavior.ofOrdinals(VERSION, 0, 1, 2));
    Files.delete(tempFile());

    // when the shortest delay passed since the first failure, but not since the last one
    scheduler.updateClock(LocalViewTracker.MIN_RETRY_DELAY.multipliedBy(2).dividedBy(5));
    scheduler.workUntilDone();

    // then
    assertThat(tracker.enabled()).isEqualTo(ClusterBehavior.ofOrdinals(VERSION, 0, 1));
  }

  @Test
  void shouldIgnoreATimerWhoseRetryAlreadyRan() throws IOException {
    // given a set that failed, and whose timer fires while a lower set waits to be written
    final var tracker = startTracker();
    Files.createDirectory(tempFile());
    updateAndWait(tracker, ClusterBehavior.ofOrdinals(VERSION, 0, 1));
    Files.delete(tempFile());
    tracker.update(ClusterBehavior.ofOrdinals(VERSION, 0));
    scheduler.updateClock(LocalViewTracker.MAX_RETRY_DELAY.multipliedBy(2));
    // and writing fails again right after the lower set is written
    tracker.addListener(enabled -> createDirectory(tempFile()));

    // when
    scheduler.workUntilDone();

    // then the failed set was tried again once, right after the lower set was written
    assertThat(logs.messagesAt(Level.ERROR))
        .hasSize(2)
        .allSatisfy(message -> assertThat(message).contains("trying again later"));
  }

  @Test
  void shouldIgnoreATimerWhoseRetryAlreadyWroteTheSet() throws IOException {
    // given a set that failed, and whose timer fires while a lower set waits to be written
    final var tracker = startTracker();
    tracker.addListener(calls::add);
    Files.createDirectory(tempFile());
    updateAndWait(tracker, ClusterBehavior.ofOrdinals(VERSION, 0, 1));
    Files.delete(tempFile());
    tracker.update(ClusterBehavior.ofOrdinals(VERSION, 0));
    scheduler.updateClock(LocalViewTracker.MAX_RETRY_DELAY.multipliedBy(2));

    // when
    try (final var actorLogs = LogCapturer.capturing(Loggers.ACTOR_LOGGER.getName(), Level.ERROR)) {
      scheduler.workUntilDone();

      // then
      assertThat(actorLogs.messages()).isEmpty();
    }
    assertThat(tracker.enabled()).isEqualTo(ClusterBehavior.ofOrdinals(VERSION, 0, 1));
    assertThat(calls)
        .containsExactly(
            ClusterBehavior.ofOrdinals(VERSION, 0), ClusterBehavior.ofOrdinals(VERSION, 0, 1));
  }

  @Test
  void shouldCallTheOtherListenersWhenOneThrows() {
    // given two listeners that both throw, so that one of them is called after the other threw
    final var tracker = startTracker();
    for (int i = 0; i < 2; i++) {
      tracker.addListener(
          enabled -> {
            calls.add(enabled);
            throw new IllegalStateException("expected");
          });
    }

    // when
    updateAndWait(tracker, ClusterBehavior.ofOrdinals(VERSION, 0));

    // then
    assertThat(calls)
        .containsExactly(
            ClusterBehavior.ofOrdinals(VERSION, 0), ClusterBehavior.ofOrdinals(VERSION, 0));
    assertThat(logs.messagesAt(Level.ERROR))
        .hasSize(2)
        .allSatisfy(message -> assertThat(message).contains("threw an exception"));
  }

  @Test
  void shouldNotCallARemovedListener() {
    // given
    final var tracker = startTracker();
    final EnabledBehaviorListener listener = calls::add;
    tracker.addListener(listener);

    // when
    tracker.removeListener(listener);
    updateAndWait(tracker, ClusterBehavior.ofOrdinals(VERSION, 0));

    // then
    assertThat(calls).isEmpty();
  }

  @Test
  void shouldCallTheListenersOnTheActorThread() {
    // given
    final var tracker = startTracker();
    final var threads = new CopyOnWriteArrayList<Thread>();
    tracker.addListener(enabled -> threads.add(Thread.currentThread()));

    // when
    updateAndWait(tracker, ClusterBehavior.ofOrdinals(VERSION, 0));

    // then
    assertThat(threads).singleElement().isInstanceOf(ActorThread.class);
  }

  @Test
  void shouldReturnBeforeApplyingAnUpdate() {
    // given
    final var tracker = startTracker();
    tracker.addListener(calls::add);

    // when
    tracker.update(ClusterBehavior.ofOrdinals(VERSION, 0));

    // then the actor has not run yet
    assertThat(tracker.enabled()).isEqualTo(ClusterBehavior.empty());
    assertThat(file()).doesNotExist();
    assertThat(calls).isEmpty();

    scheduler.workUntilDone();
    assertThat(tracker.enabled()).isEqualTo(ClusterBehavior.ofOrdinals(VERSION, 0));
  }

  @Test
  void shouldApplyUpdatesInTheOrderTheyArrive() {
    // given
    final var tracker = startTracker();
    tracker.addListener(calls::add);

    // when
    tracker.update(ClusterBehavior.ofOrdinals(VERSION, 0, 1));
    tracker.update(ClusterBehavior.ofOrdinals(VERSION, 0));
    tracker.update(ClusterBehavior.ofOrdinals(VERSION, 0, 1, 2));
    scheduler.workUntilDone();

    // then the second set is lower than the first, so the view takes only the first and the third
    assertThat(calls)
        .containsExactly(
            ClusterBehavior.ofOrdinals(VERSION, 0, 1),
            ClusterBehavior.ofOrdinals(VERSION, 0, 1, 2));
    assertThat(readFile()).isEqualTo(ClusterBehavior.ofOrdinals(VERSION, 0, 1, 2));
  }

  @Test
  void shouldApplyUpdatesSentByAListenerInTheOrderTheyArrive() {
    // given a listener that sends two greater sets when the view first grows
    final var tracker = startTracker();
    tracker.addListener(calls::add);
    tracker.addListener(
        grown -> {
          if (grown.equals(ClusterBehavior.ofOrdinals(VERSION, 0))) {
            tracker.update(ClusterBehavior.ofOrdinals(VERSION, 0, 1));
            tracker.update(ClusterBehavior.ofOrdinals(VERSION, 0, 1, 2));
          }
        });

    // when
    updateAndWait(tracker, ClusterBehavior.ofOrdinals(VERSION, 0));

    // then
    assertThat(calls)
        .containsExactly(
            ClusterBehavior.ofOrdinals(VERSION, 0),
            ClusterBehavior.ofOrdinals(VERSION, 0, 1),
            ClusterBehavior.ofOrdinals(VERSION, 0, 1, 2));
    assertThat(readFile()).isEqualTo(ClusterBehavior.ofOrdinals(VERSION, 0, 1, 2));
  }

  @Test
  void shouldApplyTheUpdatesSentBeforeClosing() {
    // given
    final var tracker = startTracker();
    tracker.addListener(calls::add);
    tracker.update(ClusterBehavior.ofOrdinals(VERSION, 0));

    // when
    final var closed = tracker.closeAsync();
    scheduler.workUntilDone();

    // then
    assertThat(closed).isDone();
    assertThat(readFile()).isEqualTo(ClusterBehavior.ofOrdinals(VERSION, 0));
    assertThat(calls).containsExactly(ClusterBehavior.ofOrdinals(VERSION, 0));
  }

  @Test
  void shouldDropAnUpdateSentAfterClosing() {
    // given
    final var tracker = startTracker();
    tracker.closeAsync();
    scheduler.workUntilDone();

    // when
    final var thrown = catchThrowable(() -> tracker.update(ClusterBehavior.ofOrdinals(VERSION, 0)));
    scheduler.workUntilDone();

    // then
    assertThat(thrown).isNull();
    assertThat(tracker.enabled()).isEqualTo(ClusterBehavior.empty());
    assertThat(file()).doesNotExist();
  }

  @Test
  void shouldDropAnUpdateSentBeforeStarting() {
    // given
    final var tracker = new LocalViewTracker(SUPPORTED, new LocalViewFile(directory));

    // when
    final var thrown = catchThrowable(() -> tracker.update(ClusterBehavior.ofOrdinals(VERSION, 0)));
    scheduler.submitActor(tracker);
    scheduler.workUntilDone();

    // then
    assertThat(thrown).isNull();
    assertThat(tracker.enabled()).isEqualTo(ClusterBehavior.empty());
    assertThat(file()).doesNotExist();
  }

  private LocalViewTracker startTracker() {
    final var tracker = new LocalViewTracker(SUPPORTED, new LocalViewFile(directory));
    scheduler.submitActor(tracker);
    scheduler.workUntilDone();
    return tracker;
  }

  private void updateAndWait(final LocalViewTracker tracker, final ClusterBehavior received) {
    tracker.update(received);
    scheduler.workUntilDone();
  }

  private void waitForRetry() {
    // longer than the longest delay, even with its jitter
    scheduler.updateClock(LocalViewTracker.MAX_RETRY_DELAY.multipliedBy(2));
    scheduler.workUntilDone();
  }

  private void writeFile(final ClusterBehavior view) throws IOException {
    new LocalViewFile(directory).write(view);
  }

  private ClusterBehavior readFile() {
    return new LocalViewFile(directory).read();
  }

  private Path file() {
    return directory.resolve(LocalViewFile.FILE_NAME);
  }

  private Path tempFile() {
    return directory.resolve(LocalViewFile.FILE_NAME + ".tmp");
  }

  // a directory at the temporary file's path makes writing the file fail
  private static void createDirectory(final Path path) {
    try {
      Files.createDirectory(path);
    } catch (final IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  private void assertNothingChanged(
      final LocalViewTracker tracker, final ClusterBehavior view, final byte[] content) {
    assertThat(tracker.enabled()).isEqualTo(view);
    assertThat(file()).hasBinaryContent(content);
    assertThat(calls).isEmpty();
  }
}

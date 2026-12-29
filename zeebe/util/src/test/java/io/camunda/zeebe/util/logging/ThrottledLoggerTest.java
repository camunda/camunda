/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.util.logging;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockingDetails;
import static org.mockito.Mockito.when;

import java.lang.reflect.Method;
import java.time.Duration;
import java.time.Instant;
import java.time.InstantSource;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Predicate;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.slf4j.Logger;
import org.slf4j.Marker;
import org.slf4j.event.Level;
import org.slf4j.event.LoggingEvent;
import org.slf4j.spi.LoggingEventAware;

final class ThrottledLoggerTest {

  private static final Pattern SUPPRESSED_COUNT = Pattern.compile("\\[(\\d+) suppressed");
  private static final Duration INTERVAL = Duration.ofSeconds(10);
  private static final Duration OUTLASTS_THE_TEST = Duration.ofMinutes(1);
  private static final Map<Class<?>, Object> SAMPLE_ARGUMENTS =
      Map.of(
          Marker.class,
          mock(Marker.class),
          String.class,
          "message",
          Object.class,
          "argument",
          Object[].class,
          new Object[] {"first", "second"},
          Throwable.class,
          new RuntimeException("failure"));

  private final AtomicLong now =
      new AtomicLong(Instant.parse("2026-01-01T00:00:00Z").toEpochMilli());
  private final InstantSource clock = () -> Instant.ofEpochMilli(now.get());

  private void advance(final Duration duration) {
    now.addAndGet(duration.toMillis());
  }

  @Test
  void shouldLogOnlyOnceWithinTheInterval() {
    // given
    final var delegate = enabledDelegate();
    final var logger = new ThrottledLogger(delegate, OUTLASTS_THE_TEST);

    // when
    for (int i = 0; i < 10; i++) {
      logger.debug("message");
    }

    // then
    assertThat(messagesSentTo(delegate)).containsExactly("message");
  }

  @ParameterizedTest
  @MethodSource("loggingMethods")
  void shouldNotTakeTheIntervalForACallAtADisabledLevel(final Method method) throws Exception {
    // given a call while its level is disabled
    final var levelEnabled = new AtomicBoolean(false);
    final var delegate = delegateWithLevelCheck(method, levelEnabled);
    final var logger = new ThrottledLogger(delegate, INTERVAL, clock);
    final var arguments = argumentsOf(method);
    method.invoke(logger, arguments);

    // when the level is enabled within the same interval
    levelEnabled.set(true);
    method.invoke(logger, arguments);

    // then the call is logged once, and the disabled one is not reported as suppressed
    assertThat(messagesSentTo(delegate)).containsExactly("message");
  }

  @Test
  void shouldNotCountACallAtADisabledLevelAsSuppressed() {
    // given a logged message
    final var delegate = enabledDelegate();
    final var logger = new ThrottledLogger(delegate, INTERVAL, clock);
    logger.warn("message");

    // when the level is disabled for a call within the interval of that message
    when(delegate.isWarnEnabled()).thenReturn(false);
    logger.warn("disabled");
    when(delegate.isWarnEnabled()).thenReturn(true);
    advance(INTERVAL);
    logger.warn("message");

    // then the next message reports no suppressed call
    assertThat(messagesSentTo(delegate)).containsExactly("message", "message");
  }

  @ParameterizedTest
  @MethodSource("loggingMethods")
  void shouldThrottleEveryOverloadOnlyByMessagesOfItsOwnLevel(final Method method)
      throws Exception {
    // given a logged message of every other level
    final var delegate = delegateWithLevelCheck(method, new AtomicBoolean(true));
    final var logger = new ThrottledLogger(delegate, INTERVAL, clock);
    Arrays.stream(Level.values())
        .filter(level -> !level.name().equalsIgnoreCase(method.getName()))
        .forEach(level -> logger.atLevel(level).log("other"));
    final var arguments = argumentsOf(method);

    // when the overload is called twice within the interval
    method.invoke(logger, arguments);
    method.invoke(logger, arguments);

    // then only the first of the two calls is logged
    assertThat(messagesSentTo(delegate)).containsOnlyOnce("message");
  }

  @ParameterizedTest
  @MethodSource("loggingMethods")
  void shouldForwardEveryOverloadWithItsMarkerArgumentsAndCause(final Method method)
      throws Exception {
    // given
    final var delegate = enabledDelegate();
    final var logger = new ThrottledLogger(delegate, INTERVAL, clock);
    final var arguments = argumentsOf(method);

    // when
    method.invoke(logger, arguments);

    // then
    final var event = eventsSentTo(delegate).getFirst();
    assertThat(event.getLevel().name()).isEqualToIgnoringCase(method.getName());
    assertThat(event.getMessage()).isEqualTo("message");
    assertThat(event.getMarkers()).isEqualTo(takesMarker(method) ? List.of(arguments[0]) : null);
    assertThat(argumentsAndCauseOf(event)).isEqualTo(valuesAfterTheMessage(method, arguments));
    assertThat(event.getThrowable())
        .isSameAs(arguments[arguments.length - 1] instanceof final Throwable cause ? cause : null);
  }

  @Test
  void shouldReportSuppressedCallsOnTheNextMessageOfTheSameLevel() {
    // given a suppressed warning
    final var delegate = enabledDelegate();
    final var logger = new ThrottledLogger(delegate, INTERVAL, clock);
    logger.warn("warning");
    logger.warn("warning");

    // when an error is logged before the next warning
    logger.error("error");
    advance(INTERVAL);
    logger.warn("warning");

    // then the suppressed warning is reported on the warning, not on the error
    assertThat(messagesSentTo(delegate))
        .containsExactly(
            "warning", "error", "warning [1 suppressed since last log, ongoing for 10s]");
  }

  @Test
  void shouldReportSuppressedCallsAndStreakDurationOnNextLoggedMessage() {
    // given
    final var delegate = enabledDelegate();
    final var logger = new ThrottledLogger(delegate, INTERVAL, clock);
    logger.debug("message");

    // when 9 calls are suppressed before the interval elapses
    for (int i = 0; i < 9; i++) {
      advance(Duration.ofSeconds(1));
      logger.debug("message");
    }
    advance(Duration.ofSeconds(1));
    logger.debug("message");

    // then
    assertThat(messagesSentTo(delegate))
        .containsExactly("message", "message [9 suppressed since last log, ongoing for 10s]");
  }

  @Test
  void shouldKeepReportingTheSameStreakWhileItContinues() {
    // given
    final var delegate = enabledDelegate();
    final var logger = new ThrottledLogger(delegate, INTERVAL, clock);

    // when the calls continue for 70 seconds
    for (int i = 0; i <= 70; i++) {
      logger.debug("message");
      advance(Duration.ofSeconds(1));
    }

    // then the count restarts after each logged message, the duration keeps growing
    assertThat(messagesSentTo(delegate))
        .contains("message [9 suppressed since last log, ongoing for 1m 0s]");
  }

  @ParameterizedTest
  @CsvSource({"PT59S, 59s", "PT1M5S, 1m 5s", "PT59M59S, 59m 59s", "PT1H1M30S, 1h 1m"})
  void shouldFormatTheStreakDuration(final Duration streak, final String formatted) {
    // given a suppressed call
    final var delegate = enabledDelegate();
    final var logger = new ThrottledLogger(delegate, streak, clock);
    logger.warn("message");
    logger.warn("message");

    // when the next message is logged after the given time
    advance(streak);
    logger.warn("message");

    // then
    assertThat(messagesSentTo(delegate))
        .containsExactly(
            "message", "message [1 suppressed since last log, ongoing for " + formatted + "]");
  }

  @Test
  void shouldNotChangeMessageWhenNothingWasSuppressed() {
    // given
    final var delegate = enabledDelegate();
    final var logger = new ThrottledLogger(delegate, INTERVAL, clock);

    // when
    logger.debug("message");
    advance(INTERVAL);
    logger.debug("message");
    advance(INTERVAL);
    logger.debug("message");

    // then
    assertThat(messagesSentTo(delegate)).containsExactly("message", "message", "message");
  }

  @Test
  void shouldReportSuppressedCallsOfAnEndedStreakWithoutItsDuration() {
    // given a suppressed call
    final var delegate = enabledDelegate();
    final var logger = new ThrottledLogger(delegate, INTERVAL, clock);
    logger.debug("message");
    advance(Duration.ofSeconds(1));
    logger.debug("message");

    // when no call is made for longer than twice the interval
    advance(Duration.ofSeconds(25));
    logger.debug("message");

    // then the suppressed call is still reported, but the new streak has no duration yet
    assertThat(messagesSentTo(delegate))
        .containsExactly("message", "message [1 suppressed since last log]");
  }

  @Test
  void shouldKeepArgumentsWhenAppendingSuffix() {
    // given
    final var delegate = enabledDelegate();
    final var logger = new ThrottledLogger(delegate, INTERVAL, clock);
    final var error = new RuntimeException("failure");
    logger.warn("first {}", "a", error);
    advance(Duration.ofSeconds(1));
    logger.warn("suppressed");

    // when
    advance(Duration.ofSeconds(9));
    logger.warn("second {}", "b", error);

    // then
    final var events = eventsSentTo(delegate);
    assertThat(events)
        .extracting(LoggingEvent::getMessage)
        .containsExactly("first {}", "second {} [1 suppressed since last log, ongoing for 10s]");
    assertThat(events.getLast().getArguments()).containsExactly("b");
    assertThat(events.getLast().getThrowable()).isSameAs(error);
  }

  @Test
  void shouldThrottleInterruptedThreadWithinTheInterval() {
    // given
    final var delegate = enabledDelegate();
    final var logger = new ThrottledLogger(delegate, OUTLASTS_THE_TEST, clock);
    logger.debug("first");

    // when
    Thread.currentThread().interrupt();
    try {
      logger.debug("interrupted");

      // then the call is suppressed and the thread is still interrupted
      assertThat(Thread.currentThread().isInterrupted()).isTrue();
    } finally {
      Thread.interrupted();
    }
    assertThat(messagesSentTo(delegate)).containsExactly("first");
  }

  @Test
  void shouldThrottleThreadThatStaysInterruptedAfterTheInterval() {
    // given
    final var delegate = enabledDelegate();
    final var logger = new ThrottledLogger(delegate, INTERVAL, clock);
    logger.debug("first");
    advance(Duration.ofSeconds(1));
    logger.debug("suppressed");
    advance(Duration.ofSeconds(9));

    // when a thread keeps its interrupt flag set while logging, as a retry loop might
    Thread.currentThread().interrupt();
    try {
      for (int i = 0; i < 100; i++) {
        logger.debug("interrupted");
      }

      // then it is still interrupted
      assertThat(Thread.currentThread().isInterrupted()).isTrue();
    } finally {
      Thread.interrupted();
    }

    // and only its first call is logged, like for any other thread
    assertThat(messagesSentTo(delegate))
        .containsExactly("first", "interrupted [1 suppressed since last log, ongoing for 10s]");
  }

  @Test
  void shouldCountCallAsSuppressedWithoutWaitingWhenAnotherThreadHoldsTheLock() throws Exception {
    // given a lock held by the test thread, while the call comes from another one
    final var lock = new ReentrantLock();
    final var delegate = enabledDelegate();
    final var logger = new ThrottledLogger(delegate, OUTLASTS_THE_TEST, clock, () -> lock);
    final var caller = new Thread(() -> logger.debug("concurrent"));
    // a daemon thread cannot keep the JVM alive if the test fails
    caller.setDaemon(true);

    lock.lock();
    try {
      // when
      caller.start();
      caller.join(10_000);

      // then the call did not wait for the lock
      assertThat(caller.isAlive()).isFalse();
    } finally {
      lock.unlock();
      caller.join(10_000);
    }

    // and it was counted as suppressed
    logger.debug("next");
    assertThat(messagesSentTo(delegate)).containsExactly("next [1 suppressed since last log]");
  }

  @Test
  void shouldCountEverySuppressedCallWhenManyThreadsLog() throws InterruptedException {
    // given
    final var delegate = enabledDelegate();
    final var logger = new ThrottledLogger(delegate, INTERVAL, clock);
    final int threads = 16;
    final int callsPerThread = 1_000;
    final var start = new CountDownLatch(1);
    final var executor = Executors.newFixedThreadPool(threads);

    try {
      // when the clock stands still, so that only the very first call is logged
      for (int i = 0; i < threads; i++) {
        executor.execute(
            () -> {
              try {
                start.await();
              } catch (final InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
              }
              for (int c = 0; c < callsPerThread; c++) {
                logger.debug("message");
              }
            });
      }
      start.countDown();
      executor.shutdown();
      assertThat(executor.awaitTermination(30, TimeUnit.SECONDS)).isTrue();
      advance(INTERVAL);
      logger.debug("message");

      // then exactly two messages were logged, and no suppressed call was lost; calls racing the
      // first message may be reported on it rather than on the second one
      final var messages = messagesSentTo(delegate);
      assertThat(messages).hasSize(2);
      assertThat(messages.stream().mapToLong(ThrottledLoggerTest::suppressedCount).sum())
          .isEqualTo(threads * callsPerThread - 1);
    } finally {
      executor.shutdownNow();
    }
  }

  @Test
  void shouldLogOnceWhenManyThreadsLogAtTheSameTime() throws InterruptedException {
    // given a delegate that blocks inside the first log call, so that every other thread has to
    // decide whether to log while the first one is still logging
    final var delegate = enabledDelegate();
    final var release = new CountDownLatch(1);
    doAnswer(
            invocation -> {
              release.await();
              return null;
            })
        .when(delegate)
        .log(any(LoggingEvent.class));
    // the interval only has to outlast the test, so that it cannot expire while the threads race
    final var logger = new ThrottledLogger(delegate, OUTLASTS_THE_TEST);

    final int threads = 32;
    // one thread wins the interval and stays inside the delegate, all others must return
    final int callersThatMustNotLog = threads - 1;
    final var start = new CountDownLatch(1);
    final var returned = new CountDownLatch(callersThatMustNotLog);
    final var executor = Executors.newFixedThreadPool(threads);

    try {
      // when
      for (int i = 0; i < threads; i++) {
        executor.execute(
            () -> {
              try {
                start.await();
              } catch (final InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
              }
              logger.debug("message");
              returned.countDown();
            });
      }
      start.countDown();

      // then all callers but the one that is logging return without logging
      assertThat(returned.await(10, TimeUnit.SECONDS)).isTrue();
      release.countDown();
      executor.shutdown();
      assertThat(executor.awaitTermination(10, TimeUnit.SECONDS)).isTrue();
      // callers that lost the race may already be counted on the winner's message
      assertThat(messagesSentTo(delegate)).singleElement().asString().startsWith("message");
    } finally {
      release.countDown();
      executor.shutdownNow();
    }
  }

  private static long suppressedCount(final String message) {
    final var matcher = SUPPRESSED_COUNT.matcher(message);
    return matcher.find() ? Long.parseLong(matcher.group(1)) : 0;
  }

  private static EventLogger enabledDelegate() {
    return delegate(levelCheck -> true);
  }

  private static EventLogger delegate(final Predicate<Method> levelCheck) {
    return mock(
        EventLogger.class,
        invocation -> {
          final var called = invocation.getMethod();
          if (called.getReturnType() == boolean.class) {
            return levelCheck.test(called);
          }
          return called.isDefault() ? invocation.callRealMethod() : null;
        });
  }

  private static List<LoggingEvent> eventsSentTo(final Logger delegate) {
    return mockingDetails(delegate).getInvocations().stream()
        .filter(call -> call.getMethod().getName().equals("log"))
        .map(call -> call.<LoggingEvent>getArgument(0))
        .toList();
  }

  private static List<String> messagesSentTo(final Logger delegate) {
    return eventsSentTo(delegate).stream().map(LoggingEvent::getMessage).toList();
  }

  private static List<Object> argumentsAndCauseOf(final LoggingEvent event) {
    return Stream.concat(
            Stream.ofNullable(event.getArguments()).flatMap(List::stream),
            Stream.ofNullable(event.getThrowable()))
        .toList();
  }

  private static List<Object> valuesAfterTheMessage(final Method method, final Object[] arguments) {
    return Arrays.stream(arguments)
        .skip(takesMarker(method) ? 2 : 1)
        .flatMap(
            value -> value instanceof final Object[] many ? Arrays.stream(many) : Stream.of(value))
        .toList();
  }

  private static Stream<Method> loggingMethods() {
    final var levels = Set.of("trace", "debug", "info", "warn", "error");
    return Arrays.stream(Logger.class.getMethods())
        .filter(method -> levels.contains(method.getName()));
  }

  /**
   * A logger on which only the level check belonging to the given method follows the flag. Every
   * other check says enabled, so that an overload which asks the wrong one fails the test.
   */
  private static Logger delegateWithLevelCheck(final Method logging, final AtomicBoolean enabled) {
    return delegate(check -> !isLevelCheckOf(check, logging) || enabled.get());
  }

  private static boolean isLevelCheckOf(final Method check, final Method logging) {
    return check.getName().equalsIgnoreCase("is" + logging.getName() + "Enabled")
        && takesMarker(check) == takesMarker(logging);
  }

  private static boolean takesMarker(final Method method) {
    return method.getParameterCount() > 0 && method.getParameterTypes()[0] == Marker.class;
  }

  private static Object[] argumentsOf(final Method method) {
    return Arrays.stream(method.getParameterTypes()).map(SAMPLE_ARGUMENTS::get).toArray();
  }

  /** A logger that takes whole events, as Logback does, so that the tests can assert on them. */
  private interface EventLogger extends Logger, LoggingEventAware {}
}

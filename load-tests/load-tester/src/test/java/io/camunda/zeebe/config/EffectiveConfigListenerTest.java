/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.config;

import static io.camunda.zeebe.config.ConfigTestSupport.SECRET;
import static io.camunda.zeebe.config.ConfigTestSupport.entriesOf;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.junit.jupiter.params.provider.Arguments.argumentSet;

import jakarta.annotation.PostConstruct;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.context.event.ApplicationPreparedEvent;
import org.springframework.boot.context.properties.bind.BindException;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.support.GenericApplicationContext;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.mock.env.MockEnvironment;

class EffectiveConfigListenerTest {

  @Test
  @Timeout(30)
  void shouldDescribeASettingThatIsGivenByItsLegacyName() {
    // given
    final var listener = new RecordingListener();

    // when
    try (final var ignored =
        new SpringApplicationBuilder(WaitingForTheCluster.class)
            .web(WebApplicationType.NONE)
            .listeners(listener)
            .run("--zeebe.client.job.poll-interval=7s")) {

      // then
      assertThat(listener.logged)
          .singleElement()
          .satisfies(
              line ->
                  assertThat(entriesOf(line))
                      .contains("camunda.client.worker.defaults.poll-interval=7s")
                      .noneMatch(entry -> entry.startsWith("zeebe.")));
    }
  }

  @Test
  @Timeout(30)
  void shouldLogBeforeAnyBeanIsCreated() {
    // given
    final var events = new ArrayList<String>();
    WaitingForTheCluster.events = events;
    final var listener = new RecordingListener(events);

    // when
    try (final var ignored =
        new SpringApplicationBuilder(WaitingForTheCluster.class)
            .web(WebApplicationType.NONE)
            .listeners(listener)
            .run()) {

      // then
      assertThat(events).hasSize(2);
      assertThat(entriesOf(events.get(0))).contains("load-tester.starter.threads=2");
      assertThat(events.get(1)).isEqualTo("waiting for the cluster");
    }
  }

  @ParameterizedTest(name = "{argumentSetName}")
  @MethodSource("eventsOfAConfigurationThatCannotBeDescribed")
  void shouldReportOnlyTheTypeOfTheFailureAndNotFailTheStartup(
      final ApplicationPreparedEvent event, final Class<? extends Exception> failureType) {
    // given
    final var listener = new RecordingListener();

    // when
    assertThatCode(() -> listener.onApplicationEvent(event)).doesNotThrowAnyException();

    // then
    assertThat(listener.failures).singleElement().isEqualTo(failureType.getName());
  }

  @Test
  void shouldNotFailTheStartupWhenTheFailureIsLogged() {
    // given
    final var listener = new EffectiveConfigListener();

    // when / then
    assertThatCode(() -> listener.onApplicationEvent(unreadableEvent("cannot read")))
        .doesNotThrowAnyException();
  }

  static Stream<Arguments> eventsOfAConfigurationThatCannotBeDescribed() {
    return Stream.of(
        argumentSet(
            "a value that cannot be bound",
            preparedEventOf(
                new MockEnvironment().withProperty("load-tester.starter.rate", "fast " + SECRET)),
            BindException.class),
        argumentSet(
            "properties that cannot be read, with a message that holds a secret",
            unreadableEvent("cannot read " + SECRET),
            IllegalStateException.class));
  }

  private static ApplicationPreparedEvent unreadableEvent(final String message) {
    return new ApplicationPreparedEvent(
        new SpringApplication(), new String[0], new GenericApplicationContext()) {
      @Override
      public ConfigurableApplicationContext getApplicationContext() {
        throw new IllegalStateException(message);
      }
    };
  }

  private static ApplicationPreparedEvent preparedEventOf(
      final ConfigurableEnvironment environment) {
    final var context = new GenericApplicationContext();
    context.setEnvironment(environment);
    return new ApplicationPreparedEvent(new SpringApplication(), new String[0], context);
  }

  private static final class RecordingListener extends EffectiveConfigListener {

    private final List<String> logged;
    private final List<String> failures = new ArrayList<>();

    RecordingListener() {
      this(new ArrayList<>());
    }

    RecordingListener(final List<String> logged) {
      this.logged = logged;
    }

    @Override
    void log(final String description) {
      logged.add(description);
    }

    @Override
    void logFailure(final String errorType) {
      failures.add(errorType);
    }
  }

  static class WaitingForTheCluster {

    static List<String> events = new ArrayList<>();

    @PostConstruct
    void waitForTheCluster() {
      events.add("waiting for the cluster");
    }
  }
}
